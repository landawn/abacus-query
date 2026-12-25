package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Strings;

public class QueryUtilTest extends TestBase {
    @Nested
    class SqlKeywords {
        @Test
        void testSqlKeywordsAreImmutableAndCaseSensitive() {
            final Set<String> keywords = QueryUtil.sqlKeywords();
            assertTrue(keywords.contains("CURRENT_USER"));
            assertFalse(keywords.contains("current_user"));
            assertThrows(UnsupportedOperationException.class, () -> keywords.add("MY_KEYWORD"));
        }
    }

    @Nested
    class MetadataPublication {
        @Test
        void testParentLoadedTypesRetainOnlyLibraryIndependentTokens() throws Exception {
            final Field field = QueryUtil.class.getDeclaredField("CLASS_METADATA");
            field.setAccessible(true);
            final ClassValue<?> slots = (ClassValue<?>) field.get(null);
            // A bootstrap-loaded type outlives a reloadable copy of this library. Inspect its slot
            // directly so this regression does not depend on GC or class-unloading schedules.
            assertEquals(Object.class, slots.get(String.class).getClass());
            assertNotSame(slots.get(String.class), slots.get(Integer.class));
            assertSame(metadataSlot(String.class, "idPropInfos"), metadataSlot(String.class, "idPropInfos"));
            assertNotSame(metadataSlot(String.class, "idPropInfos"), metadataSlot(Integer.class, "idPropInfos"));
            assertSame(metadataSlot(String.class, "propertyNames"), QueryUtil.propertyNamesSlot(String.class));
            assertSame(metadataSlot(String.class, "subEntityNames"), QueryUtil.subEntityNamesSlot(String.class));
            assertSame(AbstractQueryBuilder.loadPropNamesByClass(Account.class), QueryUtil.propertyNamesSlot(Account.class).get());
            assertSame(AbstractQueryBuilder.getSubEntityPropNames(Account.class), QueryUtil.subEntityNamesSlot(Account.class).get());
        }

        @Test
        void testSelectTopLevelPropInfosCachingNullNonBeanAndEmptyColumnMaps() {
            final PropInfo[] first = QueryUtil.selectTopLevelPropInfos(Account.class);
            final PropInfo[] second = QueryUtil.selectTopLevelPropInfos(Account.class);
            assertNotNull(first);
            assertSame(first, second);
            final ImmutableList<String> expectedNames = QueryUtil.selectPropNames(Account.class, false, null);
            assertEquals(expectedNames.size(), first.length);
            for (int i = 0; i < first.length; i++) {
                assertEquals(expectedNames.get(i), first[i].name);
                assertFalse(first[i].isSubEntity);
            }

            assertThrows(IllegalArgumentException.class, () -> QueryUtil.selectTopLevelPropInfos(null));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.selectTopLevelPropInfos(String.class));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.selectTopLevelPropInfos(HashMap.class));
            assertNull(QueryUtil.selectTopLevelPropInfos(AllNonColumnBean.class));

            // Non-bean Map types and beans with zero mapped columns reuse the singleton ImmutableMap.empty().
            assertSame(ImmutableMap.empty(), QueryUtil.propToColumnNameMap(AllNonColumnBean.class, NamingPolicy.SNAKE_CASE));
            assertSame(ImmutableMap.empty(), QueryUtil.propToColumnInfoMap(AllNonColumnBean.class, NamingPolicy.SNAKE_CASE));
            assertSame(ImmutableMap.empty(), QueryUtil.propToColumnNameMap(java.util.LinkedHashMap.class, null));
            assertSame(ImmutableMap.empty(), QueryUtil.propToColumnInfoMap(java.util.LinkedHashMap.class, null));
        }

        @Test
        void testColumnInfoBuildResolvesBeanInfoBeforeTakingTheClassMapLock() throws Exception {
            // Regression: propToColumnInfoMap called ParserUtil.getBeanInfo while holding the per-class policy map's monitor.
            // After a beanInfoPool eviction getBeanInfo takes ParserUtil's global pool monitor (and may run user code there),
            // so the lookup must not hold the class map lock while it waits for that monitor.
            final Class<?> entityClass = ColumnInfoLockOrderEntity.class;

            // V3-6: a warm name map lets the column-info build finish without any BeanInfo, which left this test checking
            // nothing. Drop the class's metadata holder so the build starts cold and must resolve BeanInfo (for the name map).
            final Field holderField = QueryUtil.class.getDeclaredField("CLASS_METADATA");
            holderField.setAccessible(true);
            ((ClassValue<?>) holderField.get(null)).remove(entityClass);
            final Object classMapLock = metadataSlot(entityClass, "propColumnInfoMaps");
            assertTrue(isUnpublished(classMapLock));

            final Field poolField = ParserUtil.class.getDeclaredField("beanInfoPool");
            poolField.setAccessible(true);
            final Map<?, ?> beanInfoPool = (Map<?, ?>) poolField.get(null);
            beanInfoPool.remove(entityClass); // simulate an eviction

            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread lookup = new Thread(() -> {
                try {
                    QueryUtil.propToColumnInfoMap(entityClass, NamingPolicy.SNAKE_CASE);
                } catch (final Throwable e) {
                    failure.set(e);
                }
            });

            synchronized (beanInfoPool) {
                lookup.start();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);

                while (lookup.getState() != Thread.State.BLOCKED && lookup.isAlive() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }

                // The cold build waits for ParserUtil's pool monitor ...
                assertEquals(Thread.State.BLOCKED, lookup.getState(), "a cold column-info build must resolve BeanInfo");
                final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(new long[] { lookup.getId() }, true, false)[0];
                assertEquals(System.identityHashCode(beanInfoPool), info.getLockInfo().getIdentityHashCode(), String.valueOf(info));

                // ... without holding this class's column-info slot lock meanwhile, so another thread can still take it.
                for (final java.lang.management.MonitorInfo monitor : info.getLockedMonitors()) {
                    assertNotEquals(System.identityHashCode(classMapLock), monitor.getIdentityHashCode(),
                            "propToColumnInfoMap must not hold the class map lock while resolving BeanInfo");
                }

                final Thread lockProbe = new Thread(() -> {
                    synchronized (classMapLock) {
                        classMapLock.hashCode();
                    }
                });
                lockProbe.start();
                lockProbe.join(TimeUnit.SECONDS.toMillis(20));
                assertFalse(lockProbe.isAlive(), "the class map lock was held while resolving BeanInfo");
            }

            lookup.join(TimeUnit.SECONDS.toMillis(20));
            assertFalse(lookup.isAlive());
            assertNull(failure.get());
            assertTrue(QueryUtil.propToColumnInfoMap(entityClass, NamingPolicy.SNAKE_CASE).containsKey("first.firstName"));
        }

        @Test
        void testConcurrentColumnInfoLookupsShareOneCompletedMap() throws Exception {
            final List<ImmutableMap<String, QueryUtil.ColumnInfo>> results = concurrentMetadata(
                    () -> QueryUtil.propToColumnInfoMap(ConcurrentColumnEntity.class, NamingPolicy.SNAKE_CASE));

            assertTrue(results.get(0).containsKey("first.firstName"));
            for (final ImmutableMap<String, QueryUtil.ColumnInfo> result : results) {
                assertSame(results.get(0), result);
            }
        }

        @Test
        void testMapClassesDoNotBecomeColumnInfoCacheKeys() throws Exception {
            for (final NamingPolicy policy : NamingPolicy.values()) {
                assertSame(ImmutableMap.empty(), QueryUtil.propToColumnInfoMap(UnmappedMap.class, policy));
            }
            assertSame(ImmutableMap.empty(), QueryUtil.propToColumnInfoMap(UnmappedMap.class, null));
            assertTrue(isUnpublished(metadataSlot(UnmappedMap.class, "propColumnInfoMaps")), "A Map class has no mapping to cache");
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnInfoMap(null, null));
        }

        // the per-class metadata lives in a ClassValue holder attached to the class itself. No static map keyed by Class
        // keeps an entity class (and its class loader) reachable any more, nor the first BeanInfo built for it, while each slot
        // still publishes one stable instance for the builders' identity fast paths.
        @Test
        void testPerClassMetadataIsNotHeldInStaticClassKeyedMaps() throws Exception {
            for (final Field field : QueryUtil.class.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) && Map.class.isAssignableFrom(field.getType())
                        && field.getGenericType() instanceof final ParameterizedType mapType) {
                    final java.lang.reflect.Type keyType = mapType.getActualTypeArguments()[0];
                    assertFalse(keyType == Class.class || keyType instanceof final ParameterizedType key && key.getRawType() == Class.class,
                            "A static map keyed by Class pins its classes: " + field.getName());
                    assertFalse(mapType.getActualTypeArguments()[1] == BeanInfo.class, "A static map retaining BeanInfos: " + field.getName());
                }
            }

            final ImmutableMap<String, QueryUtil.ColumnInfo> infos = QueryUtil.propToColumnInfoMap(Account.class, NamingPolicy.SNAKE_CASE);
            assertSame(infos, ((AtomicReferenceArray<?>) metadataSlot(Account.class, "propColumnInfoMaps")).get(NamingPolicy.SNAKE_CASE.ordinal()));
            assertSame(infos, QueryUtil.propToColumnInfoMap(Account.class, NamingPolicy.SNAKE_CASE));
            assertNull(QueryUtil.beanInfoForColumnInfoMap(Map.of()));
            assertNull(QueryUtil.insertPropInfos(Account.class, null));
            assertNull(QueryUtil.insertPropInfos(Account.class, List.of("firstName.missing")));

            assertSame(Account.class, QueryUtil.beanInfoForColumnInfoMap(infos).clazz);
            assertNull(QueryUtil.beanInfoForColumnInfoMap(new HashMap<>(infos)), "Only the published map (by identity) has an owner");

            final ImmutableMap<String, String> columns = QueryUtil.columnToPropNameMap(Account.class);
            assertSame(columns, ((AtomicReference<?>) metadataSlot(Account.class, "columnToPropNameMap")).get());
            assertSame(columns, QueryUtil.columnToPropNameMap(Account.class));
        }

        @Test
        void testRegistrationDrainsEnqueuedColumnMapOwners() throws Exception {
            final var register = QueryUtil.class.getDeclaredMethod("registerColumnInfoMapOwner", ImmutableMap.class, Class.class);
            final var registry = QueryUtil.class.getDeclaredField("columnInfoMapOwners");
            final Class<?> keyClass = Class.forName(QueryUtil.class.getName() + "$IdentityMapKey");
            final var keyConstructor = keyClass.getDeclaredConstructor(Map.class);
            register.setAccessible(true);
            registry.setAccessible(true);
            keyConstructor.setAccessible(true);
            final Map<?, ?> owners = (Map<?, ?>) registry.get(null);

            final var first = ImmutableMap.of("first", new QueryUtil.ColumnInfo("first_col", true));
            final var second = ImmutableMap.of("second", new QueryUtil.ColumnInfo("second_col", true));
            final Object firstKey = keyConstructor.newInstance(first);
            final Object secondKey = keyConstructor.newInstance(second);

            try {
                register.invoke(null, first, Account.class);
                assertSame(Account.class, QueryUtil.beanInfoForColumnInfoMap(first).clazz);

                // Simulate collection of the map before its owner is drained. A cleared key retains
                // its hash and is equal only to itself, including when both references are cleared.
                final Reference<?> stored = (Reference<?>) owners.keySet().stream().filter(firstKey::equals).findFirst().orElseThrow();
                final Reference<?> other = (Reference<?>) keyConstructor.newInstance(first);
                assertSame(first, stored.get());
                assertEquals(other, stored);
                final int hash = stored.hashCode();
                final Reference<?> owner = (Reference<?>) owners.get(firstKey);
                stored.clear();
                other.clear();
                assertEquals(hash, stored.hashCode());
                assertTrue(stored.equals(stored));
                assertNotEquals(stored, other);
                assertNotEquals(stored, firstKey);
                assertTrue(owner.enqueue());
                register.invoke(null, second, Account.class);

                assertFalse(owners.containsKey(stored));
                assertFalse(owners.containsKey(firstKey));
                assertNull(QueryUtil.beanInfoForColumnInfoMap(first));
                assertSame(Account.class, QueryUtil.beanInfoForColumnInfoMap(second).clazz);

                // A hidden parent class may stay live while one of its uncached maps is collected.
                // The key's own notification must remove that entry without waiting for class unloading.
                final Reference<?> secondStored = (Reference<?>) owners.keySet().stream().filter(secondKey::equals).findFirst().orElseThrow();
                final Reference<?> liveOwner = (Reference<?>) owners.get(secondKey);
                assertTrue(secondStored.enqueue());
                register.invoke(null, first, Account.class);
                assertSame(Account.class, liveOwner.get());
                assertFalse(owners.containsKey(secondStored));
                assertSame(Account.class, QueryUtil.beanInfoForColumnInfoMap(first).clazz);
            } finally {
                owners.remove(firstKey);
                owners.remove(secondKey);
            }
        }

        @Test
        void testRecursiveMetadataCallbacksReturnThePublishedWinner() {
            // ParserUtil runs a bean constructor while it builds the bean's metadata. A constructor that asks QueryUtil about its
            // own class re-enters the cold cache on the same thread, which a computeIfAbsent build rejected as a "Recursive update".
            RecursiveMetadataCallback.callback = () -> QueryUtil.columnToPropNameMap(RecursiveColumnCallback.class);
            final ImmutableMap<String, String> columns = QueryUtil.columnToPropNameMap(RecursiveColumnCallback.class);
            assertEquals("name", columns.get("CALLBACK_NAME"));
            assertSame(columns, RecursiveMetadataCallback.callbackResult);

            final RecursiveInsertCallback entity = new RecursiveInsertCallback();
            RecursiveMetadataCallback.callback = () -> QueryUtil.insertPropNames(new RecursiveInsertCallback(), null);
            final ImmutableList<String> insertNames = QueryUtil.insertPropNames(entity, null);
            assertEquals(List.of("name"), insertNames);
            assertSame(insertNames, RecursiveMetadataCallback.callbackResult);

            RecursiveMetadataCallback.callback = () -> QueryUtil.selectPropNames(RecursiveSelectCallback.class, false, null);
            final ImmutableList<String> selectNames = QueryUtil.selectPropNames(RecursiveSelectCallback.class, false, null);
            assertEquals(List.of("name", "id"), selectNames);
            assertSame(selectNames, RecursiveMetadataCallback.callbackResult);
        }

        @Test
        void testConcurrentNameLookupsShareOneCompletedMap() throws Exception {
            final List<ImmutableMap<String, String>> results = concurrentMetadata(
                    () -> QueryUtil.propToColumnNameMap(ConcurrentNameEntity.class, NamingPolicy.SNAKE_CASE));

            assertTrue(results.get(0).containsKey("first.firstName"));
            for (final ImmutableMap<String, String> result : results) {
                assertSame(results.get(0), result);
            }
        }

        @Test
        void testFailedNestedMetadataDoesNotPublishCacheHolders() throws Exception {
            final Object names = metadataSlot(FailedNestedRoot.class, "propColumnNameMaps");
            final Object infos = metadataSlot(FailedNestedRoot.class, "propColumnInfoMaps");
            ParserUtil.getBeanInfo(FailedNestedRoot.class); // Root metadata is valid; only the nested bean fails.
            assertTrue(isUnpublished(names));
            assertTrue(isUnpublished(infos));

            for (int attempt = 0; attempt < 2; attempt++) {
                final UnsupportedOperationException error = assertThrows(UnsupportedOperationException.class,
                        () -> QueryUtil.propToColumnNameMap(FailedNestedRoot.class, NamingPolicy.SNAKE_CASE));
                assertEquals("Date format cannot be 'long' for type java.time.LocalTime/LocalDate", error.getMessage());
                assertTrue(isUnpublished(names), "A failed nested build must not publish a map");
                assertThrows(UnsupportedOperationException.class, () -> QueryUtil.propToColumnInfoMap(FailedNestedRoot.class, NamingPolicy.SNAKE_CASE));
                assertTrue(isUnpublished(names));
                assertTrue(isUnpublished(infos));
            }
        }

        // The per-policy caches are lock-free slot arrays: each policy keeps its own published map, warm calls return it,
        // and racing first calls all receive the one winner.
        @Test
        void testPropToColumnNameMapCachesOneMapPerNamingPolicy() throws Exception {
            for (final NamingPolicy policy : NamingPolicy.values()) {
                final ImmutableMap<String, String> first = QueryUtil.propToColumnNameMap(Account.class, policy);
                assertSame(first, QueryUtil.propToColumnNameMap(Account.class, policy), policy.name());
                assertSame(QueryUtil.propToColumnInfoMap(Account.class, policy), QueryUtil.propToColumnInfoMap(Account.class, policy), policy.name());
            }

            assertEquals("first_name", QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SNAKE_CASE).get("firstName"));
            assertEquals("FIRST_NAME", QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SCREAMING_SNAKE_CASE).get("firstName"));
            assertSame(QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SNAKE_CASE), QueryUtil.propToColumnNameMap(Account.class, null));

            final int threads = 8;
            final ExecutorService executor = Executors.newFixedThreadPool(threads);
            try {
                final CountDownLatch start = new CountDownLatch(1);
                final List<java.util.concurrent.Future<ImmutableMap<String, String>>> results = new ArrayList<>();

                for (int i = 0; i < threads; i++) {
                    results.add(executor.submit(() -> {
                        start.await();
                        return QueryUtil.propToColumnNameMap(LockFreeCacheBean.class, NamingPolicy.CAMEL_CASE);
                    }));
                }

                start.countDown();
                final ImmutableMap<String, String> winner = results.get(0).get();
                assertEquals("someValue", winner.get("someValue"));

                for (final java.util.concurrent.Future<ImmutableMap<String, String>> result : results) {
                    assertSame(winner, result.get());
                }

                assertSame(winner, QueryUtil.propToColumnNameMap(LockFreeCacheBean.class, NamingPolicy.CAMEL_CASE));
            } finally {
                executor.shutdownNow();
            }
        }

        @Test
        void testRecursiveMappingDoesNotReuseAnotherTopLevelAncestorContext() {
            final ImmutableMap<String, String> child = QueryUtil.propToColumnNameMap(MappingChild.class, NamingPolicy.SNAKE_CASE);
            assertTrue(child.containsKey("parent.label"));
            assertFalse(child.containsKey("parent.child.code"));

            final ImmutableMap<String, String> parent = QueryUtil.propToColumnNameMap(MappingParent.class, NamingPolicy.SNAKE_CASE);
            assertTrue(parent.containsKey("child.code"));
            assertFalse(parent.containsKey("child.parent.label"));
            assertSame(parent, QueryUtil.propToColumnNameMap(MappingParent.class, NamingPolicy.SNAKE_CASE));
            assertSame(child, QueryUtil.propToColumnNameMap(MappingChild.class, null)); // a null policy reads the SNAKE_CASE slot
        }

        @Test
        void testRejectedClassesDoNotBecomePropNameCacheKeys() throws Exception {
            final Class<?> anonymousMap = new HashMap<String, Object>() {
            }.getClass();

            for (final Class<?> rejected : List.of(anonymousMap, UnmappedMap.class, String.class)) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.selectPropNames(rejected, false, null));
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.insertPropNames(rejected, null));
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.updatePropNames(rejected, null));
                assertTrue(isUnpublished(metadataSlot(rejected, "noExclusionPropNames")), "A rejected class must not cache a list: " + rejected.getName());
            }

            // An accepted class is cached, and every no-exclusion call returns its one stable list.
            final ImmutableList<String> names = QueryUtil.selectPropNames(ExclusionLeaf.class, false, null);
            assertSame(names, ((AtomicReferenceArray<?>) metadataSlot(ExclusionLeaf.class, "noExclusionPropNames")).get(1));
            assertSame(names, QueryUtil.selectPropNames(ExclusionLeaf.class, false, Collections.emptySet()));
        }

        @Test
        void testHiddenAndSiblingClassesDoNotAccumulateMetadataTokens() throws Exception {
            final Class<?> hidden;
            try (var bytecode = ConcurrentMetadataBase.class.getResourceAsStream("QueryUtilTest$ConcurrentMetadataBase.class")) {
                hidden = MethodHandles.lookup().defineHiddenClass(bytecode.readAllBytes(), false).lookupClass();
            }

            // Load the cache separately from the parent, sibling and descendant entity types.
            final URL location = QueryUtil.class.getProtectionDomain().getCodeSource().getLocation();
            try (var plugin = new URLClassLoader(new URL[] { location }, QueryUtil.class.getClassLoader()) {
                @Override
                protected synchronized Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                    if (!name.equals(QueryUtil.class.getName()) && !name.startsWith(QueryUtil.class.getName() + "$")) {
                        return super.loadClass(name, resolve);
                    }
                    final Class<?> loaded = findLoadedClass(name);
                    final Class<?> result = loaded == null ? findClass(name) : loaded;
                    if (resolve) {
                        resolveClass(result);
                    }
                    return result;
                }
            };
                 var peer = new URLClassLoader(new URL[0], plugin.getParent());
                 var child = new URLClassLoader(new URL[0], plugin)) {
                final Class<?> util = plugin.loadClass(QueryUtil.class.getName());
                final var metadata = util.getDeclaredMethod("metadataFor", Class.class);
                metadata.setAccessible(true);
                final Field cache = util.getDeclaredField("PARENT_METADATA");
                cache.setAccessible(true);
                final Map<?, ?> tokens = (Map<?, ?>) cache.get(null);
                assertSame(metadata.invoke(null, ConcurrentMetadataBase.class), metadata.invoke(null, ConcurrentMetadataBase.class));
                final int retained = tokens.size();
                metadata.invoke(null, hidden);
                metadata.invoke(null, hidden.arrayType().arrayType());

                // Proxy classes belong to the requested loader. This checks the lifetime rule without
                // depending on actual garbage collection or the VM's class-unloading schedule.
                final Class<?> sibling = Proxy.newProxyInstance(peer, new Class<?>[] { Runnable.class }, (target, method, args) -> null).getClass();
                final Class<?> descendant = Proxy.newProxyInstance(child, new Class<?>[] { Runnable.class }, (target, method, args) -> null).getClass();
                assertNotSame(metadata.invoke(null, sibling), metadata.invoke(null, sibling));
                assertNotSame(metadata.invoke(null, sibling.arrayType()), metadata.invoke(null, sibling.arrayType()));
                assertSame(metadata.invoke(null, descendant), metadata.invoke(null, descendant));
                assertEquals(retained, tokens.size());
            }
        }

        @Test
        void testConcurrentNestedMetadataCallbacksDoNotDeadlock(@TempDir final Path directory) throws Exception {
            // A regression must not leave ParserUtil's global monitor locked in the suite's JVM.
            final Path output = directory.resolve("metadata-callback.txt");
            final Path javaBin = Path.of(System.getProperty("java.home"), "bin");
            final Path java = javaBin.resolve(Files.isRegularFile(javaBin.resolve("java.exe")) ? "java.exe" : "java");
            final Process child = new ProcessBuilder(java.toString(), "-Dfile.encoding=UTF-8", "-Dabacus.query.maxNestedPropDepth=2", "-cp",
                    metadataProbeClasspath(), MetadataCallbackProbe.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            final boolean completed;

            try {
                completed = child.waitFor(40, TimeUnit.SECONDS);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS), "Metadata callback probe did not terminate after being killed");
                }
            }

            final String diagnostic = Files.readString(output, StandardCharsets.UTF_8);
            assertTrue(completed, "Metadata callback probe timed out:\n" + diagnostic);
            assertEquals(0, child.exitValue(), diagnostic);
            assertTrue(diagnostic.contains("metadata-callback-check=passed"), diagnostic);
        }

        // Regression: abacus.query.maxNestedPropDepth=0 mapped no sub-entity column, while selections that include sub-entity
        // properties still list one level of them (and its table), so those columns were qualified with the property name
        // ("devices.id ... FROM account acc, device"). The property is read once, by QueryUtil's static initializer.
        @Test
        void testZeroMaxNestedPropDepthStillMapsOneSubEntityLevel(@TempDir final Path directory) throws Exception {
            final Path output = directory.resolve("depth0.txt");
            final Path javaBin = Path.of(System.getProperty("java.home"), "bin");
            final Path java = javaBin.resolve(Files.isRegularFile(javaBin.resolve("java.exe")) ? "java.exe" : "java");
            final Process child = new ProcessBuilder(java.toString(), "-Dfile.encoding=UTF-8", "-Dabacus.query.maxNestedPropDepth=0", "-cp",
                    metadataProbeClasspath(), ZeroNestedDepthProbe.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            final boolean completed;

            try {
                completed = child.waitFor(40, TimeUnit.SECONDS);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS), "Depth probe did not terminate after being killed");
                }
            }

            final String diagnostic = Files.readString(output, StandardCharsets.UTF_8);
            assertTrue(completed, "Depth probe timed out:\n" + diagnostic);
            assertEquals(0, child.exitValue(), diagnostic);
            assertTrue(diagnostic.contains("depth0-check=passed"), diagnostic);
        }

        @Test
        void testBeanInfoForColumnInfoMapAndIdentityMapKeyEquality() throws Exception {
            assertNull(QueryUtil.beanInfoForColumnInfoMap(null));
            assertNull(QueryUtil.beanInfoForColumnInfoMap(Map.of()));
            final ImmutableMap<String, QueryUtil.ColumnInfo> accountMap = QueryUtil.propToColumnInfoMap(Account.class, NamingPolicy.SNAKE_CASE);
            assertNotNull(QueryUtil.beanInfoForColumnInfoMap(accountMap));
            assertNull(QueryUtil.beanInfoForColumnInfoMap(new HashMap<>(accountMap)));

            final Class<?> keyClass = Class.forName(QueryUtil.class.getName() + "$IdentityMapKey");
            final var ctor = keyClass.getDeclaredConstructor(Map.class);
            ctor.setAccessible(true);
            final Map<String, QueryUtil.ColumnInfo> mapA = new HashMap<>(accountMap);
            final Map<String, QueryUtil.ColumnInfo> mapB = new HashMap<>(accountMap);
            final Object keyA = ctor.newInstance(mapA);
            final Object keyB = ctor.newInstance(mapB);
            assertTrue(keyA.equals(keyA));
            assertFalse(keyA.equals("not-a-key"));
            assertFalse(keyA.equals(keyB));
        }
    }

    @Nested
    class MetadataValidation {
        @Test
        void testQualifyingDotScannerRetainsItsRequiredSourcePrecondition() {
            assertThrows(NullPointerException.class, () -> QueryUtil.indexOfQualifyingDot(null));
            assertEquals(-1, QueryUtil.indexOfQualifyingDot(""));
            assertEquals(1, QueryUtil.indexOfQualifyingDot("p.first_name"));
        }

        // every mapping method rejects a null class (propToColumnNameMap returned an empty map) and a non-bean class.
        @Test
        void testMetadataMappingRejectsNullAndNonBeanClasses() {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnNameMap(null, null)).getMessage().contains(cs.entityClass));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnInfoMap(null, null)).getMessage().contains(cs.entityClass));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> QueryUtil.columnToPropNameMap(null)).getMessage().contains(cs.entityClass));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnNameMap(String.class, null));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnInfoMap(String.class, null));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.columnToPropNameMap(String.class));
        }

        @Test
        void testPublicMetadataDefaultsAcceptNullPolicy() {
            assertTrue(QueryUtil.propToColumnNameMap(Person.class, null).containsKey("firstName"));
            assertSame(QueryUtil.propToColumnNameMap(Person.class, NamingPolicy.SNAKE_CASE), QueryUtil.propToColumnNameMap(Person.class, null));
            assertSame(QueryUtil.propToColumnInfoMap(Person.class, NamingPolicy.SNAKE_CASE), QueryUtil.propToColumnInfoMap(Person.class, null));
        }

        public static class Person {
            private String firstName;

            public String getFirstName() {
                return firstName;
            }

            public void setFirstName(final String firstName) {
                this.firstName = firstName;
            }
        }
    }

    @Nested
    class ColumnMetadata {
        @Test
        void testPropToColumnInfoMap() {
            ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(Account.class, NamingPolicy.SNAKE_CASE);

            assertEquals(new QueryUtil.ColumnInfo("first_name", true), map.get("firstName"));
            assertEquals(new QueryUtil.ColumnInfo("first_name", true), map.get("first_name"));
            assertEquals("first_name", map.get("firstName").columnName());
            assertTrue(map.get("firstName").isUnqualified());

            ImmutableMap<String, QueryUtil.ColumnInfo> nestedMap = QueryUtil.propToColumnInfoMap(NestedRoot.class, NamingPolicy.SNAKE_CASE);
            QueryUtil.ColumnInfo nested = nestedMap.get("branch.firstLeaf.value");
            assertEquals(QueryUtil.propToColumnNameMap(NestedRoot.class, NamingPolicy.SNAKE_CASE).get("branch.firstLeaf.value"), nested.columnName());
            assertFalse(nested.isUnqualified());
        }

        @Test
        void testPropToColumnInfoMap_NoChange() {
            ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(Account.class, NamingPolicy.NO_CHANGE);

            assertEquals(new QueryUtil.ColumnInfo("firstName", true), map.get("firstName"));
        }

        @Test
        void testPropToColumnInfoMap_NullClass() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.propToColumnInfoMap(null, NamingPolicy.SNAKE_CASE);
            });
        }

        @Test
        void testPropToColumnInfoMap_NullNamingPolicyUsesSnakeCase() {
            ImmutableMap<String, QueryUtil.ColumnInfo> result = QueryUtil.propToColumnInfoMap(QueryUtilTest.AliaslessEntity.class, null);

            assertEquals("simple_value", result.get("simpleValue").columnName());
            assertTrue(result.get("simpleValue").isUnqualified());
        }

        @Test
        void testPropToColumnInfoMap_QualifiedMappedColumnIsNotPrefixedAgain() {
            ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(QualifiedColumnEntity.class, NamingPolicy.SNAKE_CASE);

            assertEquals(new QueryUtil.ColumnInfo("source.value", false), map.get("value"));
            assertEquals(new QueryUtil.ColumnInfo("source.value", false), map.get("source.value"));

            String sql = PSC.selectFrom(QualifiedColumnEntity.class).build().query();
            assertEquals("SELECT source.value AS \"value\" FROM qualified_column_entity q", sql);
            assertFalse(sql.contains("q.source.value"));
        }

        @Test
        void testPropToColumnInfoMap_UpperCase() {
            ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(Account.class, NamingPolicy.SCREAMING_SNAKE_CASE);

            assertEquals(new QueryUtil.ColumnInfo("FIRST_NAME", true), map.get("firstName"));
        }

        @Test
        void testColumnInfoIsUnqualifiedIsAHardRename() throws NoSuchMethodException {
            assertEquals(boolean.class, QueryUtil.ColumnInfo.class.getMethod("isUnqualified").getReturnType());
            assertThrows(NoSuchMethodException.class, () -> QueryUtil.ColumnInfo.class.getMethod("hasNoDot"));
        }
    }

    @Nested
    class QuotedIdentifierValidation {
        @Test
        void testQuotedColumnMappingsRetainAliasesInConditionsAndOrdering() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(QuotedColumnNames.class, NamingPolicy.SNAKE_CASE);

            for (final String propName : List.of("doubleQuoted", "backtickQuoted", "bracketQuoted", "escapedQuote", "escapedBracket")) {
                final String columnName = map.get(propName).columnName();
                // WHERE resolves the joined table's property map; ORDER BY resolves the original table's map.
                final AbstractQueryBuilder.SP result = PSC.select(propName)
                        .from(QuotedColumnNames.class, "a")
                        .join(QuotedColumnNames.class, "b")
                        .on("a.id = b.id")
                        .where(Filters.eq("b." + propName, "match"))
                        .orderBy("a." + propName)
                        .build();

                assertEquals("SELECT a." + columnName + " AS \"" + propName + "\" FROM quoted_columns a JOIN quoted_columns b ON a.id = b.id WHERE b."
                        + columnName + " = ? ORDER BY a." + columnName, result.query(), propName);
                assertEquals(List.of("match"), result.parameters(), propName);
            }
        }

        @Test
        void testUnicodeEscapeClausesDoNotHideFollowingUsingColumns() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(UnicodeColumnNames.class, NamingPolicy.NO_CHANGE);
            final SqlBuilder builder = PSC.select("*").from(UnicodeColumnNames.class, "a").join(UnicodeColumnNames.class, "b");

            // The '[' escape belongs to the first identifier, and must not hide a qualifier in the next one.
            assertThrows(IllegalArgumentException.class, () -> builder.using(List.of("bracketEscape", "qualifiedUnicode")));

            // The rejected list must also leave the join ready for a valid list containing punctuation escapes.
            assertEquals("SELECT * FROM unicode_columns a JOIN unicode_columns b USING (" + map.get("dotEscape").columnName() + ", "
                    + map.get("bracketEscape").columnName() + ")", builder.using(List.of("dotEscape", "bracketEscape")).build().query());
        }

        @Test
        void testUnicodeEscapeStringClausesRetainTableAndNestedQualifiers() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(UnicodeColumnNames.class, NamingPolicy.NO_CHANGE);
            final ImmutableMap<String, String> nestedMap = QueryUtil.propToColumnNameMap(NestedUnicodeColumns.class, NamingPolicy.NO_CHANGE);

            for (final String propName : List.of("escapeString", "lowercaseEscapeString", "escapedBackslash", "octalEscapeString", "hexEscapeString",
                    "unicodeEscapeString", "literalXEscapeString")) {
                final QueryUtil.ColumnInfo column = map.get(propName);
                assertTrue(column.isUnqualified(), propName);
                assertEquals("SELECT a." + column.columnName() + " AS \"" + propName + "\" FROM unicode_columns a JOIN unicode_columns b ON a.id = b.id",
                        PSC.select(propName).from(UnicodeColumnNames.class, "a").join(UnicodeColumnNames.class, "b").on("a.id = b.id").build().query(),
                        propName);
                assertEquals("u." + column.columnName(), nestedMap.get("child." + propName), propName);
            }
        }

        @Test
        void testUnicodeEscapeStringsDoNotTreatInvalidClausesOrExpressionsAsIdentifiers() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(UnicodeColumnNames.class, NamingPolicy.NO_CHANGE);

            for (final String propName : List.of("invalidWhitespaceEscape", "invalidPlusEscape", "invalidMultipleEscapes", "invalidEscapeKeyword",
                    "invalidEmptyEscape", "invalidShortUnicodeEscape", "invalidOutOfRangeUnicodeEscape", "invalidNullEscape", "invalidSurrogateEscape",
                    "invalidHexDigitEscape", "escapeStringExpression")) {
                final QueryUtil.ColumnInfo column = map.get(propName);
                assertFalse(column.isUnqualified(), propName);
                assertEquals("SELECT " + column.columnName() + " AS \"" + propName + "\" FROM unicode_columns a",
                        PSC.select(propName).from(UnicodeColumnNames.class, "a").build().query(), propName);
            }
        }

        @Test
        void testUnicodeIdentifierEscapeClausesDoNotHideOrInventUsingQualifiers() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(UnicodeColumnNames.class, NamingPolicy.NO_CHANGE);

            for (final String propName : List.of("unicodeQuoted", "unicodeQuotedDot", "unicodeEscapedQuote", "customEscape", "dotEscape", "bracketEscape")) {
                final String columnName = map.get(propName).columnName();
                final String expected = "SELECT * FROM unicode_columns a JOIN unicode_columns b USING (" + columnName + ")";
                assertEquals(expected, PSC.select("*").from(UnicodeColumnNames.class, "a").join(UnicodeColumnNames.class, "b").using(propName).build().query());
                assertEquals(expected,
                        PSC.select("*").from(UnicodeColumnNames.class, "a").join(UnicodeColumnNames.class, "b").on(Filters.using(propName)).build().query());
            }

            for (final String propName : List.of("qualifiedUnicode", "unicodeQuotedQualifier", "escapedQualifier")) {
                final SqlBuilder builder = PSC.select("*").from(UnicodeColumnNames.class, "a").join(UnicodeColumnNames.class, "b");
                assertThrows(IllegalArgumentException.class, () -> builder.using(propName), propName);
                builder.on("a.id = b.id").build();
            }
        }

        @Test
        void testUnicodeIdentifiersRetainSelfJoinAndNestedQualifiers() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(UnicodeColumnNames.class, NamingPolicy.NO_CHANGE);
            final ImmutableMap<String, String> nestedMap = QueryUtil.propToColumnNameMap(NestedUnicodeColumns.class, NamingPolicy.NO_CHANGE);

            for (final String propName : List.of("combiningMark", "spacingMark", "enclosingMark", "supplementaryLetter", "letterNumber", "connectorPunctuation",
                    "supplementarySymbol", "unicodeQuoted", "unicodeQuotedDot", "unicodeEscapedQuote", "customEscape", "dotEscape", "bracketEscape")) {
                final QueryUtil.ColumnInfo column = map.get(propName);
                assertTrue(column.isUnqualified(), propName);
                assertEquals(column, map.get(column.columnName()));

                // A self-join makes dropping this qualifier observable: both tables expose the same mapped name.
                assertEquals("SELECT a." + column.columnName() + " AS \"" + propName + "\" FROM unicode_columns a JOIN unicode_columns b ON a.id = b.id",
                        PSC.select(propName).from(UnicodeColumnNames.class, "a").join(UnicodeColumnNames.class, "b").on("a.id = b.id").build().query(),
                        propName);
                assertEquals("u." + column.columnName(), nestedMap.get("child." + propName), propName);
            }
        }

        @Test
        void testUnicodeQualifiedNamesAndExpressionsAreNotPrefixedAgain() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(UnicodeColumnNames.class, NamingPolicy.NO_CHANGE);
            final ImmutableMap<String, String> nestedMap = QueryUtil.propToColumnNameMap(NestedUnicodeColumns.class, NamingPolicy.NO_CHANGE);

            for (final String propName : List.of("qualifiedUnicode", "unicodeQuotedQualifier", "escapedQualifier", "unicodeExpression",
                    "unicodeEscapeExpression")) {
                final QueryUtil.ColumnInfo column = map.get(propName);
                assertFalse(column.isUnqualified(), propName);
                assertEquals("SELECT " + column.columnName() + " AS \"" + propName + "\" FROM unicode_columns a",
                        PSC.select(propName).from(UnicodeColumnNames.class, "a").build().query(), propName);
                assertEquals(column.columnName(), nestedMap.get("child." + propName), propName);
            }
        }

        @Test
        void testUnicodeEscapeStringClausesDoNotHideOrInventQualifyingDots() {
            for (final String escape : List.of("E'.'", "e'['", "E'\\\\'", "E'\\056'", "E'\\x2e'", "E'\\u002e'", "E'\\U0000002e'")) {
                final String identifier = "U&\"name\" UESCAPE " + escape;
                assertEquals(-1, QueryUtil.indexOfQualifyingDot(identifier), escape);
                assertEquals(identifier.length(), QueryUtil.indexOfQualifyingDot(identifier + ".value"), escape);
                assertEquals(identifier + ".first_name", QueryUtil.convertIdentifier(identifier + ".firstName", NamingPolicy.SNAKE_CASE), escape);
            }
        }

        @Test
        void testUnicodePrefixInsideANameDoesNotQuoteAnEscapeDot() {
            // U&"..." continuing an unquoted identifier ("colU&\"x\" UESCAPE '.'") is not treated as a standalone U& quoted name.
            assertTrue(QueryUtil.indexOfQualifyingDot("colU&\"x\" UESCAPE '.'") >= 0);
        }

        @Test
        void testNestedQuotedColumnDotsRetainSubEntityQualifier() {
            final ImmutableMap<String, String> map = QueryUtil.propToColumnNameMap(NestedQuotedColumns.class, NamingPolicy.SNAKE_CASE);

            assertEquals("q.\"double.dot\"", map.get("child.doubleQuoted"));
            assertEquals("q.`backtick.dot`", map.get("child.backtickQuoted"));
            assertEquals("q.[bracket.dot]", map.get("child.bracketQuoted"));
            assertEquals("q.\"escaped\"\".dot\"", map.get("child.escapedQuote"));
            assertEquals("q.[escaped]].dot]", map.get("child.escapedBracket"));
            assertEquals("source.\"qualified.dot\"", map.get("child.qualified"));
        }

        @Test
        void testLongQuotedIdentifierChainsRetainEverySegment() {
            final String input = "\"part.with.dot\".firstName.".repeat(1_024) + "[last.part]";
            final String expected = "\"part.with.dot\".first_name.".repeat(1_024) + "[last.part]";

            assertEquals(expected, QueryUtil.convertIdentifier(input, NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testQuotedIdentifierChainsPreserveSegmentBoundariesForEveryNamingPolicy() {
            final String quoted = "U&\"part.with.dot\" UESCAPE '.'";
            final String identifier = "._first_name_." + quoted + "..__last_name__.";
            final Map<NamingPolicy, String> expected = Map.of(NamingPolicy.CAMEL_CASE, "._firstName_." + quoted + "..__lastName__.",
                    NamingPolicy.UPPER_CAMEL_CASE, "._FirstName_." + quoted + "..__LastName__.", NamingPolicy.SNAKE_CASE, identifier,
                    NamingPolicy.SCREAMING_SNAKE_CASE, "._FIRST_NAME_." + quoted + "..__LAST_NAME__.", NamingPolicy.KEBAB_CASE,
                    "._first-name_." + quoted + "..__last-name__.", NamingPolicy.NO_CHANGE, identifier);

            for (final NamingPolicy policy : NamingPolicy.values()) {
                assertEquals(expected.get(policy), QueryUtil.convertIdentifier(identifier, policy), policy.toString());
            }

            assertSame(identifier, QueryUtil.convertIdentifier(identifier, null));
            assertSame(identifier, QueryUtil.convertIdentifier(identifier, NamingPolicy.NO_CHANGE));
        }

        @Test
        void testQuotedIdentifierConversionPreservesEscapedAndUnicodeSegments() {
            for (final String quoted : List.of("\"a.\"\"b\"", "`a.``b`", "[a.]]b]", "U&\"a.002e\" UESCAPE '.'", "u&\"a.002e\" UESCAPE E'.'",
                    "U&\"a[002e\" UESCAPE '['", "U&\"a.002e\" UESCAPE E'\\056'", "U&\"a.002e\" UESCAPE E'\\x2e'", "U&\"a.002e\" UESCAPE E'\\u002e'",
                    "U&\"a.002e\" UESCAPE E'\\U0000002e'")) {
                final String identifier = "firstName." + quoted + ".lastName";
                assertEquals("first_name." + quoted + ".last_name", QueryUtil.convertIdentifier(identifier, NamingPolicy.SNAKE_CASE));
                assertEquals("FIRST_NAME." + quoted + ".LAST_NAME", QueryUtil.convertIdentifier(identifier, NamingPolicy.SCREAMING_SNAKE_CASE));
            }

            assertEquals(".\"a.b\"..first_name.", QueryUtil.convertIdentifier(".\"a.b\"..firstName.", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name.\"unterminated.lastName", QueryUtil.convertIdentifier("firstName.\"unterminated.lastName", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testUnicodeEscapeKeywordRequiresAsciiLetters() throws Exception {
            // Non-ASCII case-folding characters (\u017F, \u0131, \u0130) must not match ASCII SQL keywords like UESCAPE.
            assertEquals("U&\"a\" UESCAPE '!'", QueryUtil.convertIdentifier("U&\"a\" UESCAPE '!'", NamingPolicy.SNAKE_CASE));
            final java.lang.reflect.Method isUnqualifiedColumnName = QueryUtil.class.getDeclaredMethod("isUnqualifiedColumnName", String.class);
            isUnqualifiedColumnName.setAccessible(true);
            assertTrue((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE '!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" ue\u017Fcape '!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"col\" "));
        }

        @Test
        void testUnicodeQuotedIdentifiersAndRawExpressionEdgeCases() {
            // Space after qualifying dot before a quoted segment preserves the quoted identifier verbatim.
            assertEquals("t. \"First.Name\"", QueryUtil.convertIdentifier("t. \"First.Name\"", NamingPolicy.SNAKE_CASE));
            assertEquals("t. U&\"First.Name\"", QueryUtil.convertIdentifier("t. U&\"First.Name\"", NamingPolicy.SNAKE_CASE));

            // UESCAPE prefix in an identifier token (e.g. "uescape_alias") is not misread as a malformed UESCAPE clause.
            assertEquals("U&\"a.b\".first_name", QueryUtil.convertIdentifier("U&\"a.b\".firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT u&\"a.b\" uescape_alias FROM t",
                    Filters.subQuery("t", List.of("U&\"a.b\" uescape_alias"), (com.landawn.abacus.query.condition.Condition) null)
                            .toSql(NamingPolicy.SNAKE_CASE));

            // Raw expression token loop converts the qualifier while keeping quoted segments intact.
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final StringBuilder sb = new StringBuilder();
            final String expr = "my_table.U&\"FirstName\" UESCAPE '!' = U&'val'";
            QueryUtil.appendRawExpression(sb, expr, tokenizer.tokenize(expr), tokenizer, false, w -> QueryUtil.convertIdentifier(w, NamingPolicy.CAMEL_CASE),
                    w -> QueryUtil.convertIdentifier(w, NamingPolicy.CAMEL_CASE));
            assertEquals("myTable.u&\"FirstName\" uescape '!' = u&'val'", sb.toString());

            for (final String escape : List.of("'.'", "E'!'")) {
                final String prefix = "u&\"table.name\" UESCAPE " + escape;
                final String sql = prefix + ".firstName[myIndex] + lastName";
                final String expected = prefix + ".first_name[my_index] + last_name";
                assertEquals(expected, SqlExpression.of(sql).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals(expected, QueryUtil.convertPropName(sql, NamingPolicy.SNAKE_CASE));
            }
        }

        @Test
        void testIsUnqualifiedColumnNameUnicodeSpacesAndTrailingSpaceAfterUescape() throws Exception {
            final java.lang.reflect.Method isUnqualifiedColumnName = QueryUtil.class.getDeclaredMethod("isUnqualifiedColumnName", String.class);
            isUnqualifiedColumnName.setAccessible(true);

            assertTrue((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\"\tUESCAPE\n'!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\"\u00A0UESCAPE '!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\"\u3000UESCAPE '!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE\u00A0'!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE\u3000'!'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE '!' "));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE '!'\t"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE '!'\n"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"a\" UESCAPE '\u3000'"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"col\"\u00A0"));
            assertFalse((Boolean) isUnqualifiedColumnName.invoke(null, "U&\"col\"\u3000"));
        }

        @Test
        void testPatternForAlphanumericColumnName() {
            assertNotNull(QueryUtil.SIMPLE_COLUMN_NAME_PATTERN);
            assertTrue(QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("user_name").matches());
            assertTrue(QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("user123").matches());
            assertTrue(QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("user-name").matches());
            assertFalse(QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("user.name").matches());
            assertFalse(QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("user name").matches());
        }

        @Test
        void testQueryUtil_patternForAlphanumericColumnName() {
            boolean isValid = QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("column_name").matches();
            assertTrue(isValid);
            boolean isInvalid = QueryUtil.SIMPLE_COLUMN_NAME_PATTERN.matcher("column name").matches();
            assertFalse(isInvalid);
        }

        @Test
        void testUnicodeIdentifierRejectsDoubledEscapeTerminator() throws Exception {
            // U&"..." UESCAPE rejects doubled '' after the escape character.
            final var unqualified = QueryUtil.class.getDeclaredMethod("isUnqualifiedColumnName", String.class);
            unqualified.setAccessible(true);
            assertEquals(false, unqualified.invoke(null, "U&\"foo\" UESCAPE '!''bar'"));
        }

        @Test
        void testUnicodeIdentifierRejectsTruncatedTriviaOnEitherSideOfEscapeKeyword() {
            final String sql = "U&\"field\" UESCAPE '!'";
            assertEquals(-1, QueryUtil.unicodeQuotedIdentifierEnd(sql, 0, true, start -> -1));
            assertEquals(-1, QueryUtil.unicodeQuotedIdentifierEnd(sql, 0, true, start -> start < 10 ? 10 : -1));
            assertEquals(sql.length(), QueryUtil.unicodeQuotedIdentifierEnd(sql, 0, true, start -> start + 1));
        }

        @Test
        void testUnicodeQuotedIdentifierStartAndEscapeParsing() {
            assertTrue(QueryUtil.isUnicodeQuotedIdentifierStart("U&\"a\"", 0));
            assertTrue(QueryUtil.isUnicodeQuotedIdentifierStart("u&\"a\"", 0));
            assertFalse(QueryUtil.isUnicodeQuotedIdentifierStart("U&", 0));
            assertFalse(QueryUtil.isUnicodeQuotedIdentifierStart("U&x", 0));
            assertFalse(QueryUtil.isUnicodeQuotedIdentifierStart("X&\"a\"", 0));

            // Valid UESCAPE forms: ordinary char, octal, 0-digit hex fallback ('x'), hex, unicode, backspace, literal fallback.
            for (final String valid : List.of("U&\"a\" UESCAPE '!'", "U&\"a\" UESCAPE E'\\041'", "U&\"a\" UESCAPE E'\\x21'", "U&\"a\" UESCAPE E'\\u0021'",
                    "U&\"a\" UESCAPE E'\\U00000021'", "U&\"a\" UESCAPE E'\\b'", "U&\"a\" UESCAPE E'\\x'", "U&\"a\" UESCAPE E'\\!'",
                    "U&\"a\" UESCAPE e'\\041'")) {
                assertEquals(valid.length(), QueryUtil.unicodeQuotedIdentifierEnd(valid, 0, false, null), valid);
            }

            // Invalid UESCAPE forms: truncated literals, invalid digits, out-of-range code points, surrogates, hex/quote/space escapes.
            for (final String invalid : List.of("U&\"a\" UESCAPE E'", "U&\"a\" UESCAPE x", "U&\"a\" UESCAPE xy", "U&\"a\" UESCAPE E'\\0",
                    "U&\"a\" UESCAPE E'\\x", "U&\"a\" UESCAPE E'\\u00", "U&\"a\" UESCAPE E'\\0'", "U&\"a\" UESCAPE E'\\uD800'",
                    "U&\"a\" UESCAPE E'\\U00110000'", "U&\"a\" UESCAPE E'\\8'", "U&\"a\" UESCAPE '!", "U&\"a\" UESCAPE '!x'", "U&\"a\" UESCAPE '!''",
                    "U&\"a\" UESCAPE '+'", "U&\"a\" UESCAPE '''", "U&\"a\" UESCAPE '\"'", "U&\"a\" UESCAPE ' '", "U&\"a\" UESCAPE '5'", "U&\"a\" UESCAPE 'a'",
                    "U&\"a\" UESCAPE 'F'", "U&\"a\" UESCAPE E'\\f'", "U&\"a\" UESCAPE E'\\n'", "U&\"a\" UESCAPE E'\\r'", "U&\"a\" UESCAPE E'\\t'")) {
                assertEquals(-1, QueryUtil.unicodeQuotedIdentifierEnd(invalid, 0, false, null), invalid);
            }
            assertEquals("U&\"a\" UESCAPE '!'".length(), QueryUtil.unicodeQuotedIdentifierEnd("U&\"a\" UESCAPE '!'x", 0, false, null));
        }
    }

    @Nested
    class CommentScanning {
        @Test
        void testUnterminatedQuotesInsideBlockCommentScan() {
            assertFalse(QueryUtil.hasUnterminatedBlockComment("\"a\\\\b\" /* closed */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("\"a\\\\b /*"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("`open /*"));
        }

        @Test
        void testLiteralKeywordsUseAsciiCaseFolding() {
            for (final String name : List.of("FaL\u017fE", "Un\u212anown")) {
                assertFalse(QueryUtil.isSqlLiteralKeyword(name));
                final String converted = QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE);
                assertEquals("f(" + converted + ")", SqlExpression.of("f(" + name + ")").toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("SELECT " + converted + " AS n FROM t", PSC.select(name + " AS n").from("t").build().query());
            }
            for (final String keyword : List.of("nUlL", "tRue", "FaLsE", "UnKnoWn", "DeFaUlT")) {
                assertTrue(QueryUtil.isSqlLiteralKeyword(keyword));
                assertEquals(keyword, SqlExpression.of(keyword).toSql(NamingPolicy.SNAKE_CASE));
            }
            assertFalse(QueryUtil.isSqlLiteralKeyword(null));
        }

        @Test
        void testCommentAndEscapeConstructsDoNotHideColumnQualifiers() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(LexicalColumnNames.class, NamingPolicy.NO_CHANGE);

            // Only identifier quoting hides a dot. A hash comment, a backslash escape, a string literal and a
            // dash comment are SQL-script constructs: reading them here would drop a real qualifier and let the
            // builder prepend a table alias to an already-qualified column.
            for (final String propName : List.of("hashQualified", "backslashQualified", "literalDotExpression", "dashQualified", "bracketedLiteral",
                    "unterminatedBracketLiteral", "dotlessExpression")) {
                assertFalse(map.get(propName).isUnqualified(), propName);

                final Selection selection = Selection.builder(LexicalColumnNames.class).tableAlias("l").includedPropNames(List.of(propName)).build();
                assertEquals("SELECT " + map.get(propName).columnName() + " AS \"" + propName + "\" FROM lexical_columns l",
                        PSC.selectFrom(selection).build().query());
            }

            final ImmutableMap<String, String> nestedMap = QueryUtil.propToColumnNameMap(NestedLexicalColumns.class, NamingPolicy.NO_CHANGE);
            assertEquals("#temp.column", nestedMap.get("child.hashQualified"));
            assertEquals("COALESCE(x, 'N.A')", nestedMap.get("child.literalDotExpression"));
            assertEquals("COALESCE(x, '[N.A]')", nestedMap.get("child.bracketedLiteral"));
            assertEquals("COALESCE(x, '[') || t.suffix", nestedMap.get("child.unterminatedBracketLiteral"));
            assertEquals("COALESCE(x, 1)", nestedMap.get("child.dotlessExpression"));

            // A single identifier, quoted or not, still takes the sub-entity qualifier.
            assertEquals("q.\"double.dot\"", QueryUtil.propToColumnNameMap(NestedQuotedColumns.class, NamingPolicy.NO_CHANGE).get("child.doubleQuoted"));
        }

        @Test
        void testBlockCommentAfterAdjacentDollarQuotesIsDetected() {
            // adjacent dollar-quoted strings preserve dollar boundary so trailing unclosed /* is detected.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("$$a$$$$'$$ /* note '"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("$$a$$$$'$$ /* note */"));
        }

        @Test
        void testBlockCommentAfterByteStringAndCarriageReturnIsOpen() {
            // BYTE_STRING_READING honors CR line-comment termination in hasUnterminatedBlockComment.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("SELECT b'\\' -- c\r/* open"));
        }

        @Test
        void testBlockCommentAfterH2LineCommentOrOracleAlternativeLiteral() {
            // H2 ignores the tagged delimiter and honors the bare pair even without a slash comment.
            for (final String fragment : List.of("a // it's\n/* x 'y'", "a // it's\r/* x 'y'", "x = $name$ || $$'$$ /* note '$name$", "n = q'[it's]' /* x '",
                    "n = NQ'!it's!' /* x '")) {
                assertTrue(QueryUtil.hasUnterminatedBlockComment(fragment), fragment);
                assertFalse(QueryUtil.hasUnterminatedBlockComment(fragment + " */"), fragment);
                assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().where().append(fragment), fragment);
            }

            assertFalse(QueryUtil.hasUnterminatedBlockComment("link = 'https://example.org/*'"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("n = q'[text /* here]'"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("n = q'[text]' /* complete */"));
        }

        @Test
        void testBlockCommentAfterSqliteBracketIdentifier() {
            // SQL Server consumes the doubled closing bracket. A reading without bracket
            // identifiers puts the opener inside the intervening apostrophes.
            final String fragment = "t.[a']] /* note ']";
            assertTrue(QueryUtil.hasUnterminatedBlockComment(fragment));
            assertFalse(QueryUtil.hasUnterminatedBlockComment(fragment, false));
            assertFalse(QueryUtil.hasUnterminatedBlockComment(fragment + " */"));
            assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().where().append(fragment));
        }

        @Test
        void testHasUnterminatedBlockCommentCrLfVsLoneCrAndBackslashGating() {
            // CRLF line endings terminate line comments identically across CR readings.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a -- c\r\n/* ok */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a -- c\r\n/* open"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a # c\r\n/* ok */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a # c\r\n/* open"));

            // Lone '\r' before the last '/*' still triggers the CR reading; '\r' after '/*' cannot expose another opener.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a -- c\r/* open"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a # c\r/* open"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a -- c\r/* ok */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a /* ok */ -- c\r"));

            // Backslash without any quote delimiter cannot alter quote scanning; with quotes it still runs both readings.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a \\ /* ok */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a \\ /* open"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("'a\\'/*'"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("\"a\\\"/*\""));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("`a\\`/*`"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("'a\\'/* */'"));

            // Combining multiple active reading flags still enumerates every relevant submask.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("$$a$$ [b] # c\r/* /* ok */ */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("$$a$$ [b] # c\r/* /* open */"));
        }

        // Regression: PostgreSQL and H2 read a dollar-quoted string as text, so in "$$'$$ /* x '" the quote is data and the comment
        // is open; every reading of the scan took the quote for the start of a string that hid the opener.
        @Test
        void testHasUnterminatedBlockCommentDollarQuoteReading() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("$$'$$ /* x '"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("$t$'$t$ /* x '"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a = $$it's$$ AND b = 'c' /* x 'd'"));
            // An opener inside a dollar-quoted string is still open under the reading without dollar quotes (fail closed).
            assertTrue(QueryUtil.hasUnterminatedBlockComment("$$ /* $$"));

            assertFalse(QueryUtil.hasUnterminatedBlockComment("$$a$$ /* x */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("$$'$$ /* x */ '"));
            // An unterminated dollar quote holds the rest of the text; a "$$" glued to a name opens none.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("$$'a /* x '"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a$$'$$ /* x '"));
            // "$1" and "${x}" are no dollar quotes.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("$1 = '/*' AND ${x} = 1"));
            // H2 reads a Unicode space before "$$" as a separator, PostgreSQL as part of a name: the opener counts.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("　$$'$$ /* x '"));
        }

        @Test
        void testHasUnterminatedBlockCommentIsLinear() {
            // Regression: resuming after each unterminated quote, and searching for '\r' from every "--", was quadratic
            // (80 KB of "\"\\" took seconds). Each input below takes milliseconds when the scan is linear.
            final String quotes = "/*x*/ a" + "\"\\".repeat(100_000) + "'\\".repeat(50_000) + "`\\".repeat(50_000);
            final String comments = "a /* x */ " + "-- c\n".repeat(60_000) + "--\r".repeat(60_000);

            final long start = System.nanoTime();
            assertFalse(QueryUtil.hasUnterminatedBlockComment(quotes));
            assertFalse(QueryUtil.hasUnterminatedBlockComment(comments));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5_000, "hasUnterminatedBlockComment is not linear");
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ValueSource(strings = { "`open /* x */", "[open /* x */", "\"open /* x */" })
        void testHasUnterminatedBlockCommentIgnoresClosedCommentInsideUnclosedQuotes(final String sql) {
            assertFalse(QueryUtil.hasUnterminatedBlockComment(sql));
        }

        // Regression: MySQL/MariaDB read "--" as a comment only before whitespace, a control character or the end, so "t --/*" is
        // "t", "-", "-" and an open block comment there; the scan read every "--" as a line comment and accepted it.
        @Test
        void testHasUnterminatedBlockCommentMySqlDashReading() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("t --/*"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("t ---/*"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("t --x /* y"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("t --/* x */ u --/*"));

            // Whitespace, a control character, DEL or the end of the text after "--" starts a comment in MySQL too.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t -- /* x"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t --" + (char) 0x09 + "/* x"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t --" + (char) 0x7F + "/* x"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t /* x */ --"));
            // A closed comment, or quoted dashes, stay accepted under every reading.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t --/* x */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t '--/*'"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("t --x"));
        }

        // Regression: PostgreSQL, SQL Server and H2 nest block comments, so "id /* outer /* inner */" is still open there; the scan
        // stopped at the first "*/" and accepted it.
        @Test
        void testHasUnterminatedBlockCommentNestedReading() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("id /* outer /* inner */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("/*/**/"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a /* x */ b /* y /* z */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a /* x /* y */ */ /* z"));
            // Quotes are not special inside a comment, so a quote there does not hide a nested opener.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a /* it's /* x */"));

            // Balanced nesting, or comments one after another, are closed under both readings.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("id /* a /* b */ */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("id /* a */ /* b */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("/* a /* b /* c */ */ */ x"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("/**/ /**/"));
            // A quoted "/*" is data, not a nested opener.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("'/*' /* a */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("/* a */ \"/*\""));
        }

        @Test
        void testHasUnterminatedBlockCommentOnlySkipsUnambiguousPairs() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("name /*/"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("name /* /* */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("name /**/"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("'a\\'b' --x [key] # note\r/* block */ $ quote $"));
        }

        @Test
        void testHasUnterminatedBlockCommentReadings() {
            // Covers every lexical reading of the fail-closed sort-key / DISTINCT ON check.
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.hasUnterminatedBlockComment(null));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a DESC"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a /* c */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a /* c"));

            // Quoted text, doubled quotes and line comments hide an opener.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("COALESCE(a, '/*')"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("\"a/*b\""));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("'it''s /*'"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a -- /*\n"));

            // Backslash escapes: '\'' is closed under one reading and open under the other.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("'a\\'/*'"));
            // A "--" comment ended by a lone '\r' (default tokenizer) exposes the opener; MySQL/SQLite end it only at '\n'.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a -- c\r/* x"));
            // A stray quote in a '#' comment or an [it's] identifier must not hide the opener, even if a later quote pairs with it.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a # it's\n/* x 'y'"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("[it's] /* it's"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("[a'] /* x '"));
            // Fail-closed trade-offs: one reading sees an open comment.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("[a/*b]"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a # note /*"));
        }

        @Test
        void testHasUnterminatedBlockCommentSkipsABackslashInsideAClosedQuote() {
            assertFalse(QueryUtil.hasUnterminatedBlockComment("'\\a' /* x */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("[id] '\\a' /* x */"));
        }

        @Test
        void testMixedQuoteEscapeRulesCanExposeAnOpenBlockComment() {
            // PostgreSQL can honor backslashes just in E strings. MySQL honors them in string
            // literals but leaves a backtick identifier ending in a backslash closed.
            for (final String text : List.of("E'\\'' \"a\\\" /* \" '", "'\\'' `a\\` /* ` '", "e'\\'' 'a\\' /* ' '")) {
                assertTrue(QueryUtil.hasUnterminatedBlockComment(text), text);
                assertFalse(QueryUtil.hasUnterminatedBlockComment(text + " */"), text);
                assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().from().append(text));
            }
        }

        @Test
        void testUnterminatedBracketDoesNotHideAnUnterminatedBlockComment() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("SELECT [unclosed /* unfinished"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT [unclosed /* finished */"));
        }

        @Test
        void testHasIndependentBlockClosersRejectsOverlapsAndNesting() {
            for (final String sql : List.of("", "plain", "/* a */", "prefix /**//**/ /* last */")) {
                assertTrue(QueryUtil.hasIndependentBlockClosers(sql, sql.indexOf("/*")), sql);
            }
            for (final String sql : List.of("/*", "/*/", "/*a*/*", "/* /* */", "/**/ /* open", "/* one */ /* /* nested */ */")) {
                assertFalse(QueryUtil.hasIndependentBlockClosers(new StringBuilder(sql), sql.indexOf("/*")), sql);
            }
        }

        @Test
        void testCockroachDbByteStringLoneCarriageReturnRegression() {
            assertTrue(QueryUtil.endsInDialectLineComment("SELECT b'\\'' -- c\r1"));
            assertFalse(QueryUtil.isClosedUnderDialectReadings("SELECT b'\\'' -- c\r1"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("SELECT b'\\'' /* open"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("SELECT b'\\'' -- c\r/* open"));
        }

        @Test
        void testDollarQuoteEnd() {
            assertEquals(5, QueryUtil.dollarQuoteEnd("$$a$$", 0));
            assertEquals(4, QueryUtil.dollarQuoteEnd("$$$$ x", 0));
            assertEquals(14, QueryUtil.dollarQuoteEnd("x = $t$a$$b$t$", 4));
            assertEquals(18, QueryUtil.dollarQuoteEnd("$tag_1$it's$tag_1$ AS x", 0));
            // Unterminated.
            assertEquals(-1, QueryUtil.dollarQuoteEnd("$$a", 0));
            assertEquals(-1, QueryUtil.dollarQuoteEnd("$t$a$$", 0));
            // No opener: a name continues before the '$', a positional marker, a MyBatis marker, a '$' that is no tag, another character.
            assertEquals(0, QueryUtil.dollarQuoteEnd("a$$b$$", 1));
            assertEquals(0, QueryUtil.dollarQuoteEnd("$1", 0));
            assertEquals(0, QueryUtil.dollarQuoteEnd("${x}", 0));
            assertEquals(0, QueryUtil.dollarQuoteEnd("$1$ a $1$", 0));
            assertEquals(0, QueryUtil.dollarQuoteEnd("$col", 0));
            assertEquals(0, QueryUtil.dollarQuoteEnd("x$$", 0));
            assertEquals(0, QueryUtil.dollarQuoteEnd("é$$a$$", 1));
            // H2 reads a Unicode space as a separator.
            assertEquals(6, QueryUtil.dollarQuoteEnd("　$$a$$", 1));

            assertThrows(IllegalArgumentException.class, () -> QueryUtil.dollarQuoteEnd(null, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.dollarQuoteEnd("$$", 2));
        }

        // The lone-CR search is bounded by its limit (an unbounded indexOf ran to a distant '\r' on every call).
        @Test
        void testHasLoneCarriageReturnHonorsLimit() {
            assertFalse(QueryUtil.hasLoneCarriageReturn("a\rb", 1));
            assertTrue(QueryUtil.hasLoneCarriageReturn("a\rb", 2));
            assertTrue(QueryUtil.hasLoneCarriageReturn("a\r", 2));
            assertFalse(QueryUtil.hasLoneCarriageReturn("a\r\nb\r\n", 6));
            assertTrue(QueryUtil.hasLoneCarriageReturn("a\r\nb\r", 99));
            assertFalse(QueryUtil.hasLoneCarriageReturn("a\rb", 0));
            assertFalse(QueryUtil.hasLoneCarriageReturn("a\rb", -1));
        }

        // nestedBlockCommentEnd validates like dollarQuoteEnd (null sql threw a raw NPE; a negative fromIndex threw only
        // when the text was long enough to read at it).
        @Test
        void testNestedBlockCommentEndValidation() {
            assertEquals(5, QueryUtil.nestedBlockCommentEnd("/* a */", 2));
            assertEquals(13, QueryUtil.nestedBlockCommentEnd("/* a /* b */ */ c", 2));
            assertEquals(-1, QueryUtil.nestedBlockCommentEnd("/* a /* b */", 2));
            assertEquals(-1, QueryUtil.nestedBlockCommentEnd("ab", 5));
            assertEquals(-1, QueryUtil.nestedBlockCommentEnd("/* a */", Integer.MAX_VALUE));

            assertTrue(assertThrows(IllegalArgumentException.class, () -> QueryUtil.nestedBlockCommentEnd(null, 0)).getMessage().contains(cs.sql));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.nestedBlockCommentEnd("", -1));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.nestedBlockCommentEnd("/* a */", -1));
        }

        // R13-01:a "#{"/"${" token opens a binding only when some later token closes a brace; the unterminated ones are
        // converted like ordinary text. The closing index is memoized, so many unterminated markers render in linear time.
        @Test
        void testAppendRawExpressionKeepsUnterminatedMarkersOutOfBindingsAndRendersThemLinearly() {
            final int[] verbatimFrom = new int[1];

            assertEquals("${a ${b} c_d ${e", renderRaw("${a ${b} cD ${e", false, verbatimFrom));
            assertEquals("#{a ${b} c_d #{e f_g", renderRaw("#{a ${b} cD #{e fG", false, verbatimFrom));
            assertEquals("${a cD} e_f ${g hI #{j} k_l", renderRaw("${a cD} eF ${g hI #{j} kL", false, verbatimFrom));
            assertEquals("first_name = #{x", renderRaw("firstName = #{x", false, verbatimFrom));
            assertEquals("${a} ${b", renderRaw("${a} ${b", false, verbatimFrom));
            assertEquals("first_name = #{x} AND last_name = ${y", renderRaw("firstName = #{x} AND lastName = ${y", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);

            // One token with 16,000 unterminated markers.
            final String glued = "a" + ("#{b" + (char) 0xA0).repeat(16_000);
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> renderRaw(glued, false, new int[1]));

            // 64,000 unterminated markers: the pre-fix per-marker rescan took ~10 s here, the memoized check under 100 ms.
            final String expr = "${a ".repeat(64_000);
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final List<String> tokens = tokenizer.tokenize(expr);
            final StringBuilder sb = new StringBuilder(expr.length());

            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> assertEquals(-1, QueryUtil.appendRawExpression(sb, expr, tokens, tokenizer, false, w -> w.toLowerCase(), w -> w)));
            assertEquals(expr, sb.toString());
        }

        @Test
        void testAppendRawExpressionPreservesLineBreakAcrossRetainedBlockCommentBetweenStringLiterals() {
            final String expr = "'a' /* /* nested */ */\n'b'";
            final StringBuilder sb = new StringBuilder();
            final int verbatimFrom = QueryUtil.appendRawExpression(sb, expr, QueryUtil.tokenizeExpression(expr), SqlParser.tokenizer(), false, word -> word,
                    word -> word);
            assertEquals(-1, verbatimFrom);
            assertEquals(expr, sb.toString());

            final String withColumn = "colName = 'a' /* /* nested */ */\n'b'";
            final StringBuilder sb2 = new StringBuilder();
            final int verbatimFrom2 = QueryUtil.appendRawExpression(sb2, withColumn, QueryUtil.tokenizeExpression(withColumn), SqlParser.tokenizer(), false,
                    w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE), w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE));
            assertEquals(-1, verbatimFrom2);
            assertEquals("col_name = 'a' /* /* nested */ */\n'b'", sb2.toString());

            final String singleLine = "'a' /* /* nested */ */ 'b'";
            final StringBuilder sb3 = new StringBuilder();
            QueryUtil.appendRawExpression(sb3, singleLine, QueryUtil.tokenizeExpression(singleLine), SqlParser.tokenizer(), false, word -> word, word -> word);
            assertEquals(singleLine, sb3.toString());
        }

        @Test
        void testLineCommentReadingsDoNotWaitForTheirTrigger() {
            // Oracle (q'...'), BigQuery ('''...''') and CockroachDB (b'\'...') readings run even before their trigger appears.
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = e'\\' -- c"));
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("` AS \\` WHERE `--"));
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("' HAVING ''e'?#'\n AND ' UNION '--+"));
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("' WHERE '#'\n GROUP BY '--\r"));
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("#x'\n//"));
            // Ordinary text stays clear.
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = '-- c' AND y = q'[a]'"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = 'a -- b' AND y = '#c'"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("price - 1 AND tag = '$a'"));
        }

        // the space token the tokenizer leaves for a stripped trailing comment is not rendered ("c -- d" rendered as "c ",
        // which reached real SQL as "WHERE (id = 1 ) AND ..."); plain trailing whitespace and an inner comment render as before.
        @Test
        void testTrailingStrippedCommentLeavesNoTrailingSpace() {
            final int[] verbatimFrom = { 0 };

            assertEquals("c", renderRaw("c -- d", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);
            assertEquals("c", renderRaw("c /* d */", false, verbatimFrom));
            assertEquals("c", renderRaw("c /* a */ /* b */", false, verbatimFrom));
            assertEquals("c", renderRaw("c # d", false, verbatimFrom));
            assertEquals("c", renderRaw("c -- d\n  ", false, verbatimFrom));
            assertEquals("first_name = 'x'", renderRaw("firstName = 'x' -- note", false, verbatimFrom));
            assertEquals("a = #{a}", renderRaw("a = #{a} -- x", false, verbatimFrom));
            assertEquals("", renderRaw("-- only a comment", false, verbatimFrom));

            // Unchanged: an inner comment collapses to one space, and whitespace without a comment after it is kept.
            assertEquals("c e", renderRaw("c -- d\n e", false, verbatimFrom));
            assertEquals("c ", renderRaw("c ", false, verbatimFrom));
            assertEquals("c ", renderRaw("c   ", false, verbatimFrom));

            assertEquals("id = 1", SqlExpression.of("id = 1 -- c").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("c", SqlExpression.of("c /* d */").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT id FROM account WHERE (id = 1) AND (name = ?)",
                    PSC.select("id").from("account").where(Filters.and(Filters.expr("id = 1 -- c"), Filters.eq("name", "x"))).build().query());
        }

        @Test
        void testAlternativeQuotesDoNotHideAnOpenComment() {
            for (final String literal : List.of("q'[it's]'", "nQ'(it's)'", "'''it's'''", "\"\"\"a\"b\"\"\"")) {
                final String line = literal + " -- tail";
                final String block = literal + " /* tail " + literal.charAt(literal.length() - 1);
                assertEquals(line + "\n", QueryUtil.terminateLineComment(line));
                assertEquals(line + "\n", QueryUtil.terminateLineComment(line + "\n"));
                assertTrue(QueryUtil.hasUnterminatedBlockComment(block), block);
                assertFalse(QueryUtil.hasUnterminatedBlockComment(block + " */"), block);
            }
        }

        @Test
        void testCommentReadingsIgnoreAnIrrelevantTailAfterTheLastOpener() {
            final String tail = "x".repeat(65_536);
            final String prefix = "/* \\ \r # [ --x $$x$$ */ /* done */ ";
            assertFalse(QueryUtil.hasUnterminatedBlockComment(prefix + tail));
            assertTrue(QueryUtil.hasUnterminatedBlockComment(prefix + tail + " /* unfinished"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("/* complete */ " + tail + " ' [ # -- $$"));
        }

        @Test
        void testCommentScanningAcrossQuoteAndLineEndingModes() {
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT '\\' , `\\` -- /*"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("b'x\\'y' AND c = 'C:\\' -- end\r /* open '"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a[1 /* unfinished"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("[a -- /*"));
        }

        @Test
        void testCommentValidationChecksTheCompleteReading() {
            for (final String text : List.of("arr['a]'] = '[' -- c", "arr['a]'] -- [ --", "(arr)['a]'] -- [ --", "fn()['a]'] = '[' -- c",
                    "\"arr\"['a]'] = '[' -- c", "ARRAY ['a]'] = '[' -- c", "a # 'b\n' -- c")) {
                assertEquals(text + "\n", QueryUtil.terminateLineComment(text));
            }
            assertEquals("[first] [-- quoted]", QueryUtil.terminateLineComment("[first] [-- quoted]"));
            assertFalse(QueryUtil.hasSqlTokenOutsideComments("/* outer /* inner */ id"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a # \"\n'a\\'' \"b\\\" /* \" '"));
            for (final String prefix : List.of("b", "B")) {
                final String mixed = "a = " + prefix + "'x\\'y' AND c = 'C:\\' ";
                // The final apostrophe closes an ordinary misreading after the block opener.
                assertTrue(QueryUtil.hasUnterminatedBlockComment(mixed + "/* open '"));
                assertEquals(mixed + "-- c\n", QueryUtil.terminateLineComment(mixed + "-- c"));
                assertFalse(QueryUtil.hasUnterminatedBlockComment("a = " + prefix + "'x\\'y' /* closed */"));
            }
        }

        @Test
        void testLastOpenerInsideQuotedRegionsUsesDialectCommentRules() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("'a\\'/*'"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("$$'$$ /* x '"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("$$'a /* x '"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("/* a */ \"/*\""));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("[a/*b]"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a # it's\n/* x 'y'"));
            // The apostrophe belongs to an H2 line comment or an Oracle literal. It cannot hide the next opener.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a // it's\n/* x 'y'"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("n = q'[it's]' /* x '"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a // it's\n/* x 'y' */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("n = q'[it's]' /* x ' */"));
        }

        @Test
        void testSkipsStillReadPastTheLastOpenerToFindClosers() {
            final String tail = "x".repeat(4096);
            assertFalse(QueryUtil.hasUnterminatedBlockComment("'/*" + tail + "'"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("'/*" + tail));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("\"/*" + tail + "\""));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + tail + " */ */"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + tail + " */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("-- /*" + tail));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("--x /*" + tail));
        }

        @Test
        void testDialectLineCommentsAndUnclosedQuotedBlockCommentReadings() {
            // Escaped backtick combined with escaped single/double quotes in MySQL block-comment reading.
            assertTrue(QueryUtil.hasUnterminatedBlockComment("SELECT `a\\` \"b\\\" \" /* open \" `"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT `a\\` /* ok */ 'b\\' "));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT `a\\` /* ok */ \"b\\\" "));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT `a\\` /* ok */"));

            // Repeated unclosed quote/bracket delimiters before a closed block comment and trailing operators.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT `open \\` /* a */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT \"open \\\" /* a */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT 'open \\' /* a */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT [open [ /* a */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT [a]] [open /* a */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT /* ok */ /"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT /* ok */ -"));
            assertEquals(9, QueryUtil.nestedBlockCommentEnd("/* a * b */", 2));

            // endsInDialectLineComment: bracket after close loops back to an earlier subscript vs non-array bracket.
            assertTrue(QueryUtil.endsInDialectLineComment("SELECT (ARRAY['x']) '[' -- c"));
            assertFalse(QueryUtil.endsInDialectLineComment("SELECT [a] '[ -- c'"));
            assertFalse(QueryUtil.endsInDialectLineComment("SELECT [a] '[' '[' -- c"));

            // endsInUntriggeredDialectLineComment: BigQuery # + non-MySQL "--+" and CockroachDB lone CR with/without b'\'.
            assertTrue(QueryUtil.endsInUntriggeredDialectLineComment("SELECT # c\n --+ x"));
            assertTrue(QueryUtil.endsInUntriggeredDialectLineComment("SELECT '''a''' # c\n --+ x"));
            assertTrue(QueryUtil.endsInUntriggeredDialectLineComment("SELECT \"\"\"a\"\"\" # c\n --+ x"));
            assertFalse(QueryUtil.endsInUntriggeredDialectLineComment("SELECT '''a''' # c\n --+ x\n"));
            assertFalse(QueryUtil.endsInUntriggeredDialectLineComment("SELECT \"\"\"a\"\"\" # c\n --+ x\n"));
            assertTrue(QueryUtil.endsInUntriggeredDialectLineComment("SELECT 1 -- c\r x"));
            assertTrue(QueryUtil.endsInUntriggeredDialectLineComment("SELECT b'a' -- c\r x"));
            assertFalse(QueryUtil.endsInUntriggeredDialectLineComment("SELECT b'a\\' -- c\r x"));
            assertFalse(QueryUtil.endsInUntriggeredDialectLineComment("SELECT B'a\\' -- c\r x"));

            // isClosedUnderDialectReadings: each of Oracle, BigQuery triple-quote, and CockroachDB byte-string readings.
            assertTrue(QueryUtil.isClosedUnderDialectReadings("SELECT 1"));
            assertFalse(QueryUtil.isClosedUnderDialectReadings("SELECT q'[open"));
            assertFalse(QueryUtil.isClosedUnderDialectReadings("SELECT '''open"));
            assertFalse(QueryUtil.isClosedUnderDialectReadings("SELECT b'a\\'"));
            assertFalse(QueryUtil.isClosedUnderDialectReadings("SELECT 1 -- c\r x"));
        }
    }

    @Nested
    class MyBatisMarkerBoundaries {
        // MyBatis replaces each #{...} marker with '?' before MySQL reads the text. An earlier '#' comment that hides a quote must
        // not hide the "/*" on the marker's line, and a "*/" or quote inside a marker closes nothing.
        @Test
        void testHasUnterminatedBlockCommentReadsMyBatisSubstitutedText() {
            assertTrue(QueryUtil.hasUnterminatedBlockComment("# '\n#{x} /* '"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("x # '\n#{x} /* '"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a = 1 /* x #{b,jdbcTypeName=*/} "));
            assertTrue(QueryUtil.hasUnterminatedBlockComment("a = '#{b,jdbcTypeName='}' /* '"));

            // Closed both before and after substitution.
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a = #{x} /* c */ AND b = #{y}"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("# '\n#{x} /* ' */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a = '#{x}' /* c */"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a = #{x} /* #{y} */"));
        }

        // The condition package reports an ambiguous marker with the builders' wording through these public helpers.
        @Test
        void testAmbiguousMyBatisMarkerPublicHelpers() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.hasAmbiguousMyBatisMarker(null));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("a = #{b,jdbcTypeName='} AND c = 1 -- '"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("a = #{b} AND c = 1 /* x"));
            assertEquals("x must not contain " + QueryUtil.ambiguousMyBatisMarkerDefect() + ": a", QueryUtil.ambiguousMyBatisMarkerMessage("x", "a"));
            assertTrue(QueryUtil.ambiguousMyBatisMarkerDefect().startsWith("a MyBatis #{...} marker whose body holds a quote, comment or escape character"));
        }

        // MyBatis replaces "#{b,jdbcTypeName='}" with '?', so "a = #{b,jdbcTypeName='} AND c = 1 -- '" reaches MySQL as
        // "a = ? AND c = 1 -- '": a trailing comment that every reading of the text as written took for a closed string.
        @Test
        void testHasAmbiguousMyBatisMarkerFlagsBodiesThatHideQuoteOrCommentDelimiters() {
            for (final String sql : new String[] { "a = #{b,jdbcTypeName='} AND c = 1 -- '", "a = #{b,jdbcTypeName='} AND c = 1 # '",
                    "a = #{b,jdbcTypeName=\"} AND c = 1 -- \"", "a = #{b,x=`}", "a = #{b,x=\\} -- c}", "a = #{a--b}", "a = #{a-- b}", "a = #{a#}",
                    "a = #{a #{b}", "#{".repeat(3) + "}", "a = #{a//b}", "a = #{b,x=/*}", "a = #{b,jdbcTypeName=*/}", "a = #{a,b=[} -- ]", "a = #{a,b=]}",
                    "a = #{a,b=$$} -- $$", "a = #{a,b=$x$}", "a = 1 \\#{a}", "a = #{map['k}", "a = #{map[']']}", "a = #{map['k'] '}", "a = #{a,\n b='} -- '",
                    "a = 1 -- note #{a,\n b}", "a = 1 # note #{a,\r\n b}", "[x #{m[0]} ' y] -- c", "a = #{p} AND b = #{q,x='}" }) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
                assertTrue(QueryUtil.hasUnterminatedBlockComment(sql), sql);
            }

            // Real binding syntax, OGNL index keys, and text MyBatis leaves alone stay accepted.
            for (final String sql : new String[] { "a = 1", "a = #{a}", "a = #{ a }", "a = #{b,jdbcTypeName=FOO}", "a = #{userName, jdbcType=VARCHAR}",
                    "a = #{b,javaType=int,jdbcType=NUMERIC,numericScale=2}", "a = #{b, typeHandler=com.x.Outer$Inner}", "a = #{b:VARCHAR}",
                    "a = #{(b):VARCHAR}", "a = #{list[0].lastName}", "a = #{map['k']}", "a = #{map[\"k\"], jdbcType=VARCHAR}", "a = #{map['it''s']}",
                    "a = #{a}[1]", "a = '#{x}'", "a = #{", "a = #{x", "a = #{}", "a = #{ }", "a = #{x,\n jdbcType=VARCHAR}", "a = ${x}", "a = #{a} -- it's",
                    "[x] = #{m[0]}", "a[1] = #{m[0]} AND b = #{n[1]}" }) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
                assertFalse(QueryUtil.hasUnterminatedBlockComment(sql), sql);
            }

            // Linear: successive markers are scanned from the previous closing brace, and backward scans stop at the previous line.
            final String many = "#{a} ".repeat(100_000) + "#{l[0]} ".repeat(100_000) + "#{x,\n y} ".repeat(50_000);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(many)));
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(many + "#{q,x='}")));
        }

        @Test
        void testQuotedMapKeyIsAcceptedAfterTextThatLeavesNoQuoteOpen() {
            // Backtick names, $1, a backslash that no reading takes for an escaped quote, and a finished "-- " comment leave no
            // quote open, so the quotes in a later map key change nothing. The first line-comment check benefits as well.
            for (final String prefix : List.of("`a` = ", "`a b`.`c-d` = ", "`a``b` = ", "tag = $1 AND a = ", "v$session.x = ", "a = ${t} AND b = ",
                    "x LIKE 'a\\_b' AND a = ", "x = 'C:\\\\' AND a = ", "x = 'a\\\"b' AND a = ", "x = 1 -- it's\n AND a = ", "x = 1 --\tit's\r\n AND a = ",
                    "x = 1 -- \"q [z $$ /* `\n-- it's\n AND a = ")) {
                for (final boolean bracketIdentifiers : new boolean[] { true, false }) {
                    for (final String marker : List.of("#{map['k']}", "#{map[\"k\"]}", "#{x,\n y}")) {
                        assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(prefix + marker, 0, bracketIdentifiers, true), prefix + marker);
                    }
                }
            }

            // Some dialect may still be inside a quote here.
            for (final String prefix : List.of("x = 'a ", "`a = ", "`it's` = ", "`a\\` = ", "x = 'C:\\' AND a = ", "x = 'it\\'s' AND a = ",
                    "x = 'a\\\\\\' AND a = ", "x = $$ AND a = ", "x = $t$ AND a = ", "x = q'[a]' AND a = ", "x = \\ AND a = ", "x = 1 --it's\n AND a = ",
                    "x = 1 # it's\n AND a = ", "x = 1 // it's\n AND a = ", "x = q'k it's ")) {
                for (final boolean bracketIdentifiers : new boolean[] { true, false }) {
                    assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(prefix + "#{map['k']}", 0, bracketIdentifiers, true), prefix);
                }
            }
            // The line-comment check stays conservative after a delimiter in an earlier comment.
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("x = 1 -- it's\n AND u = 'https://a' AND b = #{x,\n y}"));
            // A comment that is still open swallows the text after a line feed that MyBatis drops.
            for (final String prefix : List.of("`a` = 1 -- it's ", "`a` = 1 -- it's\r AND b = ", "tag = $1 -- ' AND b = ", "x = 'a\\_b' -- ' AND b = ")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(prefix + "#{x,\n y}"), prefix);
            }

            // The state saved between appends gives the answers of a full scan.
            final QueryUtil.MyBatisMarkerContext prefix = new QueryUtil.MyBatisMarkerContext();
            final String first = "`a` = #{m['k']}";
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(first, 0, true, true, prefix));
            final String second = first + " AND b = 1 -- it's #{p}";
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(second, first.length(), true, true, prefix));
            final String third = second + " still 'open\n AND c = #{m['k']}";
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(third, second.length(), true, true, prefix));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(second + " #{x,\n y}", second.length(), true, true, prefix));

            final String many = "`a` = $1 -- it's\n AND 'a\\_b' = #{m['k']} AND v$abcdefghij = 1 ".repeat(50_000);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(many)));
        }

        // V5-1: the literal-aware context scan read q'[it's]' and '''it's''' as two plain literals, so the "-- '" after them looked
        // quoted; Oracle (q-quote) and BigQuery (triple quote) read one literal and a real comment that swallows the marker's line.
        @Test
        void testHasAmbiguousMyBatisMarkerKeepsCandidateAfterQuoteReadingsDisagree() {
            for (final String sql : new String[] { "x = q'[it's]' -- ' AND d = #{x,\n jdbcType=INTEGER}", "x = q'{it's}' -- ' AND d = #{x,\n jdbcType=INTEGER}",
                    "x = nq'!it's!' -- ' AND d = #{x,\n jdbcType=INTEGER}", "x = Q'(it's)' # ' AND d = #{x,\n jdbcType=INTEGER}",
                    "x = NQ'<it's>' // ' AND d = #{x,\n jdbcType=INTEGER}", "x = q'[a]' -- ' AND d = #{x,\n jdbcType=INTEGER}",
                    "x = '''it's''' -- ' AND d = #{x,\n jdbcType=INTEGER}", "x = \"\"\"it\"s\"\"\" -- \" AND d = #{x,\n jdbcType=INTEGER}",
                    "x = 'a''''b' -- ' AND d = #{x,\n jdbcType=INTEGER}", "x = E'it\\'s' -- ' AND d = #{x,\n jdbcType=INTEGER}",
                    "x = \\ 'a' -- ' AND d = #{x,\n jdbcType=INTEGER}", "x = [it's] -- ' AND d = #{x,\n jdbcType=INTEGER}" }) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
                assertTrue(QueryUtil.hasUnterminatedBlockComment(sql), sql);
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(sql, 0, false, false), sql);
            }

            // EXT-7 shapes with plain literals only stay accepted.
            for (final String sql : new String[] { "name LIKE '%[%' AND id = #{ids[0]}", "url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}",
                    "url LIKE '%--%' AND id = #{id,\n jdbcType=INTEGER}", "a = 'it''s' AND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}",
                    "a = '' AND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}",
                    "seq = 'x' AND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}" }) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
            }
        }

        // V4-2/V4-4/V4-5: the line-comment look-back runs to the previous '\n' (a lone '\r' ends no MySQL/SQLite comment), a lone
        // '\r' in a body is rejected, the outer-'[' rule applies only under a bracket-identifier reading and only when the text
        // up to the next ']' could open something, and only a '$' that can delimit a dollar quote counts.
        @Test
        void testHasAmbiguousMyBatisMarkerReadsLineFeedsBracketsAndDollarTagsPrecisely() {
            for (final String sql : new String[] { "a = 1 -- c\r AND b = #{x,\n jdbcType=VARCHAR}", "a = 1 # c\r AND b = #{x,\n y}",
                    "a = 1 // c\r AND b = #{x,\n y}", "a = #{x\r}", "a = #{x,\r jdbcType=VARCHAR}", "[a]] #{m[0]} ' b] -- c", "[a #{m[0]}]] ' b] -- c",
                    "[a #{m[0]} b", "[a #{m[0]} #{n,x='} b]", "a = #{a,b=$$}", "a = #{a,b=$x$}", "$q$ x #{a,t=O$q$D} $q$", "a = #{a,b=\u3000$x$}",
                    // literals are trusted only where every reading agrees on them, and only from a line start in code
                    "url LIKE 'x' -- c\r AND id = #{id,\n y}", "x = 'a\nb' -- c' AND d = #{x,\n y}", "x = 'C:\\' -- c' AND d = #{x,\n y}",
                    "x = $$ ' $$ -- c' AND d = #{x,\n y}", "x = `a` -- c\r AND d = #{x,\n y}", "[a '%' #{m[0]} ' b] -- c",
                    "x = 1 /* ' */ -- c' AND d = #{x,\n y}", "x[ -- ] AND b = #{x,\n y}" }) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
                assertTrue(QueryUtil.hasUnterminatedBlockComment(sql), sql);
            }

            for (final String sql : new String[] { "a = ANY(ARRAY[#{ids[0]}, #{ids[1]}])", "arr[#{p.list[1]}] = 1", "tags[#{idx}] = #{v}",
                    "SELECT #{a, option=x} + #{row[0]}, arr[#{ids[1]}]", "a = #{x,typeHandler=com.foo.Outer$Inner$Deep}",
                    "a = #{x,javaType=com.x.Outer$Inner,typeHandler=com.x.Outer$Handler}", "a = #{x,\r\n jdbcType=VARCHAR}", "x = 'p' -- c\na = #{x,\n y}",
                    "a = ${t} AND b = #{x,typeHandler=a.B$C$D}", "a = 1 -- c\n AND b = #{x,\n jdbcType=VARCHAR}",
                    // EXT-7: a '[', '//', '--' or '#' inside a string literal on the marker's line opens nothing
                    "name LIKE '%[%' AND id = #{ids[0]}", "url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}",
                    "url LIKE '%--%' AND id = #{id,\n jdbcType=INTEGER}", "a = 'x''#' AND m = #{map['k']} AND b = #{x,\n y}",
                    "a = 1\nAND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}", "arr[1] = 'https://' AND b = #{x,\n y}" }) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
                assertFalse(QueryUtil.hasUnterminatedBlockComment(sql), sql);
            }

            // Target readings: no bracket identifiers (PostgreSQL arrays), no dollar quotes (MySQL).
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("a = ANY(ARRAY[#{ids[0]}, 'x'])", 0, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("a = ANY(ARRAY[#{ids[0]}, 'x'])", 0, false, true));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("a = #{a,b=$$} -- $$", 0, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("a = #{a,b=$$} -- $$", 0, true, false));
            assertFalse(QueryUtil.hasUnterminatedBlockCommentAfterMarkerCheck("a = ANY(ARRAY[#{ids[0]}, 'x'])", true));

            // Markers before 'from' are context only; a StringBuilder is read in place.
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{a,x='} #{b}", 0, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(new StringBuilder("#{a,x='} #{b}"), 8, true, true));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(new StringBuilder("a = 1 -- c} b = #{x,\n y}"), 11, true, true));

            assertEquals(1, QueryUtil.unclosedMyBatisMarkerState("a = #{b"));
            assertEquals(1, QueryUtil.unclosedMyBatisMarkerState("a = #{x} AND b = #{y"));
            assertEquals(0, QueryUtil.unclosedMyBatisMarkerState("a = #{b}"));
            assertEquals(0, QueryUtil.unclosedMyBatisMarkerState("a = '}'"));
            assertEquals(-1, QueryUtil.unclosedMyBatisMarkerState("a = 1"));
            assertEquals(-1, QueryUtil.unclosedMyBatisMarkerState(""));

            // Linear: bracket spans found clean are not scanned again, and the dollar-quote opener is looked for once.
            final String array = "a = ANY(ARRAY[" + "#{ids[0]}, ".repeat(100_000) + "#{ids[1]}])";
            final String handlers = "#{x,typeHandler=a.O$I$D} ".repeat(100_000);
            final String lines = "a = 1 -- c\r" + "AND b = #{x,\n y} ".repeat(100_000);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(array));
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(handlers));
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(handlers + "$q$ #{x,typeHandler=a.O$q$D}"));
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(lines));
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(lines.substring(lines.indexOf('\r') + 1)));
            });
        }

        @Test
        void testMyBatisMapKeysRequireCompleteQuotedElements() {
            // strict OGNL quoted-key grammar inside [...] rejects Oracle q-quotes, unquoted stray quotes, and triple quotes.
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("a = #{map[q'(']} AND b = 1"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("a = #{map['a')'b']} AND b = 1"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("a = #{map['''k''']} AND b = 1"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("a = #{map['k']} AND b = #{map['']} AND c = #{map['it''s']}"));
        }

        @Test
        void testPositionalOffsetsIncludeLeadingWhitespaceAndIgnoreQuotedMarkers() {
            final String sql = " \t\r\n SELECT '?' AS literal, ? AS first_value FROM t WHERE id = ? ";
            assertArrayEquals(new int[] { sql.indexOf("? AS first_value"), sql.lastIndexOf('?') }, QueryUtil.positionalParameterOffsets(sql));
        }

        @Test
        void testConvertPropNameKeepsVariablesMarkersAndKeywordsLikeBuilders() {
            // Under SNAKE_CASE @rowNum and @row_num are different variables, and CURRENT_USER must stay a keyword.
            assertEquals("@rowNum", QueryUtil.convertPropName("@rowNum", NamingPolicy.SNAKE_CASE));
            assertEquals("@@rowCount", QueryUtil.convertPropName("@@rowCount", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("$myVar", QueryUtil.convertPropName("$myVar", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("CURRENT_USER", QueryUtil.convertPropName("CURRENT_USER", NamingPolicy.CAMEL_CASE));
            assertEquals("CURRENT_TIMESTAMP", QueryUtil.convertPropName("CURRENT_TIMESTAMP", NamingPolicy.SNAKE_CASE));
            assertEquals("DAY_HOUR", QueryUtil.convertPropName("DAY_HOUR", NamingPolicy.CAMEL_CASE));
            assertEquals("Default", QueryUtil.convertPropName("Default", NamingPolicy.SNAKE_CASE));
            for (final NamingPolicy policy : NamingPolicy.values()) {
                for (final String name : List.of("@var", "$x", "TRUE")) {
                    assertEquals(name, QueryUtil.convertPropName(name, policy), policy + ": " + name);
                }
            }
            assertEquals("@rowNum = 1", Filters.eq("@rowNum", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CURRENT_USER = 1", Filters.eq("CURRENT_USER", 1).toSql(NamingPolicy.CAMEL_CASE));

            // Each of them renders as the builders render it.
            for (final String name : new String[] { "@rowNum", "$myVar", "CURRENT_USER", "t.@xY", "x@yZ", "ORDER", "a$bC", "t.firstName" }) {
                final String query = PSC.select("id").from("t").where(Filters.eq(name, 1)).build().query();
                assertEquals(query.substring(query.indexOf("WHERE ") + 6, query.length() - 4), QueryUtil.convertPropName(name, NamingPolicy.SNAKE_CASE), name);
            }

            // Plain names, '$' inside a name and temporary tables are still converted.
            assertEquals("a$b_c", QueryUtil.convertPropName("a$bC", NamingPolicy.SNAKE_CASE));
            assertEquals("#temp.first_name", QueryUtil.convertPropName("#temp.firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("user_name", QueryUtil.convertPropName("userName", NamingPolicy.SNAKE_CASE));
            assertEquals("order", QueryUtil.convertPropName("order", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testRawTokenAlignmentAfterHashCommentAndAdjacentMarker() {
            final int[] from = new int[1];
            final String prefix = "firstName # ignored\n ##{bindName} + ";
            assertEquals("first_name ##{bindName} + 'a'\n'b'", renderRaw(prefix + "'a'\n'b'", false, from));
            assertEquals("first_name ##{bindName} + $$a  b$$ + last_name", renderRaw(prefix + "$$a  b$$ + lastName", false, from));
            assertEquals("first_name ##{bindName} + 'x\\'y' AND lastName", renderRaw(prefix + "'x\\'y' AND lastName", false, from));
            assertEquals(prefix.length(), from[0]);
        }

        @Test
        void testAmbiguousMarkersInBracketedExpressions() {
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} + #{b[1]} + #{c[2]}]"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[b[0]]} + #{b[1]}]"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} + #{b[1]"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} + #{b[1]} + 'x']"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("ARRAY[#{map[ 'a''b' \t ]}, #{map[\"b\"]}]"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['a'''b']}"));
            for (final String delimiter : List.of("'", "\"", "\u0060", "[", "$", "--", "/*", "//", "*/")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} " + delimiter + "]"), delimiter);
            }
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} / 2]"));
        }

        @Test
        void testAmbiguousMarkersInCharBufferRespectTheStartingPosition() {
            final CharBuffer input = CharBuffer.wrap("prefix #tmp #{map[0]} + #{a/*b*/} #");
            final int start = input.toString().indexOf("#{a");
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(input, -1, true, true));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(input, start, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(input, start + 1, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(CharBuffer.wrap("##table #{map[0]} #"), 0, true, true));
            assertEquals(0, input.position());
        }

        @Test
        void testAmbiguousMarkersInMapKeysAndDollarTags() {
            for (final String key : List.of("a]b", "a[b", "a\"b", "a'''b")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['" + key + "']}"), key);
            }
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map[\"a'b\"]}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['key' }"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{map[\t'key'\t]}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{map['']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{x,\n jdbcType=VARCHAR,\n mode=IN}"));
            for (final String tag : List.of("$$", "$a1$", "$tag_2$")) {
                final String marker = "#{id, " + tag + "}";
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(marker, 0, true, true), marker);
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(marker, 0, true, false), marker);
            }
            for (final String name : List.of("id$a1$", "A$tag$", "1$tag$", "_$tag$", "$a1!", "$a1")) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{" + name + "}"), name);
            }
        }

        @Test
        void testAmbiguousMarkersRespectCommentEndAndEscapedPrefix() {
            final String sql = "-- old comment\n'https://example' = #{id,\n jdbcType=INTEGER}";
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(sql));
            // A delimiter on the previous line could leave a region open under a different comment convention.
            for (final String delimiter : List.of("/*", "$", "[", "'", "\"", "\u0060")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("-- " + delimiter + "\n'https://example' = #{id,\n jdbcType=INTEGER}"), delimiter);
            }
            final String escaped = "\\#{text} 'https://example' = #{id,\n jdbcType=INTEGER}";
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(escaped, escaped.indexOf('}') + 1, true, true, new QueryUtil.MyBatisMarkerContext()));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! #{id */ }"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! #{id} */"));
        }

        @Test
        void testMyBatisMarkerContextNestedAndExecutableCommentsAndDelimiters() {
            // Nested block comments and unmatched '*/' set UNSURE; closed executable comments return to CODE.
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("/* outer /* inner */ #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("/* a * b / c */ #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("/*!50001 AND a = 1 */ AND b = #{map['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("/*!50001 /* nested */ AND b = #{map['k']} */"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("SELECT 1 */ AND b = #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("SELECT 1 * 2 AND b = #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("/*#{map['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("/* -- x #{a,\n b} */"));

            // Backtick and single-quote delimiter edges inside MyBatisMarkerContext.
            for (final String delimiter : List.of("'", "\"", "[", "$", "--", "//", "/*", "\\")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("`a" + delimiter + "b` #{map['k']}"), delimiter);
            }
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("`a-b` #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("`a/b` #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("'a\\b' #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("'a\\\\b' #{map['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("'a\\'b' #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("'a''b' #{map['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("'a''' #{map['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("'a''#{map['k']}"));

            // Bracket identifier delimiter edges inside MyBatisMarkerContext.
            for (final String delimiter : List.of("'", "\"", "`", "$", "[", "#", "--", "//", "/*", "*/")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[a" + delimiter + "b] #{map['k']}"), delimiter);
            }
            for (final String clean : List.of("a-b", "a/b", "a*b", "a]]b")) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[" + clean + "] #{map['k']}"), clean);
            }

            // Oracle q'/Q', triple quotes, dollar-quote tag boundaries, and prefix marker edges.
            for (final String sql : List.of("q'[a]' #{map['k']}", "Q'[a]' #{map['k']}", "'''a''' #{map['k']}", "\"\"\"a\"\"\" #{map['k']}",
                    "$t1$ #{map['k']}")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
            }
            for (final String sql : List.of("'' #{map['k']}", "'a' #{map['k']}", "$a#{map['k']}", "$abc #{map['k']}", "$1$ #{map['k']}", "v$t$ #{map['k']}",
                    "#{a} #{map['k']}")) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(sql), sql);
            }
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{open #{x", 7, true, true, new QueryUtil.MyBatisMarkerContext()));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{open #{map['k']}", 7, true, true, new QueryUtil.MyBatisMarkerContext()));

            // Line comments before multiline markers and bracket-line fallback context.
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("--x '\n ' -- ' #{x,\n jdbcType=INTEGER}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("// note\n #{x,\n jdbcType=INTEGER}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("# note\n #{x,\n jdbcType=INTEGER}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("--#{x,\n jdbcType=INTEGER}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[a -- ' ] #{x,\n jdbcType=INTEGER}", 0, false, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[a] -- ok\n #{x,\n jdbcType=INTEGER}", 0, false, true));

            // Multi-key markers, malformed key/bracket endings, and dollar tags reaching close.
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{map['a']['b']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['a''}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map[a'b']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['''']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{a'b}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map[0}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['a'}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{id, $tag123}", 0, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("$t:$ #{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("''#{map['k']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("a - b / c #{map['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map[''}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("'--' #{x,\n jdbcType=INTEGER}", 0, false, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[a'b] #{c[0]}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[a'b] #{c['k']}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} # x]"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{id, $t:$}", 0, true, true));

            // Direct checks for unclosedMyBatisMarkerState, isMyBatisCommentOrEscape, and non-marker '#{' in block-comment scan.
            assertEquals(-1, QueryUtil.unclosedMyBatisMarkerState("{a"));
            assertEquals(-1, QueryUtil.unclosedMyBatisMarkerState("a{b"));
            assertEquals(1, QueryUtil.unclosedMyBatisMarkerState("#{a"));
            assertEquals(0, QueryUtil.unclosedMyBatisMarkerState("#{a}"));
            assertEquals(-1, QueryUtil.unclosedMyBatisMarkerState("plain"));

            assertTrue(QueryUtil.isMyBatisCommentOrEscape('`', 'a'));
            assertTrue(QueryUtil.isMyBatisCommentOrEscape('\\', 'a'));
            assertTrue(QueryUtil.isMyBatisCommentOrEscape('#', 'a'));
            assertTrue(QueryUtil.isMyBatisCommentOrEscape('-', '-'));
            assertFalse(QueryUtil.isMyBatisCommentOrEscape('-', 'a'));
            assertTrue(QueryUtil.isMyBatisCommentOrEscape('/', '*'));
            assertTrue(QueryUtil.isMyBatisCommentOrEscape('/', '/'));
            assertFalse(QueryUtil.isMyBatisCommentOrEscape('/', 'a'));
            assertTrue(QueryUtil.isMyBatisCommentOrEscape('*', '/'));
            assertFalse(QueryUtil.isMyBatisCommentOrEscape('*', 'a'));

            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT /* ok */ '#{unclosed'"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT /* ok */ #{x}"));
        }
    }

    @Nested
    class ExecutableComments {
        // Shared by Join and the query builder: blanks only the delimiters of MySQL/MariaDB executable comments.
        @Test
        void testWithExecutableCommentDelimitersBlanked() {
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("orders o"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("orders o /* plain! */"));
            assertEquals("orders o     ON 1=1   ", QueryUtil.withExecutableCommentDelimitersBlanked("orders o /*! ON 1=1 */"));
            // "/*M!100000" (10 characters) and "*/" become spaces; the body, including its surrounding spaces, is kept.
            assertEquals("o " + " ".repeat(10) + " USING (x) " + "  ", QueryUtil.withExecutableCommentDelimitersBlanked("o /*M!100000 USING (x) */"));
            // An unterminated executable comment keeps its body and loses only the opener.
            assertEquals("o " + "   " + " ON 1", QueryUtil.withExecutableCommentDelimitersBlanked("o /*! ON 1"));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.withExecutableCommentDelimitersBlanked(null));
            assertEquals("fn(#{x}) b     ON 1=1   ", QueryUtil.withExecutableCommentDelimitersBlanked("fn(#{x}) b /*! ON 1=1 */"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("b #{} /*! ON 1=1 */"));
        }

        // MySQL's lexical rules decide which "/*!" opens an executable comment: one inside a quote, an ordinary block comment or a
        // line comment opens nothing, so it cannot pair with the real comment's "*/" and leave the real opener in place.
        @Test
        void testWithExecutableCommentDelimitersBlankedSkipsQuotesAndComments() {
            assertEquals("b `/*!`     ON 1=1   ", QueryUtil.withExecutableCommentDelimitersBlanked("b `/*!` /*! ON 1=1 */"));
            assertEquals("b '/*!'     ON 1=1   ", QueryUtil.withExecutableCommentDelimitersBlanked("b '/*!' /*! ON 1=1 */"));
            assertEquals("b \"/*!\"     ON 1=1   ", QueryUtil.withExecutableCommentDelimitersBlanked("b \"/*!\" /*! ON 1=1 */"));
            // Doubled quotes and (outside backticks) backslash escapes stay inside the quote.
            assertEquals("b 'it''s /*!'     x   ", QueryUtil.withExecutableCommentDelimitersBlanked("b 'it''s /*!' /*! x */"));
            assertEquals("b 'a\\' /*!'     x   ", QueryUtil.withExecutableCommentDelimitersBlanked("b 'a\\' /*!' /*! x */"));
            assertEquals("b `a``/*!`     x   ", QueryUtil.withExecutableCommentDelimitersBlanked("b `a``/*!` /*! x */"));
            // Ordinary block comments (not nested) and "--"/"#" line comments (ended only by '\n').
            assertEquals("b /* /*! x */     y   ", QueryUtil.withExecutableCommentDelimitersBlanked("b /* /*! x */ /*! y */"));
            assertEquals("b -- /*! x */\n     y   ", QueryUtil.withExecutableCommentDelimitersBlanked("b -- /*! x */\n /*! y */"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("b # /*! x \r /*! y */"));
            // "--" without a following space is no comment in MySQL.
            assertEquals("b --x     y   ", QueryUtil.withExecutableCommentDelimitersBlanked("b --x /*! y */"));
            // Inside the body quotes are still skipped: a quoted "*/" does not close the comment.
            assertEquals("b     a '*/' b    c", QueryUtil.withExecutableCommentDelimitersBlanked("b /*! a '*/' b */ c"));
        }

        @Test
        void testExecutableCommentReadingsCheckEachDistinctExpansionOnce() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.matchesExecutableComment(null, s -> true));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.matchesExecutableComment("b", null));
            for (final String text : List.of("b AS \"a\\\" /*! ON 1=1 */", "b 'a\\' /*! ON 1=1 */", "(SELECT 'a\\'b') AS \"n\\\" /*! ON 1=1 */")) {
                final List<String> seen = new ArrayList<>();
                assertFalse(QueryUtil.matchesExecutableComment(text, sql -> {
                    seen.add(sql);
                    return false;
                }));
                assertEquals(List.of(text.replace("/*!", "   ").replace("*/", "  ")), seen);
                assertTrue(QueryUtil.matchesExecutableComment(text, sql -> sql.contains(" ON ")));
            }
        }

        @Test
        void testExecutableCommentVersionDigitsMustBeAscii() throws Exception {
            // Unicode digits are not MySQL executable comment version digits; sql is checked before test.
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.matchesExecutableComment(null, null));
            final var exposeUnconditional = QueryUtil.class.getDeclaredMethod("exposeUnconditionalMySqlComments", String.class);
            exposeUnconditional.setAccessible(true);
            assertEquals("a = 1    \u06650000 AND b = 1   ", exposeUnconditional.invoke(null, "a = 1 /*!\u06650000 AND b = 1 */"));
            assertEquals(null, exposeUnconditional.invoke(null, "a = 1 /*!50000 AND b = 1 */"));
        }

        // Query builders now render MySQL executable comments as written; a body that opens a quote or comment (which their quote
        // and comment checks would read as inert comment text) or ends the statement is reported.
        @Test
        void testHasExecutableCommentHidingDelimiter() {
            for (final String sql : List.of("a = 1 /*! -- x */", "a = 1 /*! AND b = 'x */", "a = 1 /*!50001 AND b = 'x' */",
                    "a = 1 /*M!100000 ; DELETE FROM t */", "a = 1 /*! # x */", "a = 1 /*! AND `b` = 1 */", "a = 1 /*! /* x */", "a = 1 /*! AND b = \"x\" */",
                    "a = 1 /*! AND b = #{b */", "'a\\' /*! 'x */ '", "a = 1 /*m! AND b = 'x' */")) {
                assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter(sql), sql);
            }

            for (final String sql : List.of("a = 1", "a = 1 /*!50001 AND b = 2 */", "a = 1 /*! AND b = #{b} */", "a = 1 /* 'x */", "a = 1 /*+ 'x' */",
                    "a = '/*! it''s */' AND b = 1", "a = 1 -- /*! 'x */", "a = 1 # /*! 'x */", "a = `/*!` AND b = '*/'")) {
                assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter(sql), sql);
            }

            assertThrows(IllegalArgumentException.class, () -> QueryUtil.hasExecutableCommentHidingDelimiter(null));
            assertTrue(QueryUtil.executableCommentHidingDelimiterDefect().startsWith("a MySQL executable comment"));

            // Kept as tokens by the expression tokenizer, ordinary comments are still dropped.
            assertEquals(List.of("a", " ", "/*!50001 b */", " ", "c"), QueryUtil.tokenizeExpression("a /*!50001 b */ c"));
            assertEquals(List.of("a", " ", "/*M! b */", " ", "/*+ h */", " ", "c"), QueryUtil.tokenizeExpression("a /*M! b */ /*+ h */ c"));
            assertEquals(List.of("a", " ", "c"), QueryUtil.tokenizeExpression("a /* b */ c"));

            // Linear.
            final String many = "a = 1 /*! b */".repeat(100_000) + " /*! 'x */";
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter(many)));
        }

        @Test
        void testExecutableCommentsRespectMySqlLineCommentBoundaries() {
            for (final String comment : List.of("#", "-- ", "--\t", "--\u007f")) {
                assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ " + comment + " /*! ' */"), comment);
                assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ " + comment + "\n /*M! ' */"), comment);
            }
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ --x /*! ' */"));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! -- */"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! - */"));
        }

        @Test
        void testExecutableCommentReadingsAndEdgeDelimiters() {
            // matchesExecutableComment: short-circuits without '\', matches ANSI_QUOTES and NO_BACKSLASH_ESCAPES readings.
            assertFalse(QueryUtil.matchesExecutableComment("SELECT 1", s -> true));
            assertFalse(QueryUtil.matchesExecutableComment("SELECT 'a\\b'", s -> true));
            assertFalse(QueryUtil.matchesExecutableComment("SELECT 'a\\b' /* plain */", s -> true));
            assertTrue(QueryUtil.matchesExecutableComment("\"a\\\" /*! ON 1=1 */", sql -> sql.contains(" ON ")));
            assertTrue(QueryUtil.matchesExecutableComment("\"a\\\" 'b\\' /*! ON 1=1 */", sql -> sql.contains(" ON ")));
            assertFalse(QueryUtil.matchesExecutableComment("\"a\\\" 'b\\' /*! ON 1=1 */", sql -> false));
            assertFalse(QueryUtil.matchesExecutableComment("\"a\\\"\" /*! 1 */", sql -> false));
            assertFalse(QueryUtil.matchesExecutableComment("'a\\'' /*! 1 */", sql -> false));
            assertFalse(QueryUtil.matchesExecutableComment("\"a\\\" 'b\\'' /*! 1 */", sql -> false));

            // hasExecutableCommentHidingDelimiter: ANSI/standard escape readings, escaped markers, and truncated openers.
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("\"a\\\" /*! 'x */ \""));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("'a\\' /*! 1 */ '"));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! \\#{x} */"));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 'x"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1"));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! /*/"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT 1 != 2 /*"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT 1 != 2 /*M"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*!#{x}*/"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 4 / 2 */"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ -"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ /"));

            // exposeUnconditionalMySqlComments and withExecutableCommentDelimitersBlanked edge cases.
            assertNull(QueryUtil.exposeUnconditionalMySqlComments("SELECT \\#{x} /*! 1 */"));
            assertNull(QueryUtil.exposeUnconditionalMySqlComments("SELECT /*M! 1 */"));
            assertEquals("SELECT    ", QueryUtil.exposeUnconditionalMySqlComments("SELECT /*!"));
            assertEquals("#{x}     1   ", QueryUtil.exposeUnconditionalMySqlComments("#{x} /*! 1 */"));
            assertEquals("SELECT #{x}     1   ", QueryUtil.exposeUnconditionalMySqlComments("SELECT #{x} /*! 1 */"));
            assertEquals("SELECT     a *", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*! a *"));
            assertEquals("SELECT     /* inner */ 1   ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*! /* inner */ 1 */"));
            assertEquals("SELECT     /* inner", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*! /* inner"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /* unclosed /*! 1 */"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /* unclosed /*! 1"));
            assertEquals("SELECT     a * b   ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*! a * b */"));
            assertEquals("SELECT     -- a\n   ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*! -- a\n */"));
            assertEquals("SELECT --\u007F a\n     1   ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT --\u007F a\n /*! 1 */"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("SELECT 1 != 2 --"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("SELECT 1 != 2 /"));
            assertEquals("SELECT 4 / 2     1   ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT 4 / 2 /*! 1 */"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("SELECT 1 != 2 /*"));
            assertNull(QueryUtil.withExecutableCommentDelimitersBlanked("SELECT 1 != 2 /*M"));
            assertEquals("SELECT            1   ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*m!100000 1 */"));
            assertEquals("SELECT         ", QueryUtil.withExecutableCommentDelimitersBlanked("SELECT /*!50001"));
        }
    }

    @Nested
    class ArrayAccess {
        @Test
        void testArrayAccessRequiresAValidOpeningPosition() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.mayStartArrayAccess(null, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.mayStartArrayAccess("a[", -1));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.mayStartArrayAccess("a[", 2));
            assertTrue(QueryUtil.mayStartArrayAccess("ARRAY[", 5));
            assertFalse(QueryUtil.mayStartArrayAccess("[a]", 0));
            assertTrue(QueryUtil.mayStartArrayAccess("ARRAY [1]", 6));
            assertTrue(QueryUtil.mayStartArrayAccess("(ARRAY [1])", 7));
            assertFalse(QueryUtil.mayStartArrayAccess("xARRAY [1]", 7));
            assertTrue(QueryUtil.mayStartArrayAccess(") [1]", 2));
            assertTrue(QueryUtil.mayStartArrayAccess("\"a\" [1]", 4));
            assertTrue(QueryUtil.mayStartArrayAccess("a[0][1]", 4));
            assertFalse(QueryUtil.mayStartArrayAccess("[a] [1]", 4));
            assertTrue(QueryUtil.hasArrayAccess("ARRAY [1]"));
            assertFalse(QueryUtil.hasArrayAccess("[col]"));
        }

        @Test
        void testIsExpressionArrayBracketAndQuotedRegionsArrayAndDollarRunHelpers() {
            assertFalse(QueryUtil.isExpressionArrayBracket("[a]", 0));
            assertFalse(QueryUtil.isExpressionArrayBracket("ARRAY [a]", -1));
            assertFalse(QueryUtil.isExpressionArrayBracket("ARRAY [a]", 9));
            assertFalse(QueryUtil.isExpressionArrayBracket("ARRAY [a]", 2));

            final String spaced = "ARRAY [1, 2]";
            assertTrue(QueryUtil.isExpressionArrayBracket(spaced, spaced.indexOf('[')));
            final String grouped = "(ARRAY[a])[1]";
            assertTrue(QueryUtil.isExpressionArrayBracket(grouped, grouped.lastIndexOf('[')));
            final String scalarAlias = "SUM(a)[Bob's total]";
            assertFalse(QueryUtil.isExpressionArrayBracket(scalarAlias, scalarAlias.indexOf('[')));
            final String cardinalityAlias = "CARDINALITY(ARRAY[a])[ResultAlias]";
            assertFalse(QueryUtil.isExpressionArrayBracket(cardinalityAlias, cardinalityAlias.lastIndexOf('[')));

            final String sample = "(ARRAY[a])[1] $$hi$$";
            final QueryUtil.QuotedRegions regions = new QueryUtil.QuotedRegions(sample);
            assertFalse(regions.isExpressionArrayBracket(-1));
            assertFalse(regions.isExpressionArrayBracket(0));
            assertTrue(regions.isExpressionArrayBracket(sample.lastIndexOf('[')));
            final int dollarStart = sample.indexOf("$$");
            assertEquals(0, regions.dollarQuoteRunEnd(0, false));
            assertEquals(sample.length(), regions.dollarQuoteRunEnd(dollarStart, false));
            assertEquals(sample.length(), regions.dollarQuoteRunEnd(dollarStart, true));
            assertEquals(0, regions.completeDollarQuoteRunEnd(0));
            assertEquals(sample.length(), regions.completeDollarQuoteRunEnd(dollarStart));

            final String hashSample = "#temp WHERE id = 1 # comment";
            final IntPredicate hashMatcher = QueryUtil.hashPrefixedIdentifierMatcher(hashSample);
            assertFalse(hashMatcher.test(-1));
            assertFalse(hashMatcher.test(hashSample.length()));
            assertTrue(hashMatcher.test(0));
            assertFalse(hashMatcher.test(hashSample.indexOf("# ")));
        }
    }

    @Nested
    class LineCommentTermination {
        // Regression: QueryUtil.terminateLineComment (used by every condition renderer) missed a comment after a dollar-quoted
        // string holding a quote, so "(b = $$'$$ -- c) AND (id = ?)" commented out the rest of the WHERE clause.
        @Test
        void testTerminateLineCommentAfterDollarQuotedString() {
            assertEquals("$$'$$ -- c\n", QueryUtil.terminateLineComment("$$'$$ -- c"));
            assertEquals("$t$'$t$ -- c\n", QueryUtil.terminateLineComment("$t$'$t$ -- c"));
            assertEquals("a = $$\"$$ -- c\n", QueryUtil.terminateLineComment("a = $$\"$$ -- c"));
            // Read without dollar quotes, the text ends in a comment too: the extra line feed is harmless.
            assertEquals("$$-- c$$\n", QueryUtil.terminateLineComment("$$-- c$$"));

            assertEquals("$$a$$", QueryUtil.terminateLineComment("$$a$$"));
            assertEquals("$$'$$ -- c\n", QueryUtil.terminateLineComment("$$'$$ -- c\n"));
            // "a$$" is a name: the quote opens a string that holds the "--". So is "é$$"; a Unicode space is no name character on H2.
            assertEquals("a$$'$$ -- c", QueryUtil.terminateLineComment("a$$'$$ -- c"));
            assertEquals("é$$'$$ -- c", QueryUtil.terminateLineComment("é$$'$$ -- c"));
            assertEquals("　$$'$$ -- c\n", QueryUtil.terminateLineComment("　$$'$$ -- c"));
        }

        @Test
        void testTerminateLineCommentProtectsOnlyOpenCommentBoundaries() {
            for (final String sql : List.of("SELECT 1 -- tail", "SELECT 1 # tail", "SELECT '-- quoted' -- tail")) {
                assertEquals(sql + '\n', QueryUtil.terminateLineComment(sql));
            }

            for (final String sql : List.of("", "SELECT 1", "SELECT '-- quoted'", "SELECT '# quoted'", "SELECT [-- quoted]", "SELECT 1 /* tail */",
                    "SELECT [value] [-- alias]", "SELECT [i] + [a--b]", "SELECT [#tag -- label]", "SELECT 1 -- tail\n", "SELECT 1 # tail\r\n")) {
                assertSame(sql, QueryUtil.terminateLineComment(sql), sql);
            }

            assertThrows(IllegalArgumentException.class, () -> QueryUtil.terminateLineComment(null));
        }

        // a fragment without '-' and '#' can never end inside a line comment, so it is returned as is without the
        // multi-reading scan; fragments that do carry a comment opener keep their exact prior results.
        @Test
        void testTerminateLineCommentShortCircuitsFragmentsWithoutCommentOpeners() {
            // The dialect-neutral reading the short circuit relies on never takes an H2 "//" for a line comment.
            final String doubleSlash = "a // c";
            assertSame(doubleSlash, QueryUtil.terminateLineComment(doubleSlash));

            for (final String sql : List.of("age", "customer_account_number", "first_name = 'x' /* c */", "'--'", "a -- c\n", "a # c\r\n")) {
                assertSame(sql, QueryUtil.terminateLineComment(sql), sql);
            }

            assertEquals("a -- c\n", QueryUtil.terminateLineComment("a -- c"));
            assertEquals("a # c\n", QueryUtil.terminateLineComment("a # c"));
        }

        @Test
        void testTerminateLineCommentSupportsStandardAndEscapeStrings() {
            for (final String sql : List.of("'a\\' -- tail", "'a\\' # tail", "N'a\\' -- tail", "E'a\\' -- quoted' -- tail", "a\u0301E'a\\' -- tail")) {
                assertEquals(sql + '\n', QueryUtil.terminateLineComment(sql), sql);
            }
            for (final String sql : List.of("'a\\' -- tail\n", "'a\\'", "E'a\\' -- quoted'", "e'a\\' # quoted'")) {
                assertSame(sql, QueryUtil.terminateLineComment(sql), sql);
            }
        }
    }

    @Nested
    class ColumnToPropertyMapping {
        @Test
        void testColumnToPropertyMapExactNamesWinOverCaseFoldedAliases() {
            ImmutableMap<String, String> map = QueryUtil.columnToPropNameMap(CaseDistinctColumns.class);

            assertEquals("lowerCaseColumn", map.get("code"));
            assertEquals("upperCaseColumn", map.get("CODE"));
        }

        @Test
        void testColumnToPropertyMapFiltersExplicitColumnsExcludedByMetadata() {
            final ImmutableMap<String, String> map = QueryUtil.columnToPropNameMap(ReverseLookupFilteredEntity.class);

            assertEquals("visible", map.get("visible_column"));
            assertEquals("visible", map.get("VISIBLE_COLUMN"));
            assertFalse(map.containsKey("hidden_annotation_column"), map.toString());
            assertFalse(map.containsKey("hidden_table_column"), map.toString());
            assertFalse(map.containsValue("hiddenByAnnotation"), map.toString());
            assertFalse(map.containsValue("hiddenByTable"), map.toString());
        }

        @Test
        void testColumnToPropertyMapRespectsTableColumnExclusions() {
            ImmutableMap<String, String> map = QueryUtil.columnToPropNameMap(TestUser.class);

            assertEquals("name", map.get("user_name"));
            assertFalse(map.containsKey("tempData"), map.toString());
            assertFalse(map.containsValue("tempData"), map.toString());
        }

        // a Map class has no entity metadata in any of the three mapping methods (columnToPropNameMap threw "Not a bean class").
        @Test
        void testColumnToPropNameMap_MapEntityClassReturnsEmpty() {
            for (final Class<?> mapClass : List.of(HashMap.class, Map.class, UnmappedMap.class)) {
                assertSame(ImmutableMap.empty(), QueryUtil.columnToPropNameMap(mapClass), mapClass.getName());
                assertSame(ImmutableMap.empty(), QueryUtil.propToColumnNameMap(mapClass, NamingPolicy.SNAKE_CASE), mapClass.getName());
                assertSame(ImmutableMap.empty(), QueryUtil.propToColumnInfoMap(mapClass, NamingPolicy.SNAKE_CASE), mapClass.getName());
            }
        }

        @Test
        void testGetColumn2PropNameMap() {
            ImmutableMap<String, String> map = QueryUtil.columnToPropNameMap(Account.class);
            assertNotNull(map);
        }

        @Test
        void testGetColumn2PropNameMap_NullClass() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.columnToPropNameMap(null);
            });
        }
    }

    @Nested
    class PropertyToColumnMapping {
        @Test
        void testColumnAnnotatedBeanPropertyIsAPlainColumn() {
            // A bean-typed property marked @Column (e.g. a JSON column) is not a sub-entity: it maps to itself and is
            // qualified like any other column instead of being expanded into bogus "geo.lat" paths.
            final ImmutableMap<String, String> map = QueryUtil.propToColumnNameMap(ColumnBeanAddress.class, NamingPolicy.SNAKE_CASE);
            assertEquals("geo", map.get("geo"));
            assertFalse(map.containsKey("geo.lat"));
            assertEquals("SELECT ad.id AS \"id\", ad.street AS \"street\", ad.geo AS \"geo\" FROM address ad",
                    PSC.selectFrom(ColumnBeanAddress.class).build().query());
            assertEquals("SELECT ad.geo AS \"geo\" FROM address ad WHERE ad.geo = ?",
                    PSC.select("geo").from(ColumnBeanAddress.class).where(Filters.eq("geo", 1)).build().query());

            // Nested under a real sub-entity, the column is qualified by the sub-entity's table alias.
            final ImmutableMap<String, String> personMap = QueryUtil.propToColumnNameMap(ColumnBeanPerson.class, NamingPolicy.SNAKE_CASE);
            assertEquals("ad.geo", personMap.get("addr.geo"));
            assertFalse(personMap.containsKey("addr.geo.lat"));
            assertTrue(PSC.selectFrom(ColumnBeanPerson.class, true).build().query().contains("ad.geo AS \"addr.geo\""));
        }

        @Test
        void testPropertyToColumnMap() {
            ImmutableMap<String, String> map = QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SNAKE_CASE);
            assertNotNull(map);
        }

        @Test
        void testPropertyToColumnMap_DifferentPolicies() {
            ImmutableMap<String, String> lower = QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SNAKE_CASE);
            ImmutableMap<String, String> upper = QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SCREAMING_SNAKE_CASE);
            ImmutableMap<String, String> noChange = QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.NO_CHANGE);

            assertNotNull(lower);
            assertNotNull(upper);
            assertNotNull(noChange);
        }

        @Test
        void testPropertyToColumnMap_MapEntityClassReturnsEmpty() {
            // Map-assignable classes get an empty map (documented behavior).
            ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(HashMap.class, NamingPolicy.SNAKE_CASE);
            assertNotNull(result);
            assertTrue(result.isEmpty());
            assertSame(ImmutableMap.empty(), result);
            assertSame(ImmutableMap.empty(), QueryUtil.propToColumnInfoMap(HashMap.class, NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testPropertyToColumnMap_NoChange() {
            ImmutableMap<String, String> map = QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.NO_CHANGE);
            assertNotNull(map);
        }

        // a null entityClass is rejected like in the sibling methods, not answered with an empty map.
        @Test
        void testPropertyToColumnMap_NullEntityClassAndNullPolicyThrows() {
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnNameMap(null, null));
            assertTrue(error.getMessage().contains(cs.entityClass));
        }

        // a null entityClass is rejected like in the sibling methods, not answered with an empty map.
        @Test
        void testPropertyToColumnMap_NullEntityClassThrows() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnNameMap(null, NamingPolicy.SNAKE_CASE));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.propToColumnInfoMap(null, NamingPolicy.SNAKE_CASE));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.columnToPropNameMap(null));
        }

        @Test
        void testPropertyToColumnMap_NullNamingPolicyUsesSnakeCase() {
            ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(QueryUtilTest.AliaslessEntity.class, null);

            assertEquals("simple_value", result.get("simpleValue"));
        }

        @Test
        void testPropertyToColumnMap_UpperCase() {
            ImmutableMap<String, String> map = QueryUtil.propToColumnNameMap(Account.class, NamingPolicy.SCREAMING_SNAKE_CASE);
            assertNotNull(map);
        }

        @Test
        void testPropertyToColumnMap_WithSelfReferentialEntityDoesNotThrow() {
            ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(SelfReferentialEntity.class, NamingPolicy.SNAKE_CASE);

            assertEquals("id", result.get("id"));
            assertFalse(result.containsKey("parent.id"));
            assertFalse(result.containsKey("parent.parent"));
        }

        @Test
        void testPropertyToColumnMapCapsDeepNestedExpansion() {
            final ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(DeepNestedRoot.class, NamingPolicy.SNAKE_CASE);

            assertFalse(result.containsKey("middle.leaf.tail.value"));
            assertFalse(result.containsKey("middle.leaf.tail"));
        }

        @Test
        void testPropertyToColumnMapWithRepeatedNestedType() {
            final ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(NestedRoot.class, NamingPolicy.SNAKE_CASE);

            assertEquals("nested_leaf.value", result.get("branch.firstLeaf.value"));
            assertEquals("nested_leaf.value", result.get("branch.secondLeaf.value"));
        }

        @Test
        void testPropToColumnNameMapStopsAtCyclicReference() {
            // Direct cycle detection should stop recursive expansion instead of failing the entire lookup.
            final ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(SelfReferentialEntity.class, NamingPolicy.SNAKE_CASE);

            assertEquals("id", result.get("id"));
            assertTrue(result.keySet().stream().noneMatch(key -> key.startsWith("parent")), result.toString());
        }

        @Test
        void testExcludingSubEntityRootAlsoExcludesExpandedProperties() {
            Set<String> excluded = Collections.singleton("child");
            ImmutableList<String> names = QueryUtil.selectPropNames(ParentWithFilteredChild.class, true, excluded);

            assertEquals(Collections.singletonList("id"), names);

            String sql = PSC.selectFrom(ParentWithFilteredChild.class, true, excluded).build().query();
            assertEquals("SELECT id AS \"id\" FROM parent_with_filtered_child", sql);
        }

        @Test
        void testSqlBuilder_FromSelfReferentialEntityDoesNotFail() {
            String sql = PSC.select("id").from(SelfReferentialEntity.class).where(Filters.eq("id", 1L)).build().query();

            assertTrue(sql.contains("FROM self_referential_entity"));
            assertTrue(sql.contains("WHERE id = ?"));
        }
    }

    @Nested
    class InsertProperties {
        @Test
        void testGetInsertPropNames_EmptyExcluded() {
            Collection<String> props = QueryUtil.insertPropNames(Account.class, new HashSet<>());
            assertNotNull(props);
        }

        // get*PropNames now return immutable lists on BOTH paths ---

        @Test
        void testGetInsertPropNames_ReturnsImmutableListBothPaths() {
            // no-exclusion path
            ImmutableList<String> noExcl = QueryUtil.insertPropNames(TestUser.class, null);
            assertThrows(UnsupportedOperationException.class, () -> noExcl.add("x"));

            // exclusion path
            ImmutableList<String> withExcl = QueryUtil.insertPropNames(TestUser.class, new HashSet<>(Arrays.asList("email")));
            assertThrows(UnsupportedOperationException.class, () -> withExcl.add("x"));

            // entity-based no-exclusion path
            ImmutableList<String> entityNoExcl = QueryUtil.insertPropNames(new TestUser(), null);
            assertThrows(UnsupportedOperationException.class, () -> entityNoExcl.add("x"));
        }

        @Test
        void testGetInsertPropNames_WithClass() {
            Collection<String> props = QueryUtil.insertPropNames(Account.class, Collections.emptySet());
            assertNotNull(props);
        }

        @Test
        void testGetInsertPropNames_WithClassAndExcluded() {
            Set<String> excluded = new HashSet<>();
            excluded.add("createdTime");
            Collection<String> props = QueryUtil.insertPropNames(Account.class, excluded);
            assertNotNull(props);
        }

        @Test
        void testGetInsertPropNames_WithClassNullCheck() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.insertPropNames(null, Collections.emptySet());
            });
        }

        @Test
        void testGetInsertPropNames_WithEntity() {
            Account account = new Account();
            Collection<String> props = QueryUtil.insertPropNames(account, Collections.emptySet());
            assertNotNull(props);
        }

        @Test
        void testGetInsertPropNames_WithEntityNullCheck() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.insertPropNames((Object) null, Collections.emptySet()));
        }

        @Test
        void testGetInsertPropNames_WithExcludedProps() {
            Account account = new Account();
            Set<String> excluded = new HashSet<>();
            excluded.add("id");
            Collection<String> props = QueryUtil.insertPropNames(account, excluded);
            assertNotNull(props);
            assertFalse(props.contains("id"));
        }

        @Test
        void testGetInsertPropNamesWithClass() {
            Set<String> excludedProps = new HashSet<>();

            // Test without exclusions
            Collection<String> props = QueryUtil.insertPropNames(TestUser.class, excludedProps);
            assertNotNull(props);
            assertTrue(props.contains("id"));
            assertTrue(props.contains("name"));
            assertFalse(props.contains("email"));

            // Test with exclusions
            excludedProps.add("email");
            props = QueryUtil.insertPropNames(TestUser.class, excludedProps);
            assertTrue(props.contains("id"));
            assertTrue(props.contains("name"));
            assertFalse(props.contains("email"));
        }

        @Test
        void testGetInsertPropNamesWithEntity() {
            TestUser user = new TestUser();

            // Test with default ID value (should exclude ID)
            user.setId(null);
            Set<String> excludedProps = new HashSet<>();
            Collection<String> props = QueryUtil.insertPropNames(user, excludedProps);
            assertNotNull(props);
            assertFalse(props.contains("id"));
            assertTrue(props.contains("name"));
            assertFalse(props.contains("email"));

            // Test with non-default ID value (should include ID)
            user.setId(123L);
            props = QueryUtil.insertPropNames(user, excludedProps);
            assertTrue(props.contains("id"));
            assertTrue(props.contains("name"));
            assertFalse(props.contains("email"));

            // Test with excluded properties
            excludedProps.add("email");
            props = QueryUtil.insertPropNames(user, excludedProps);
            assertTrue(props.contains("name"));
            assertFalse(props.contains("email"));
        }

        @Test
        void testGetInsertUpdatePropNames_NoExclusionReturnStableInstance() {
            assertSame(QueryUtil.insertPropNames(TestUser.class, null), QueryUtil.insertPropNames(TestUser.class, null));
            assertSame(QueryUtil.updatePropNames(TestUser.class, null), QueryUtil.updatePropNames(TestUser.class, null));
        }
    }

    @Nested
    class SelectProperties {
        @Test
        void testGetSelectPropNames() {
            Collection<String> props = QueryUtil.selectPropNames(Account.class, false, Collections.emptySet());
            assertNotNull(props);
        }

        @Test
        void testGetSelectPropNames_ConcurrentFirstAccessReturnsSafelyPublishedStableInstance() throws InterruptedException {
            final int threadCount = 24;
            final ImmutableList<?>[] results = new ImmutableList<?>[threadCount];
            final CountDownLatch ready = new CountDownLatch(threadCount);
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(threadCount);
            final Thread[] threads = new Thread[threadCount];

            for (int i = 0; i < threadCount; i++) {
                final int index = i;
                threads[i] = new Thread(() -> {
                    ready.countDown();

                    try {
                        start.await();
                        results[index] = QueryUtil.selectPropNames(ConcurrentCacheEntity.class, false, null);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
                threads[i].setDaemon(true);
                threads[i].start();
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS), "Worker threads did not become ready");
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS), "Concurrent cache initialization did not complete");

            for (final Thread thread : threads) {
                thread.join();
            }

            assertNotNull(results[0]);
            assertTrue(results[0].contains("id"));
            assertTrue(results[0].contains("value"));

            for (int i = 1; i < results.length; i++) {
                assertSame(results[0], results[i]);
            }
        }

        @Test
        void testGetSelectPropNames_EmptyExcluded() {
            Collection<String> props = QueryUtil.selectPropNames(Account.class, false, new HashSet<>());
            assertNotNull(props);
        }

        @Test
        void testGetSelectPropNames_IncludeSubEntity() {
            Collection<String> props = QueryUtil.selectPropNames(Account.class, true, Collections.emptySet());
            assertNotNull(props);
        }

        @Test
        void testGetSelectPropNames_InstanceOverloadDelegatesToClass() {
            TestUser user = new TestUser();
            ImmutableList<String> viaInstance = QueryUtil.selectPropNames(user, false, null);
            ImmutableList<String> viaClass = QueryUtil.selectPropNames(TestUser.class, false, null);
            assertEquals(viaClass, viaInstance);
            assertTrue(viaInstance.contains("name"));
            assertFalse(viaInstance.contains("email"));
        }

        @Test
        void testGetSelectPropNames_InstanceOverloadNullCheck() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.selectPropNames((Object) null, false, null));
        }

        @Test
        void testGetSelectPropNames_NoExclusionReturnsStableInstance() {
            // The no-exclusion path is memoized, so repeated calls return the same instance
            // (this identity is relied upon by the builders' == fast paths).
            ImmutableList<String> first = QueryUtil.selectPropNames(TestUser.class, false, null);
            ImmutableList<String> second = QueryUtil.selectPropNames(TestUser.class, false, null);
            assertSame(first, second);

            ImmutableList<String> withSub = QueryUtil.selectPropNames(TestUser.class, true, null);
            assertSame(withSub, QueryUtil.selectPropNames(TestUser.class, true, null));
        }

        @Test
        void testGetSelectPropNames_NullCheck() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.selectPropNames(null, false, Collections.emptySet());
            });
        }

        @Test
        void testGetSelectPropNames_ReturnsImmutableListBothPaths() {
            ImmutableList<String> noExcl = QueryUtil.selectPropNames(TestUser.class, false, null);
            assertThrows(UnsupportedOperationException.class, () -> noExcl.add("x"));

            ImmutableList<String> withExcl = QueryUtil.selectPropNames(TestUser.class, false, new HashSet<>(Arrays.asList("email")));
            assertThrows(UnsupportedOperationException.class, () -> withExcl.add("x"));
        }

        @Test
        void testGetSelectPropNames_WithExcluded() {
            Set<String> excluded = new HashSet<>();
            excluded.add("id");
            Collection<String> props = QueryUtil.selectPropNames(Account.class, false, excluded);
            assertNotNull(props);
        }

        @Test
        void testNestedPropertyExclusionsMatchCompletePathSegments() {
            final Class<?> entityClass = NestedBranch.class;
            final List<String> all = List.of("firstLeaf.value", "secondLeaf.value");

            assertEquals(all, QueryUtil.selectPropNames(entityClass, true, null));
            assertEquals(List.of("secondLeaf.value"), QueryUtil.selectPropNames(entityClass, true, Set.of("firstLeaf")));
            assertEquals(List.of("secondLeaf.value"), QueryUtil.selectPropNames(entityClass, true, Set.of("firstLeaf.value")));
            assertEquals(List.of(), QueryUtil.selectPropNames(entityClass, true, Set.of("firstLeaf", "secondLeaf")));
            assertEquals(all, QueryUtil.selectPropNames(entityClass, true, new HashSet<>(Arrays.asList(null, "", "first", "firstLeaf.", "firstLeaf.val"))));
        }

        @Test
        void testGetSelectPropNames_NoExclusionSharesOnlyIdenticalPropertySets() {
            final ImmutableList<String> names = QueryUtil.updatePropNames(ExclusionLeaf.class, null);
            assertEquals(List.of("firstName", "lastName"), names);
            assertSame(names, QueryUtil.insertPropNames(ExclusionLeaf.class, null));
            assertSame(names, QueryUtil.selectPropNames(ExclusionLeaf.class, false, null));
            assertSame(names, QueryUtil.selectPropNames(ExclusionLeaf.class, true, null));

            final ImmutableList<String> root = QueryUtil.selectPropNames(ExclusionRoot.class, false, null);
            final ImmutableList<String> expanded = QueryUtil.selectPropNames(ExclusionRoot.class, true, null);
            assertNotSame(root, expanded);
            assertFalse(root.contains("child.firstName"));
            assertTrue(expanded.contains("child.firstName"));
        }
    }

    @Nested
    class NestedExclusionLookup {
        @Test
        void testTransientOnlyBeanWithAWideExclusionSelectsNothing() {
            final Set<String> excluded = Set.of("a", "b", "c", "d", "e", "f", "g", "h", "i");
            assertTrue(QueryUtil.selectPropNames(TransientOnly.class, true, excluded).isEmpty());
        }

        @Test
        void testExclusionMissesReuseCachedNamesAndLaterMatchesStillFilter() {
            final Set<String> exclusions = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            exclusions.add("unrelated");
            final ImmutableList<String> all = QueryUtil.selectPropNames(ExclusionRoot.class, false, null);
            assertSame(all, QueryUtil.selectPropNames(ExclusionRoot.class, false, exclusions));
            assertSame(QueryUtil.selectPropNames(ExclusionRoot.class, true, null), QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions));
            assertSame(QueryUtil.insertPropNames(ExclusionRoot.class, null), QueryUtil.insertPropNames(ExclusionRoot.class, exclusions));
            assertSame(QueryUtil.insertPropNames(new ExclusionRoot(), null), QueryUtil.insertPropNames(new ExclusionRoot(), exclusions));
            assertSame(QueryUtil.updatePropNames(ExclusionRoot.class, null), QueryUtil.updatePropNames(ExclusionRoot.class, exclusions));

            exclusions.add("CHILDISH");
            assertEquals(List.of("visible"), QueryUtil.selectPropNames(ExclusionRoot.class, false, exclusions));
            assertEquals(List.of("visible", "child.firstName", "child.lastName"), QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions));
            assertEquals(List.of("visible"), QueryUtil.insertPropNames(ExclusionRoot.class, exclusions));
            assertEquals(List.of("visible"), QueryUtil.insertPropNames(new ExclusionRoot(), exclusions));
            assertEquals(List.of("visible"), QueryUtil.updatePropNames(ExclusionRoot.class, exclusions));
            assertEquals(List.of("visible", "childish"), all);
            exclusions.add("visible");
            assertSame(ImmutableList.empty(), QueryUtil.selectPropNames(ExclusionRoot.class, false, exclusions));
            exclusions.add("child");
            assertSame(ImmutableList.empty(), QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions));
        }

        @Test
        void testLargeExclusionsHonorSortedComparatorsAndMatchIdentitySetEntriesBySpelling() {
            final Set<String> insensitive = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            insensitive.addAll(exclusionMisses(32));
            insensitive.add("CHILD");
            assertEquals(List.of("visible", "childish"), QueryUtil.selectPropNames(ExclusionRoot.class, true, insensitive));

            final Set<String> identities = Collections.newSetFromMap(new IdentityHashMap<>());
            identities.addAll(exclusionMisses(32));
            identities.add(new String("child.firstName"));
            identities.add(new String("child.firstName"));
            identities.add(null);
            assertEquals(List.of("visible", "childish", "child.lastName"), QueryUtil.selectPropNames(ExclusionRoot.class, true, identities));

            insensitive.remove("CHILD");
            insensitive.add("child");
            assertEquals(List.of("visible", "childish"), QueryUtil.selectPropNames(ExclusionRoot.class, true, insensitive));
        }

        @Test
        void testLargeExclusionsPreservePathBoundariesNullsAndOrder() {
            final Set<String> exclusions = exclusionMisses(32);
            exclusions.addAll(Arrays.asList(null, "", "chil", "child.", "child.first", "childish."));
            final List<String> all = List.of("visible", "childish", "child.firstName", "child.lastName");

            assertEquals(all, QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions));
            exclusions.add("child.firstName");
            assertEquals(List.of("visible", "childish", "child.lastName"), QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions));
            exclusions.add("child");
            final ImmutableList<String> result = QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions);
            assertEquals(List.of("visible", "childish"), result);
            assertThrows(UnsupportedOperationException.class, () -> result.add("other"));
            assertSame(QueryUtil.selectPropNames(ExclusionRoot.class, true, null),
                    QueryUtil.selectPropNames(ExclusionRoot.class, true, Collections.emptySet()));
        }

        @Test
        void testLargeExclusionsVisitIrrelevantCallerEntriesOnlyLinearly() {
            final CountingExclusions exclusions = new CountingExclusions(exclusionMisses(64));
            assertEquals(List.of("visible", "childish", "child.firstName", "child.lastName"), QueryUtil.selectPropNames(ExclusionRoot.class, true, exclusions));
            assertTrue(exclusions.visits <= exclusions.size() * 2L, "Do not traverse the caller's whole set for every property");
        }

        @Test
        void testNestedPropExclusionsOfAnEmptySelectableSet() {
            final Set<String> excluded = Set.of("a", "b", "c", "d", "e", "f", "g", "h", "i");

            assertEquals(List.of(), QueryUtil.selectPropNames(NonColumnOnlyEntity.class, true, excluded));
        }

        @Test
        void testOnlyASortedSetItselfAppliesItsComparatorToNestedPaths() {
            for (final int misses : new int[] { 2, 32 }) {
                final Set<String> insensitive = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                insensitive.addAll(exclusionMisses(misses));
                insensitive.add("CHILD");
                assertEquals(List.of("visible", "childish"), QueryUtil.selectPropNames(ExclusionRoot.class, true, insensitive));
                assertEquals(List.of("visible", "childish", "child.firstName", "child.lastName"),
                        QueryUtil.selectPropNames(ExclusionRoot.class, true, ImmutableSet.wrap(insensitive)));
            }
        }

        @Test
        void testSmallExclusionsHonorSortedComparatorsAtEveryPathBoundary() {
            final Set<String> insensitive = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            insensitive.add("VISIBLE");
            assertEquals(List.of("childish"), QueryUtil.selectPropNames(ExclusionRoot.class, false, insensitive));
            assertEquals(List.of("childish", "child.firstName", "child.lastName"), QueryUtil.selectPropNames(ExclusionRoot.class, true, insensitive));
            insensitive.add("CHILD.FIRSTNAME");
            assertEquals(List.of("childish", "child.lastName"), QueryUtil.selectPropNames(new ExclusionRoot(), true, insensitive));
            insensitive.add("CHILD");
            assertEquals(List.of("childish"), QueryUtil.selectPropNames(ExclusionRoot.class, true, insensitive));
            assertEquals(List.of("visible", "childish", "child.firstName", "child.lastName"),
                    QueryUtil.selectPropNames(ExclusionRoot.class, true, Set.of("CHILD")));
            assertEquals(List.of("visible", "childish"), QueryUtil.selectPropNames(ExclusionRoot.class, true, Set.of("child")));
            assertEquals(List.of("childish"), QueryUtil.selectPropNames(ExclusionRoot.class, true, Set.of("child", "visible", "other")));
            assertEquals(List.of("visible", "childish", "child.firstName", "child.lastName"),
                    QueryUtil.selectPropNames(ExclusionRoot.class, true, Collections.singleton(null)));
        }
    }

    @Nested
    class UpdateProperties {
        @Test
        void testGetUpdatePropNames() {
            Collection<String> props = QueryUtil.updatePropNames(Account.class, Collections.emptySet());
            assertNotNull(props);
        }

        @Test
        void testGetUpdatePropNames_EmptyExcluded() {
            Collection<String> props = QueryUtil.updatePropNames(Account.class, new HashSet<>());
            assertNotNull(props);
        }

        @Test
        void testGetUpdatePropNames_InstanceOverloadDelegatesToClass() {
            TestUser user = new TestUser();
            ImmutableList<String> viaInstance = QueryUtil.updatePropNames(user, null);
            ImmutableList<String> viaClass = QueryUtil.updatePropNames(TestUser.class, null);
            assertEquals(viaClass, viaInstance);
            assertTrue(viaInstance.contains("name"));
            assertFalse(viaInstance.contains("email"));
        }

        @Test
        void testGetUpdatePropNames_InstanceOverloadNullCheck() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.updatePropNames((Object) null, null));
        }

        @Test
        void testGetUpdatePropNames_NullCheck() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.updatePropNames(null, Collections.emptySet());
            });
        }

        @Test
        void testGetUpdatePropNames_ReturnsImmutableListBothPaths() {
            ImmutableList<String> noExcl = QueryUtil.updatePropNames(TestUser.class, null);
            assertThrows(UnsupportedOperationException.class, () -> noExcl.add("x"));

            ImmutableList<String> withExcl = QueryUtil.updatePropNames(TestUser.class, new HashSet<>(Arrays.asList("email")));
            assertThrows(UnsupportedOperationException.class, () -> withExcl.add("x"));
        }

        @Test
        void testGetUpdatePropNames_WithExcluded() {
            Set<String> excluded = new HashSet<>();
            excluded.add("createdTime");
            Collection<String> props = QueryUtil.updatePropNames(Account.class, excluded);
            assertNotNull(props);
        }
    }

    @Nested
    class IdProperties {
        @Test
        void testGetIdFieldNames() {
            List<String> ids = QueryUtil.idPropNames(Account.class);
            assertNotNull(ids);
        }

        @Test
        void testGetIdFieldNames_NullCheck() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.idPropNames(null);
            });
        }
    }

    @Nested
    class ColumnEligibility {
        @Test
        void testPropertyToColumnMap_AllNonColumnProperties() {
            ImmutableMap<String, String> result = QueryUtil.propToColumnNameMap(QueryUtilTest.NonColumnOnlyEntity.class, NamingPolicy.SNAKE_CASE);

            assertTrue(result.isEmpty());
        }

        @Test
        void testIncludedSubEntityPropertiesExcludeNonColumns() {
            ImmutableList<String> names = QueryUtil.selectPropNames(ParentWithFilteredChild.class, true, null);

            assertTrue(names.contains("child.visible"), names.toString());
            assertFalse(names.contains("child.hiddenByAnnotation"), names.toString());
            assertFalse(names.contains("child.hiddenByTable"), names.toString());
        }

        @Test
        void testIsNonColumn() {
            Set<String> columnFields = new HashSet<>();
            columnFields.add("id");
            columnFields.add("firstName");

            Set<String> nonColumnFields = new HashSet<>();
            nonColumnFields.add("tempField");

            BeanInfo beanInfo = ParserUtil.getBeanInfo(Account.class);
            PropInfo propInfo = beanInfo.getPropInfo("id");

            assertFalse(QueryUtil.isNonColumn(columnFields, nonColumnFields, propInfo));
        }

        @Test
        void testIsNonColumn_EmptySets() {
            Set<String> columnFields = new HashSet<>();
            Set<String> nonColumnFields = new HashSet<>();

            BeanInfo beanInfo = ParserUtil.getBeanInfo(Account.class);
            PropInfo propInfo = beanInfo.getPropInfo("id");

            boolean result = QueryUtil.isNonColumn(columnFields, nonColumnFields, propInfo);
            assertFalse(result);
        }

        @Test
        void testIsNonColumn_NonColumnField() {
            Set<String> columnFields = new HashSet<>();
            columnFields.add("id");

            Set<String> nonColumnFields = new HashSet<>();
            nonColumnFields.add("tempField");

            BeanInfo beanInfo = ParserUtil.getBeanInfo(Account.class);
            PropInfo tempProp = beanInfo.getPropInfo("tempField");

            if (tempProp != null) {
                assertTrue(QueryUtil.isNonColumn(columnFields, nonColumnFields, tempProp));
            }
        }

        @Test
        void testIsNonColumn_NullPropInfoThrowsIllegalArgument() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.isNonColumn(Collections.emptySet(), Collections.emptySet(), null));
        }
    }

    @Nested
    class Placeholders {
        @Test
        void testPlaceholdersChunkBoundary2000And2001() {
            final String p2000 = QueryUtil.placeholders(2000);
            assertEquals(3 * 2000 - 2, p2000.length());
            assertEquals(Strings.repeat("?", 2000, ", "), p2000);

            final String p2001 = QueryUtil.placeholders(2001);
            assertEquals(3 * 2001 - 2, p2001.length());
            assertEquals(Strings.repeat("?", 2001, ", "), p2001);
        }

        @Test
        void testPlaceholdersComposeInsertValues() {
            String placeholders = QueryUtil.placeholders(3);
            assertEquals("?, ?, ?", placeholders);
            assertEquals("INSERT INTO users (name, email, age) VALUES (?, ?, ?)", "INSERT INTO users (name, email, age) VALUES (" + placeholders + ")");
        }

        @ParameterizedTest(name = "negative placeholder count: {0}")
        @ValueSource(ints = { -1, Integer.MIN_VALUE })
        void testPlaceholdersRejectNegativeCounts(int count) {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.placeholders(count));
        }

        @ParameterizedTest(name = "{0} placeholders preserve count and separators")
        @MethodSource("placeholderCounts")
        void testPlaceholdersRenderExactCountAndSeparators(int count) {
            String expected = String.join(", ", Collections.nCopies(count, "?"));
            assertEquals(expected, QueryUtil.placeholders(count));
            assertEquals(expected, QueryUtil.placeholders(count), "repeated lookup");
        }

        @Test
        void testPlaceholdersSeparateOnlySuccessiveMarkers() {
            // placeholders(int) produces exact comma-separated question marks.
            assertEquals("?", QueryUtil.placeholders(1));
            assertEquals("?, ?, ?", QueryUtil.placeholders(3));
        }

        @Test
        void testAppendBindingsPreservesOrderAndNullsWithoutCopyingASingletonArray() {
            final List<Object> single = new ArrayList<>() {
                @Override
                public Object[] toArray() {
                    throw new AssertionError("A single binding can be appended directly");
                }
            };
            single.add("first");
            final List<Object> target = new ArrayList<>();
            final List<Object> expected = new ArrayList<>(Arrays.asList("first", null, "a", "b"));
            QueryUtil.appendBindings(target, List.of());
            QueryUtil.appendBindings(target, single);
            QueryUtil.appendBindings(target, Arrays.asList(null, "a", "b"));
            final List<Object> bindings = new ArrayList<>();
            for (int i = 0; i < 2_048; i++) {
                final Object value = i % 7 == 0 ? null : Integer.valueOf(i);
                bindings.add(value);
                expected.add(value);
            }
            QueryUtil.appendBindings(target, bindings);
            bindings.clear();
            assertEquals(expected, target);
        }

        @Test
        void testPlaceholdersRejectLengthsThatCannotFitAString() {
            // Exercise the last admissible length arithmetically, without allocating a multi-GB buffer.
            assertEquals(Integer.MAX_VALUE - 8, QueryUtil.checkPlaceholderLength(715_827_880, 1));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkPlaceholderLength(715_827_880, 2));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkPlaceholderLength(715_827_883, 0));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.placeholders(Integer.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.placeholders(715_827_884));
        }

        private static IntStream placeholderCounts() {
            return IntStream.concat(IntStream.rangeClosed(0, 31), IntStream.of(50, 99, 100, 101, 199, 200, 201, 299, 300, 301, 499, 500, 501, 999, 1000, 1001));
        }
    }

    @Nested
    class BindingCapacity {
        @Test
        void testAppendBindingsValidatesBothArgumentsAndRetainsNulls() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendBindings(null, List.of()));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendBindings(null, List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendBindings(new ArrayList<>(), null));
            final List<Object> target = new ArrayList<>();
            QueryUtil.appendBindings(target, Arrays.asList(1, null));
            assertEquals(Arrays.asList(1, null), target);
        }

        @Test
        void testParameterCapacityRejectsNullAndIgnoresExcessiveHints() {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.ensureParameterCapacity(null, 1));
            final ArrayList<Object> params = new ArrayList<>();
            params.add("x");
            assertDoesNotThrow(() -> QueryUtil.ensureParameterCapacity(params, -1));
            assertDoesNotThrow(() -> QueryUtil.ensureParameterCapacity(params, Integer.MAX_VALUE));
            assertDoesNotThrow(() -> QueryUtil.ensureParameterCapacity(params, 0));
            assertDoesNotThrow(() -> QueryUtil.ensureParameterCapacity(params, 16));
            assertDoesNotThrow(() -> QueryUtil.ensureParameterCapacity(new LinkedList<>(), 16));

            final LinkedList<Object> linked = new LinkedList<>();
            QueryUtil.appendBindings(linked, Set.of("only"));
            assertEquals(List.of("only"), linked);
            QueryUtil.appendBindings(linked, List.of("a", "b"));
            assertEquals(List.of("only", "a", "b"), linked);
            QueryUtil.appendBindings(linked, linked);
            assertEquals(List.of("only", "a", "b", "only", "a", "b"), linked);
        }
    }

    @Nested
    class IdentifierConversion {
        @Test
        void testChangedSegmentsPreserveEveryUnchangedSourceSpan() {
            assertEquals("\"fixed\".first_name.[Last].second_name",
                    QueryUtil.convertIdentifier("\"fixed\".firstName.[Last].secondName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name.\"fixed\".second_name.[last]",
                    QueryUtil.convertIdentifier("firstName.\"fixed\".secondName.[last]", NamingPolicy.SNAKE_CASE));
            assertEquals("..first_name.\"a.b\".last_name..", QueryUtil.convertIdentifier("..FirstName.\"a.b\".LastName..", NamingPolicy.SNAKE_CASE));
            assertEquals("U&\"caf.00e9\" UESCAPE '.'.first_name", QueryUtil.convertIdentifier("U&\"caf.00e9\" UESCAPE '.'.firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name.\"unterminated.LastName", QueryUtil.convertIdentifier("firstName.\"unterminated.LastName", NamingPolicy.SNAKE_CASE));
            assertEquals("__first_name_.\"Exact\"", QueryUtil.convertIdentifier("__FirstName_.\"Exact\"", NamingPolicy.SNAKE_CASE));

            for (final NamingPolicy policy : NamingPolicy.values()) {
                assertEquals(policy.convert("firstName") + ".\"Exact.Name\"." + policy.convert("lastName"),
                        QueryUtil.convertIdentifier("firstName.\"Exact.Name\".lastName", policy), policy.name());
            }
        }

        @Test
        void testConvertIdentifier_qualifiedPascalCaseSegment_noSpuriousUnderscore() {
            // Each dot-separated segment is converted on its own: the qualifier must not act as a word
            // boundary of the next segment (converting the whole name turned "acc.Id" into "acc._id").
            assertEquals("acc.id", QueryUtil.convertIdentifier("acc.Id", NamingPolicy.SNAKE_CASE));
            assertEquals("o.account_id", QueryUtil.convertIdentifier("o.AccountId", NamingPolicy.SNAKE_CASE));
            assertEquals("T.FIRST_NAME", QueryUtil.convertIdentifier("T.FirstName", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("acc.firstName", QueryUtil.convertIdentifier("acc.first_name", NamingPolicy.CAMEL_CASE));

            // per-segment underscore-run preservation and empty segments are unchanged
            assertEquals("t.__v", QueryUtil.convertIdentifier("t.__v", NamingPolicy.SNAKE_CASE));
            assertEquals("a..b", QueryUtil.convertIdentifier("a..b", NamingPolicy.SNAKE_CASE));

            // the condition rendering path agrees with the builder, which strips its alias before converting
            assertEquals("acc.id = 1", Filters.eq("acc.Id", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertTrue(PSC.select("*").from("account acc").where(Filters.eq("acc.Id", 1)).build().query().endsWith("acc.id = ?"));
        }

        @Test
        void testConvertIdentifierPreservesLeadingAndTrailingUnderscoreRuns() {
            // NamingPolicy.convert alone drops leading/trailing '_' runs; convertIdentifier must keep them
            // and convert only the part in between (shared by SqlExpression.toSql and the builders).
            assertEquals("first_name", QueryUtil.convertIdentifier("firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("_first_name", QueryUtil.convertIdentifier("_firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name_", QueryUtil.convertIdentifier("firstName_", NamingPolicy.SNAKE_CASE));
            assertEquals("__first_name__", QueryUtil.convertIdentifier("__firstName__", NamingPolicy.SNAKE_CASE));
            assertEquals("_FIRST_NAME", QueryUtil.convertIdentifier("_firstName", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("_firstName", QueryUtil.convertIdentifier("_first_name", NamingPolicy.CAMEL_CASE));
            assertEquals("__x", QueryUtil.convertIdentifier("__x", NamingPolicy.SNAKE_CASE));
            assertEquals("__X", QueryUtil.convertIdentifier("__x", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("_1", QueryUtil.convertIdentifier("_1", NamingPolicy.SNAKE_CASE));
            assertEquals("_1", QueryUtil.convertIdentifier("_1", NamingPolicy.SCREAMING_SNAKE_CASE));

            // all-underscore identifiers are returned as-is
            assertEquals("_", QueryUtil.convertIdentifier("_", NamingPolicy.SNAKE_CASE));
            assertEquals("___", QueryUtil.convertIdentifier("___", NamingPolicy.SCREAMING_SNAKE_CASE));

            // NO_CHANGE / null policy, null / empty identifier: returned as-is
            assertEquals("_firstName_", QueryUtil.convertIdentifier("_firstName_", NamingPolicy.NO_CHANGE));
            assertEquals("_firstName_", QueryUtil.convertIdentifier("_firstName_", null));
            assertEquals("", QueryUtil.convertIdentifier("", NamingPolicy.SNAKE_CASE));
            assertEquals(null, QueryUtil.convertIdentifier(null, NamingPolicy.SNAKE_CASE));

            // the condition rendering path goes through the same helper (builder-path parity is pinned in AbstractQueryBuilderTest)
            assertEquals("_first_name = other_value", Filters.expr("_firstName = otherValue").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testConvertIdentifierPreservesQuotedSegments() {
            assertEquals("t.\"First.Name\"", QueryUtil.convertIdentifier("t.\"First.Name\"", NamingPolicy.SNAKE_CASE));
            assertEquals("\"firstName\"", QueryUtil.convertIdentifier("\"firstName\"", NamingPolicy.SNAKE_CASE));
            assertEquals("[firstName]", QueryUtil.convertIdentifier("[firstName]", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("my_table.`firstName`", QueryUtil.convertIdentifier("myTable.`firstName`", NamingPolicy.SNAKE_CASE));
            assertEquals("\"My.Schema\".first_name", QueryUtil.convertIdentifier("\"My.Schema\".firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("U&\"aB\".first_name", QueryUtil.convertIdentifier("U&\"aB\".firstName", NamingPolicy.SNAKE_CASE));
            // unquoted behavior unchanged
            assertEquals("acc.id", QueryUtil.convertIdentifier("acc.Id", NamingPolicy.SNAKE_CASE));
            assertEquals("t.__v", QueryUtil.convertIdentifier("t.__v", NamingPolicy.SNAKE_CASE));
            assertEquals("user_ids[1]", QueryUtil.convertIdentifier("userIds[1]", NamingPolicy.SNAKE_CASE));
            // condition and builder paths now agree
            assertEquals("t.\"First.Name\" = 1", Filters.eq("t.\"First.Name\"", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("\"firstName\" = 1", Filters.eq("\"firstName\"", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT a FROM t WHERE t.\"First.Name\" = ?", PSC.select("a").from("t").where(Filters.eq("t.\"First.Name\"", 1)).build().query());
        }

        @Test
        void testConvertIdentifierPreservesUnderscoreRunsPerQualifiedSegment() {
            // leading/trailing '_' runs are preserved for EVERY dot-separated segment, not just the whole string
            assertEquals("t.__v", QueryUtil.convertIdentifier("t.__v", NamingPolicy.SNAKE_CASE));
            assertEquals("T.__V", QueryUtil.convertIdentifier("t.__v", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("t.__v", QueryUtil.convertIdentifier("t.__v", NamingPolicy.CAMEL_CASE));
            assertEquals("t.__v", QueryUtil.convertIdentifier("t.__v", NamingPolicy.KEBAB_CASE));
            assertEquals("acc._id", QueryUtil.convertIdentifier("acc._id", NamingPolicy.SNAKE_CASE));
            assertEquals("ACC._ID", QueryUtil.convertIdentifier("acc._id", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("a._b_.c_", QueryUtil.convertIdentifier("a._b_.c_", NamingPolicy.SNAKE_CASE));
            assertEquals("A._B_.C_", QueryUtil.convertIdentifier("a._b_.c_", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("_t._id_", QueryUtil.convertIdentifier("_t._id_", NamingPolicy.SNAKE_CASE));
            assertEquals("t.first_name_", QueryUtil.convertIdentifier("t.firstName_", NamingPolicy.SNAKE_CASE));
            assertEquals("acc._first_name", QueryUtil.convertIdentifier("acc._firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("acc._firstName", QueryUtil.convertIdentifier("acc._first_name", NamingPolicy.CAMEL_CASE));

            // all-underscore segments and identifiers are kept as-is
            assertEquals("t.__", QueryUtil.convertIdentifier("t.__", NamingPolicy.SNAKE_CASE));
            assertEquals("_._", QueryUtil.convertIdentifier("_._", NamingPolicy.SCREAMING_SNAKE_CASE));

            // segments WITHOUT edge runs are converted one segment at a time: the qualifier is not part of the
            // column's word structure (converting "t.firstName" as one name gave "T.firstName" under UPPER_CAMEL_CASE)
            assertEquals("t.first_name", QueryUtil.convertIdentifier("t.firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("T.FirstName", QueryUtil.convertIdentifier("t.firstName", NamingPolicy.UPPER_CAMEL_CASE));

            // internal runs are NOT preserved: they follow the naming policy (8.0.0 collapses a__b -> a_b)
            assertEquals(NamingPolicy.SNAKE_CASE.convert("a__b"), QueryUtil.convertIdentifier("a__b", NamingPolicy.SNAKE_CASE));
            assertEquals(NamingPolicy.CAMEL_CASE.convert("a__b"), QueryUtil.convertIdentifier("a__b", NamingPolicy.CAMEL_CASE));

            // the SqlExpression path renders qualified names through the same helper
            assertEquals("t.__v = acc._id", Filters.expr("t.__v = acc._id").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testConvertIdentifierQualifiedIdentityAndConversionBoundaries() {
            // Qualified ASCII names need no temporary segments when snake-case conversion is an identity.
            for (final String name : new String[] { "u.id", "u.first_name", "u._first_name_", "_u.a_b_", "schema.table.name", "a..b", ".id.", "." }) {
                assertSame(name, QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE));
            }
            // The identity path must not bypass per-segment conversion or edge-underscore preservation.
            assertEquals("acc.id", QueryUtil.convertIdentifier("acc.Id", NamingPolicy.SNAKE_CASE));
            assertEquals("u.first_name", QueryUtil.convertIdentifier("u.firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("u.first_name", QueryUtil.convertIdentifier("u.first__name", NamingPolicy.SNAKE_CASE));
            assertEquals("u._first_name_", QueryUtil.convertIdentifier("u._firstName_", NamingPolicy.SNAKE_CASE));
            assertEquals("u.a_b", QueryUtil.convertIdentifier("u.a__b", NamingPolicy.SNAKE_CASE));
            assertEquals("u.名称", QueryUtil.convertIdentifier("u.名称", NamingPolicy.SNAKE_CASE));
            assertEquals("U.ID", QueryUtil.convertIdentifier("u.id", NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("u.firstName", QueryUtil.convertIdentifier("u.first_name", NamingPolicy.CAMEL_CASE));
        }

        @Test
        void testUnchangedQuotedNamesReuseTheirOriginalStrings() {
            for (final String text : List.of("\"Exact.Name\"", "`back``tick`", "[a]]b]", "U&\"name\" UESCAPE '!'", "\"first\"..[last]", "\"unterminated",
                    "U&\"name\" UESCAPE E'!!'", "\"fixed\".".repeat(128) + "[last]")) {
                final String source = new String(text);
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertSame(source, QueryUtil.convertIdentifier(source, policy), policy + ": " + text);
                }
            }

            final String mixed = new String("p.\"final.name\"");
            assertSame(mixed, QueryUtil.convertIdentifier(mixed, NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testConvertPropNameKeepsDollarQuotedAndHexadecimalLiteralsIntact() {
            for (final String value : List.of("$$HelloWorld$$", "$tag$Hello.World$tag$", "0xDeadBeef", "0XFE12")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(value, QueryUtil.convertPropName(value, policy), value);
                    assertEquals(value + " = 1", Filters.eq(value, 1).toSql(policy), value);
                }
                final var query = PSC.select("*").from("t").where(Filters.eq(value, 1)).build();
                assertEquals("SELECT * FROM t WHERE " + value + " = ?", query.query());
                assertEquals(List.of(1), query.parameters());
            }
            // The condition guard still terminates a possible hash comment on servers without dollar quotes.
            assertEquals("$Tag$#FieldName$Tag$\n = 1", Filters.eq("$Tag$#FieldName$Tag$", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("abc$my_var$", QueryUtil.convertPropName("abc$myVar$", NamingPolicy.SNAKE_CASE));
            assertEquals("0x_account_name", QueryUtil.convertPropName("0xAccountName", NamingPolicy.SNAKE_CASE));
            assertEquals("0total_price", QueryUtil.convertPropName("0totalPrice", NamingPolicy.SNAKE_CASE));
            assertEquals("0", QueryUtil.convertPropName("0", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testConvertPropNameKeepsHashesInsideDialectLiterals() {
            for (final String literal : List.of("$$#FieldName$$", "$tag$# FieldName$tag$", "E'\\'#FieldName'", "q'[it's #FieldName]'", "'it\\'s #FieldName'")) {
                final String expression = "COALESCE(firstName, " + literal + ")";
                assertEquals("COALESCE(first_name, " + literal + ")", QueryUtil.convertPropName(expression, NamingPolicy.SNAKE_CASE), literal);
            }
        }

        // identifier-shaped names keep exactly the convertIdentifier rendering; the token loop would drop "#temp..." as a
        // hash comment and would treat quoted segments and qualifiers differently.
        @Test
        void testConvertPropNameKeepsIdentifierConversion() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;

            assertEquals("first_name", QueryUtil.convertPropName("firstName", snake));
            assertEquals("#temp.first_name", QueryUtil.convertPropName("#temp.firstName", snake));
            assertEquals("##tmp_table.x", QueryUtil.convertPropName("##tmpTable.x", snake));
            assertEquals("t.\"First Name\"", QueryUtil.convertPropName("t.\"First Name\"", snake));
            assertEquals("t.[a b].c_d", QueryUtil.convertPropName("t.[a b].cD", snake));
            assertEquals("`aB`", QueryUtil.convertPropName("`aB`", snake));
            assertEquals("U&\"a b\" UESCAPE '!'", QueryUtil.convertPropName("U&\"a b\" UESCAPE '!'", snake));
            assertEquals("first_name.\"unterminated.LastName", QueryUtil.convertPropName("firstName.\"unterminated.LastName", snake));

            // "@var", "$x" and keywords such as "TRUE" are kept verbatim instead, as the builders keep them
            // (see testConvertPropNameKeepsVariablesMarkersAndKeywordsLikeBuilders).
            for (final String name : List.of("firstName", "_firstName", "t.__v", "acc.Id", "myAcc.Id", "#temp.firstName", "a$X", "t.\"X\".y", "\"Exact.Name\"",
                    "[a]]b]", "a..b", ".a", "a.", "trueValue", String.valueOf((char) 0x540D) + (char) 0x524D + ".firstName")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(QueryUtil.convertIdentifier(name, policy), QueryUtil.convertPropName(name, policy), policy + ": " + name);
                }
            }

            // The dialect is unknown, so a '#' and the text after it are kept; the identifiers around it are converted one by one.
            assertEquals("COUNT(#t.first_name)", QueryUtil.convertPropName("COUNT(#t.firstName)", snake));
            assertEquals("#t.a_b + 1", QueryUtil.convertPropName("#t.aB + 1", snake));
            assertEquals("x = #temp.first_name", QueryUtil.convertPropName("x = #temp.firstName", snake));
            assertEquals("first_name # note", QueryUtil.convertPropName("firstName # note", snake));
            assertEquals("first_name + $$Text$$", QueryUtil.convertPropName("firstName --compact#note\n + $$Text$$", snake));

            assertEquals("my_data #> '{a}'", QueryUtil.convertPropName("myData #> '{a}'", snake));
            assertEquals("my_data #- '{a}'", QueryUtil.convertPropName("myData #- '{a}'", snake));
            assertEquals("a_b + #{cD}", QueryUtil.convertPropName("aB + #{cD}", snake));
            assertEquals("COALESCE(nick_name, '#N/A')", QueryUtil.convertPropName("COALESCE(nickName, '#N/A')", snake));

            assertNull(QueryUtil.convertPropName(null, snake));
            assertEquals("", QueryUtil.convertPropName("", snake));
            assertEquals("COUNT(DISTINCT userId)", QueryUtil.convertPropName("COUNT(DISTINCT userId)", NamingPolicy.NO_CHANGE));
            assertEquals("COUNT(DISTINCT userId)", QueryUtil.convertPropName("COUNT(DISTINCT userId)", null));
        }

        // V3-2: only a '#' that starts a temporary-table name kept convertIdentifier; any other '#' the tokenizer reads as a
        // comment truncated the name ("COUNT(user#id)" -> "COUNT(user", unbalanced; "flags # 1" -> "flags", where '#' is
        // PostgreSQL's XOR). Such a name is still an expression: converting it as one identifier rendered "flags_#_1".
        @Test
        void testConvertPropNameKeepsTextAfterACommentLikeHash() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;

            assertEquals("COUNT(user#id)", QueryUtil.convertPropName("COUNT(user#id)", snake));
            assertEquals("a#b + c", QueryUtil.convertPropName("a#b + c", snake));
            assertEquals("flag_bits # 1", QueryUtil.convertPropName("flagBits # 1", snake));
            assertEquals("sum(a_b) # x", QueryUtil.convertPropName("sum(aB) # x", snake));
            assertEquals("x + y_z", QueryUtil.convertPropName("x /* # */ + yZ", snake));

            assertEquals("COUNT(user#id)\n > 5", Filters.gt("COUNT(user#id)", 5).toSql(snake));
            assertEquals("flag_bits # 1\n > 5", Filters.gt("flagBits # 1", 5).toSql(snake));

            // A '#' the tokenizer keeps still renders through the token loop.
            assertEquals("COALESCE(nick_name, '#N/A') > 5", Filters.gt("COALESCE(nickName, '#N/A')", 5).toSql(snake));
        }

        // a condition's property name may be an expression; converting it as one identifier rewrote its operators,
        // literals and whitespace ("COUNT(DISTINCT userId)" became "count(distinct_user_id)"). convertPropName renders such a
        // name like SqlExpression.toSql does, and keeps convertIdentifier for identifier-shaped names.
        @Test
        void testConvertPropNameRendersExpressionsLikeSqlExpression() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;

            assertEquals("COUNT(DISTINCT user_id)", QueryUtil.convertPropName("COUNT(DISTINCT userId)", snake));
            assertEquals("SUM(unit_price * qty)", QueryUtil.convertPropName("SUM(unitPrice * qty)", snake));
            assertEquals("COALESCE(nick_name, 'N/A')", QueryUtil.convertPropName("COALESCE(nickName, 'N/A')", snake));
            assertEquals("my_json->>'aB'", QueryUtil.convertPropName("myJson->>'aB'", snake));
            assertEquals("price-tax", QueryUtil.convertPropName("price-tax", snake));
            assertEquals("first_name", QueryUtil.convertPropName("firstName -- note", snake));

            for (final String expr : List.of("COUNT(DISTINCT userId)", "SUM(unitPrice * qty)", "COALESCE(nickName, 'N/A')", "myJson->>'aB'", "a b",
                    "scores[idx + 1]", "CAST(unitPrice AS numeric(10, 2))")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    final String expected = policy == NamingPolicy.NO_CHANGE ? expr : SqlExpression.of(expr).toSql(policy);
                    assertEquals(expected, QueryUtil.convertPropName(expr, policy), policy + ": " + expr);
                }
            }
        }

        @Test
        void testConvertPropNameAppliesNamingPolicyWithinHashTableUnions() {
            final String sql = "(SELECT userAlias.firstName FROM #people userAlias UNION SELECT userAlias.lastName FROM #archive userAlias)";
            assertEquals("(SELECT user_alias.first_name FROM #people user_alias UNION SELECT user_alias.last_name FROM #archive user_alias)",
                    QueryUtil.convertPropName(sql, NamingPolicy.SNAKE_CASE));
            final String caseVariants = "(SELECT uD.firstName FROM #people uD UNION SELECT UD.lastName FROM #archive UD)";
            assertEquals("(SELECT u_d.first_name FROM #people u_d UNION SELECT ud.last_name FROM #archive ud)",
                    QueryUtil.convertPropName(caseVariants, NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testQualifiedNamesWithDigitsAndUnchangedSegments() {
            final String unchanged = "db01.schema2._table_3_.column_4";
            assertEquals(unchanged, QueryUtil.convertIdentifier(unchanged, NamingPolicy.SNAKE_CASE));
            assertEquals("db01.schema2.user_id.other_column", QueryUtil.convertIdentifier("db01.schema2.userId.other__column", NamingPolicy.SNAKE_CASE));
            assertEquals("db01.\"A.2\".first_name._code_3", QueryUtil.convertIdentifier("db01.\"A.2\".firstName._code_3", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testSnakeCaseColumnsMatchTheNamingPolicyAtWordBoundaries() {
            for (final String name : List.of("firstName", "line2Total", "firstName2", "userNameValue", "user_id", "aBcDef", "userID", "URLValue", "a_Bc",
                    "code1aName", "a__b", "lastX", "aB2c", "a2bc", "schémaNum")) {
                final String converted = NamingPolicy.SNAKE_CASE.convert(name);
                assertEquals(converted, QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE), name);
                assertEquals("schema2." + converted, QueryUtil.convertIdentifier("schema2." + name, NamingPolicy.SNAKE_CASE), name);
                final StringBuilder sql = new StringBuilder("SELECT ");
                QueryUtil.appendSnakeCaseColumn(sql, name);
                assertEquals("SELECT " + converted, sql.toString(), name);
            }
        }

        @Test
        void testRadixSeparatorsAfterPrefixesArePreserved() {
            for (final String literal : List.of("0o_1_755", "0O_7", "0x_1", "0X_FFFF_FFFF", "0b_1_0", "0B_1010")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(literal, QueryUtil.convertPropName(literal, policy), policy + " " + literal);
                    assertEquals(literal + " = 1", Filters.eq(literal, 1).toSql(policy));
                }
            }
            for (final String column : List.of("0b_", "0x__a", "0o_8", "0b_2", "0x_DE_", "0x_1AccountName")) {
                assertEquals(QueryUtil.convertIdentifier(column, NamingPolicy.KEBAB_CASE), QueryUtil.convertPropName(column, NamingPolicy.KEBAB_CASE));
            }
        }

        @Test
        void testStandaloneNumericLiteralsKeepTheirSpellingAcrossNamingPolicies() {
            for (final String literal : List.of("0b101", "0B101", "0o17", "0O17", "0xDEad", "0XfF", "1.23E4", "5e9", ".7E2", "0xDE_AD", "0b11_00", "0o7_7",
                    "1_000", "1_234.5e6", "1.2_3E1_0", "1.", "1_000.", "1.2e+3", "1.2e-3", "1_2.3_4e+5_6")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(literal, QueryUtil.convertPropName(literal, policy), policy + " " + literal);
                    assertEquals(literal + " = 1", Filters.eq(literal, 1).toSql(policy), policy + " " + literal);
                }
                assertEquals(literal + " = ?", Dsl.PAC.renderCondition(Filters.eq(literal, 1)).build().query());
            }
            for (final String column : List.of("0b101Flag", "0o87Code", "0xAccountName", "1E3Price", "0xA__B", "0o7_8Code", "1_E2", "12_Year", "0x", "0b", "0o",
                    "0x1_", "0b1_", "._1", "1._2", "1_.2")) {
                assertEquals(QueryUtil.convertIdentifier(column, NamingPolicy.SNAKE_CASE), QueryUtil.convertPropName(column, NamingPolicy.SNAKE_CASE), column);
            }
        }

        @Test
        void testConvertPropNameEdgeCasesForTempPrefixLiteralsAndUnicodeSpaces() {
            assertEquals("##@tmp_table.first_name", QueryUtil.convertPropName("##@tmpTable.firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("##@a + first_name", QueryUtil.convertPropName("##@a + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name # true + CURRENT_USER", QueryUtil.convertPropName("firstName # true + CURRENT_USER", NamingPolicy.SNAKE_CASE));
            assertEquals(".", QueryUtil.convertPropName(".", NamingPolicy.SNAKE_CASE));
            assertEquals(".a_b", QueryUtil.convertPropName(".aB", NamingPolicy.SNAKE_CASE));
            assertEquals("\"t\" .a_b", QueryUtil.convertPropName("\"t\" .aB", NamingPolicy.SNAKE_CASE));
            assertEquals(QueryUtil.convertIdentifier("0x\u0661Name", NamingPolicy.SNAKE_CASE),
                    QueryUtil.convertPropName("0x\u0661Name", NamingPolicy.SNAKE_CASE));
            assertEquals("1_", QueryUtil.convertPropName("1_", NamingPolicy.SNAKE_CASE));
            assertEquals("u&\"a\" uescape '+' + first_name", QueryUtil.convertPropName("u&\"a\" uescape '+' + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name + last_name", QueryUtil.convertPropName("firstName\u00A0+\u00A0lastName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name + last_name", QueryUtil.convertPropName("firstName\u3000+\u3000lastName", NamingPolicy.SNAKE_CASE));
            assertEquals(NamingPolicy.SNAKE_CASE.convert("aB\u00E9"), QueryUtil.convertIdentifier("aB\u00E9", NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class RawExpressionRendering {
        @Test
        void testCastTrailingSpaceReadsTheEmptyFollowingToken() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final String expr = "id::text ";
            final StringBuilder rendered = new StringBuilder();
            final int verbatimFrom = QueryUtil.appendRawExpression(rendered, expr, tokenizer.tokenize(expr), tokenizer, false, word -> word, word -> word);

            assertEquals(-1, verbatimFrom);
            assertEquals("id::text ", rendered.toString());
        }

        @Test
        void testUnclosedGluedMyBatisMarkerIsCopiedAsWritten() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final String expr = "col#{unclosed";
            final StringBuilder rendered = new StringBuilder();
            QueryUtil.appendRawExpression(rendered, expr, tokenizer.tokenize(expr), tokenizer, false, String::toUpperCase, String::toUpperCase);
            assertEquals("COL#{unclosed", rendered.toString());
        }

        // A clean marker body is never converted by the naming policy: MyBatis would reject jdbc_type_name as an unknown attribute.
        @Test
        void testRawExpressionKeepsMyBatisMarkerAttributesVerbatim() {
            for (final String expr : new String[] { "firstName = #{firstName, jdbcTypeName=FooBar}", "firstName = #{map['lastName'], jdbcType=VARCHAR}",
                    "firstName = #{b, typeHandler=com.x.Outer$InnerName, javaType=String}", "firstName = #{list[0].lastName}" }) {
                final String marker = expr.substring(expr.indexOf("#{"));
                assertEquals("first_name = " + marker, Filters.expr(expr).toSql(NamingPolicy.SNAKE_CASE), expr);
                assertEquals("SELECT a FROM t WHERE first_name = " + marker, PSC.select("a").from("t").where(expr).build().query(), expr);
            }
        }

        @Test
        void testQuotedRegionsPreserveBoundariesAndValidateOffsets() {
            final String literal = "q'[it's ?]'";
            final String typed = "q'ordinary'";
            final String escaped = "E'it\\'s'";
            final String text = String.join(", ", literal, typed, escaped, "'unfinished");
            final QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions(text);
            assertEquals(literal.length() - 1, quotes.closingIndex(1, false, true));
            assertEquals(literal.indexOf("'s"), quotes.closingIndex(1, false, false));
            assertEquals(text.indexOf(typed) + typed.length() - 1, quotes.closingIndex(text.indexOf(typed) + 1, false, true));
            assertEquals(text.indexOf(escaped) + escaped.length() - 1, quotes.closingIndex(text.indexOf(escaped) + 1, false, true));
            assertEquals(text.length(), quotes.closingIndex(text.indexOf("'unfinished"), false, true));
            assertThrows(IllegalArgumentException.class, () -> new QueryUtil.QuotedRegions(null));
            assertThrows(IllegalArgumentException.class, () -> quotes.closingIndex(0, false, true));
            assertThrows(IndexOutOfBoundsException.class, () -> quotes.closingIndex(text.length(), false, true));
        }

        @Test
        void testAppendRawExpressionConvertsUnicodeColumnNamesInsideExpressions() {
            for (final String name : List.of("ÅgeValue", "名字Value", "\uD801\uDC00fooBar")) {
                final String converted = QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE);
                assertEquals(converted, SqlExpression.of(name).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("F(" + converted + ")", SqlExpression.of("F(" + name + ")").toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("\"t\"." + converted, SqlExpression.of("\"t\"." + name).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals(name + "(first_name)", SqlExpression.of(name + "(firstName)").toSql(NamingPolicy.SNAKE_CASE));
            }
        }

        @Test
        void testAppendRawExpressionConvertsColumnsAfterStandaloneMarkers() {
            assertEquals("${selectedTable}.first_name::numeric", SqlExpression.of("${selectedTable}.firstName::numeric").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("${selectedTable}.readName(first_name)", SqlExpression.of("${selectedTable}.readName(firstName)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("#{item, jdbcType=VARCHAR}.user_name", QueryUtil.convertPropName("#{item, jdbcType=VARCHAR}.userName", NamingPolicy.SNAKE_CASE));
            assertEquals("${table}.day_counts[row_id][col_id]", QueryUtil.convertPropName("${table}.dayCounts[rowId][colId]", NamingPolicy.SNAKE_CASE));
            assertEquals("${table}.\"firstName\"", QueryUtil.convertPropName("${table}.\"firstName\"", NamingPolicy.SNAKE_CASE));

            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final StringBuilder output = new StringBuilder();
            final String expr = "${table}.columnName + columnName";
            QueryUtil.appendRawExpression(output, expr, tokenizer.tokenize(expr), tokenizer, false, word -> "t." + word, word -> word);
            assertEquals("${table}.columnName + t.columnName", output.toString());
        }

        // Regression: appendRawExpression had no direct tests; its argument checks used literal names instead of cs constants,
        // and a backslash before a quote that does not close its own region (\" inside '...') switched the rest to verbatim.
        @Test
        void testAppendRawExpressionReturnsTheVerbatimStartAndRejectsNullArguments() {
            final int[] verbatimFrom = new int[1];

            assertEquals("first_name = 'x'", renderRaw("firstName = 'x'", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);

            // Verbatim from the first token whose extent depends on the backslash reading, at its exact index in expr.
            assertEquals("a_b = 'C:\\' AND firstName = 1", renderRaw("aB = 'C:\\' AND firstName = 1", false, verbatimFrom));
            assertEquals(5, verbatimFrom[0]);

            // A backslash before a quote that does not close the region leaves both readings in agreement.
            assertEquals("payload = '{\"a\":\"b\\\"c\"}' AND created_at > 1",
                    renderRaw("payload = '{\"a\":\"b\\\"c\"}' AND createdAt > 1", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);

            // backslashEscapesOnly (MySQL) takes the tokenizer's reading as authoritative and never goes verbatim.
            assertEquals("a = 'It\\'s' AND first_name = 1", renderRaw("a = 'It\\'s' AND firstName = 1", true, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);

            // Appends to what the builder already holds, and keeps the line break between two adjacent string literals.
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final StringBuilder sb = new StringBuilder("WHERE ");
            final String lines = "msg = 'hello '\n'world'";
            assertEquals(-1, QueryUtil.appendRawExpression(sb, lines, tokenizer.tokenize(lines), tokenizer, false, w -> w, w -> w));
            assertEquals("WHERE msg = 'hello '\n'world'", sb.toString());

            // Tokens that cannot be located in expr: nothing is guessed, the whole of expr is appended as written.
            final StringBuilder fallback = new StringBuilder();
            assertEquals(0, QueryUtil.appendRawExpression(fallback, "zz = 'C:\\' AND firstName = 1", tokenizer.tokenize("aB = 'C:\\' AND firstName = 1"),
                    tokenizer, false, w -> w.toUpperCase(), w -> w.toUpperCase()));
            assertEquals("zz = 'C:\\' AND firstName = 1", fallback.toString());

            final List<String> tokens = tokenizer.tokenize("a");
            final java.util.function.UnaryOperator<String> same = w -> w;
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendRawExpression(null, "a", tokens, tokenizer, false, same, same));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendRawExpression(new StringBuilder(), null, tokens, tokenizer, false, same, same));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendRawExpression(new StringBuilder(), "a", null, tokenizer, false, same, same));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendRawExpression(new StringBuilder(), "a", tokens, null, false, same, same));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.appendRawExpression(new StringBuilder(), "a", tokens, tokenizer, false, null, same));
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> QueryUtil.appendRawExpression(new StringBuilder(), "a", tokens, tokenizer, false, same, null));
            assertTrue(e.getMessage().contains(cs.qualifiedPartConverter), e.getMessage());
        }

        @Test
        void testDollarQuoteRemainderAfterTheClosingTagStaysAToken() {
            final StringBuilder rendered = new StringBuilder();

            // One token longer than the closing tag, so the identifier glued after $$a$$ is converted on its own.
            assertEquals(-1, QueryUtil.appendRawExpression(rendered, "$$a$$b", List.of("$$a$$b"), SqlParser.tokenizer(), false, String::toUpperCase,
                    String::toUpperCase));
            assertEquals("$$a$$B", rendered.toString());
        }

        @Test
        void testFirstEscapeDependentTokenIgnoresRetainedHashComment() {
            final String expr = "# 'a\\'b'\nfirstName = 1";
            final List<String> tokens = List.of("# 'a\\'b'\n", "firstName", " ", "=", " ", "1");
            final StringBuilder sb = new StringBuilder();
            final int verbatimFrom = QueryUtil.appendRawExpression(sb, expr, tokens, SqlParser.tokenizer(), false,
                    w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE), w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE));
            assertEquals(-1, verbatimFrom);
            assertEquals("# 'a\\'b'\nfirst_name = 1", sb.toString());

            // A genuinely escape-dependent token after a retained hash comment still switches to verbatim from that token.
            final String exprWithLiteral = "# 'a\\'b'\nfirstName = 'c\\'d' AND lastName = 1";
            final List<String> tokensWithLiteral = List.of("# 'a\\'b'\n", "firstName", " ", "=", " ", "'c\\'d'", " ", "AND", " ", "lastName", " ", "=", " ",
                    "1");
            final StringBuilder sb2 = new StringBuilder();
            final int verbatimFrom2 = QueryUtil.appendRawExpression(sb2, exprWithLiteral, tokensWithLiteral, SqlParser.tokenizer(), false,
                    w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE), w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE));
            assertEquals(exprWithLiteral.indexOf("'c\\'d'"), verbatimFrom2);
            assertEquals("# 'a\\'b'\nfirst_name = 'c\\'d' AND lastName = 1", sb2.toString());
        }

        @Test
        void testJoinMappedNameWithTrailingRetainedComment() {
            final String expr = "addr . street /* /* trailing */ */ = 1";
            final StringBuilder sb = new StringBuilder();
            QueryUtil.appendRawExpression(sb, expr, QueryUtil.tokenizeExpression(expr), SqlParser.tokenizer(), false,
                    w -> "addr.street".equals(w) ? "address_street" : w, w -> w, "addr.street"::equals);
            assertEquals("address_street /* /* trailing */ */ = 1", sb.toString());

            final String atEnd = "addr . street /* /* trailing */ */";
            final StringBuilder sbEnd = new StringBuilder();
            QueryUtil.appendRawExpression(sbEnd, atEnd, QueryUtil.tokenizeExpression(atEnd), SqlParser.tokenizer(), false,
                    w -> "addr.street".equals(w) ? "address_street" : w, w -> w, "addr.street"::equals);
            assertEquals("address_street /* /* trailing */ */", sbEnd.toString());

            final String midAndTrailing = "addr /* /* mid */ */ . street /* /* trailing */ */ = 1";
            final StringBuilder sbMid = new StringBuilder();
            QueryUtil.appendRawExpression(sbMid, midAndTrailing, QueryUtil.tokenizeExpression(midAndTrailing), SqlParser.tokenizer(), false,
                    w -> "addr.street".equals(w) ? "address_street" : w, w -> w, "addr.street"::equals);
            assertEquals("/* /* mid */ */ address_street /* /* trailing */ */ = 1", sbMid.toString());

            final String hashTrailing = "addr . street # note\n= 1";
            final List<String> hashTokens = List.of("addr", " ", ".", " ", "street", " ", "# note\n", "=", " ", "1");
            final StringBuilder sbHash = new StringBuilder();
            QueryUtil.appendRawExpression(sbHash, hashTrailing, hashTokens, SqlParser.tokenizer(), false, w -> "addr.street".equals(w) ? "address_street" : w,
                    w -> w, "addr.street"::equals);
            assertEquals("address_street # note\n= 1", sbHash.toString());
        }

        @Test
        void testRawExpressionFallsBackWhenDollarQuotedTokensCannotBeLocated() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final String sql = "firstName = $$unclosed";
            final StringBuilder result = new StringBuilder("WHERE ");
            assertEquals(0, QueryUtil.appendRawExpression(result, sql, List.of("otherName", "=", "$$unclosed"), tokenizer, false, String::toUpperCase,
                    String::toUpperCase));
            assertEquals("WHERE " + sql, result.toString());
        }

        @Test
        void testRetainedCarriageReturnCommentPreservesQualifiedColumnContext() {
            // retained lone-CR "-- ...\r...\n" comment preserves qualifier context in appendRawExpression.
            final StringBuilder rawOut = new StringBuilder();
            QueryUtil.appendRawExpression(rawOut, "t. -- c\rfoo\nfirstName", List.of("t", ".", " ", "-- c\rfoo\n", "firstName"), SqlParser.tokenizer(), true,
                    w -> "UNQUALIFIED_" + w, w -> "first_name");
            assertEquals("UNQUALIFIED_t. -- c\rfoo\nfirst_name", rawOut.toString());
        }

        @Test
        void testAdjacentStringLiteralsWithoutALineBreakKeepTheSpace() {
            final String expr = "msg = 'hello ' 'world'";
            final StringBuilder rendered = new StringBuilder();

            assertEquals(-1, appendUnchanged(rendered, expr, SqlParser.tokenizer().tokenize(expr)));
            assertEquals(expr, rendered.toString());
            assertFalse(rendered.toString().contains("\n"));
        }

        @Test
        void testCastTypeWithNoFollowingTokenReadsAnEmptyNextToken() {
            final String expr = "id::text ";
            final StringBuilder rendered = new StringBuilder();

            assertEquals(-1, appendUnchanged(rendered, expr, SqlParser.tokenizer().tokenize(expr)));
            assertEquals(expr, rendered.toString());
        }

        @Test
        void testEmptyAngleBracketTokenIsNotATypeDelimiter() {
            final StringBuilder rendered = new StringBuilder();
            final List<String> tokens = List.of("CAST", "(", "x", " ", "AS", " ", "", "STRUCT", "<>", ")");

            assertEquals(-1, appendUnchanged(rendered, "CAST(x AS STRUCT<>)", tokens));
            assertEquals("CAST(x AS STRUCT<>)", rendered.toString());
        }

        @Test
        void testGluedUnclosedPlaceholderIsCopiedAsWritten() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final String hash = "col#{unclosed";
            final String dollar = "log_${month";
            final StringBuilder hashRendered = new StringBuilder();
            final StringBuilder dollarRendered = new StringBuilder();

            assertEquals(-1, appendUnchanged(hashRendered, hash, tokenizer.tokenize(hash)));
            assertEquals(-1, appendUnchanged(dollarRendered, dollar, tokenizer.tokenize(dollar)));
            assertEquals(hash, hashRendered.toString());
            assertEquals(dollar, dollarRendered.toString());
        }

        @Test
        void testIdentifierShapeRejectsEmptyMappingsAndNonAsciiEscapeDigits() throws Exception {
            final var unqualified = QueryUtil.class.getDeclaredMethod("isUnqualifiedColumnName", String.class);
            unqualified.setAccessible(true);
            assertEquals(false, unqualified.invoke(null, ""));
            assertEquals(false, unqualified.invoke(null, "U&\"name\" UESCAPE E'\\xＦ1'"));
            final var identifier = QueryUtil.class.getDeclaredMethod("isIdentifierNameChar", char.class);
            identifier.setAccessible(true);
            assertEquals(true, identifier.invoke(null, '名'));
            assertEquals(true, identifier.invoke(null, '\uD83D'));
            assertEquals(true, identifier.invoke(null, '\u0301'));
            assertEquals(false, identifier.invoke(null, '\u3000'));
        }

        @Test
        void testRawExpressionsKeepGluedMarkerMetadata() {
            final int[] verbatimFrom = new int[1];
            // multi-token braced markers glued to non-identifier prefixes or after closed brackets preserve MyBatis metadata.
            assertEquals("1:#{b, jdbcType=VARCHAR}", renderRaw("1:#{b, jdbcType=VARCHAR}", false, verbatimFrom));
            assertEquals(":#{b, jdbcType=VARCHAR}", renderRaw(":#{b, jdbcType=VARCHAR}", false, verbatimFrom));
            assertEquals("arr[0]#{b, jdbcType=VARCHAR}", renderRaw("arr[0]#{b, jdbcType=VARCHAR}", false, verbatimFrom));
            assertEquals("arr[0] #{b, jdbcType=VARCHAR}", renderRaw("arr[0] #{b, jdbcType=VARCHAR}", false, verbatimFrom));
        }

        @Test
        void testRawTokenAlignmentMarksTheRemainingTokensUnlocated() throws Exception {
            final var offsets = QueryUtil.class.getDeclaredMethod("tokenSourceOffsets", String.class, List.class, int.class, boolean.class);
            offsets.setAccessible(true);
            for (final boolean hashComments : new boolean[] { true, false }) {
                assertArrayEquals(new int[] { 0, -1, -1 }, (int[]) offsets.invoke(null, "a", List.of("a", "b", "c"), 2, hashComments));
                assertArrayEquals(new int[] { 0, -1 }, (int[]) offsets.invoke(null, "a /* unfinished", List.of("a", "b"), 1, hashComments));
            }
        }

        @Test
        void testTrailingAsciiSpacePreservedAfterNonAsciiSpace() {
            final int[] verbatimFrom = new int[1];
            assertEquals("first_name ", renderRaw("firstName\u3000 ", false, verbatimFrom));
            assertEquals("first_name", renderRaw("firstName\u3000", false, verbatimFrom));
            assertEquals("first_name ", renderRaw("firstName \u3000", false, verbatimFrom));
            assertEquals("first_name ", renderRaw("firstName\u3000 \u3000", false, verbatimFrom));
            assertEquals("first_name = last_name ", renderRaw("firstName\u3000 = lastName\u3000 ", false, verbatimFrom));
        }

        @Test
        void testTypeNameAfterCastKeepsDelimitedIdentifiers() {
            assertEquals("id :: `orderStatus`", renderUnchanged("id :: `orderStatus`"));
            assertEquals("id :: [orderStatus]", renderUnchanged("id :: [orderStatus]"));
        }

        @Test
        void testDollarTagGluedToAnIdentifierCannotStartALiteral() {
            final String source = "firstName$$text$$";
            final StringBuilder sql = new StringBuilder();
            assertEquals(-1, QueryUtil.appendRawExpression(sql, source, List.of("firstName", "$$text$$"), SqlParser.tokenizer(), false, word -> "col_" + word,
                    word -> word));
            assertEquals("col_firstName$$text$$", sql.toString());
        }

        @Test
        void testUnmatchedDollarTagPreservesLaterDelimitersAndSpaces() {
            final String source = "$unmatched$ \u2003firstName + $q$ innerName\u2003moreName $q$ \u2003lastName";
            final var tokenizer = SqlParser.tokenizer();
            final StringBuilder sql = new StringBuilder();
            assertEquals(0, QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, NamingPolicy.SNAKE_CASE::convert,
                    NamingPolicy.SNAKE_CASE::convert));
            assertEquals(source, sql.toString());
        }

        @Test
        void testIncompleteModifiersAreRenderedAsColumnNames() {
            assertEquals("count(col_distinct", renderMapped("count(distinct"));
            assertEquals("count(distinct col_id)", renderMapped("count(distinct id)"));
            assertEquals("sum(col_ALL ", renderMapped("sum(ALL "));
            assertEquals("col_interval col_days", renderMapped("interval days"));
            assertEquals("col_interval :qty", renderMapped("interval :qty"));
            assertEquals("col_x + interval 3 day", renderMapped("x + interval 3 day"));
            assertEquals("col_id::type#{open", renderMapped("id::type#{open"));
        }

        @Test
        void testNestedAliasShadowingStopsAtFunctionArguments() {
            final String source = "(SELECT a.firstName FROM f(a.id) a)";
            final StringBuilder sql = new StringBuilder();
            final var tokenizer = SqlParser.tokenizer();
            QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "outer_" + word,
                    word -> QueryUtil.convertIdentifier(word, NamingPolicy.SNAKE_CASE), null,
                    (word, names) -> word.contains(".") && !names.usesUnqualified("a"), false, false, true);
            assertEquals("(select a.first_name from f(outer_a.id) a)", sql.toString());
        }

        @Test
        void testNestedExpressionsDistinguishLocalColumnsFromOuterReferences() {
            final String source = "(SELECT ownerId, ownerId.firstName FROM people)";
            final StringBuilder sql = new StringBuilder();
            final var tokenizer = SqlParser.tokenizer();
            QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "outer_" + word, NamingPolicy.SNAKE_CASE::convert,
                    null, (word, names) -> !names.usesUnqualified("ownerId"), false, false, true);
            assertEquals("(select owner_id, owner_id.first_name from people)", sql.toString());
        }

        @Test
        void testRepeatedAliasesInsideUnionHaveLocalScope() {
            final var tokenizer = SqlParser.tokenizer();
            for (final String alias : List.of("uD", "UD")) {
                final String source = "(SELECT uD.id FROM people uD UNION SELECT " + alias + ".id FROM archive " + alias + ")";
                final StringBuilder sql = new StringBuilder();
                QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "outer_" + word,
                        word -> QueryUtil.convertIdentifier(word, NamingPolicy.SNAKE_CASE), null,
                        (word, names) -> word.contains(".") && !names.usesUnqualified("uD"), false, false, true);
                final String rendered = NamingPolicy.SNAKE_CASE.convert(alias);
                assertEquals("(select u_d.id from people u_d union select " + rendered + ".id from archive " + rendered + ")", sql.toString());
            }
        }

        @Test
        void testAdjacentAndPostMarkerDollarQuotesPreserveUnicodeSpacesAndUnmatchedTagsDoNotSwallowLaterTokens() {
            for (final String expression : List.of("$$one$$$$two\u00a0camelCase$$", "#{a}$$two\u00a0camelCase$$", "${a}$$two\u00a0camelCase$$",
                    "#{a, b}$$two\u00a0camelCase$$")) {
                assertEquals(expression, Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
                assertEquals(expression, Dsl.PSC.renderCondition(Filters.expr(expression)).build().query(), expression);
            }

            assertEquals("$$one$$$$two\u00a0camelCase$$ AND team_name = 1",
                    Filters.expr("$$one$$$$two\u00a0camelCase$$\u00a0AND\u00a0teamName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("$$ y $$$$ z\u00a0camelCase $$ AND team_name = 1",
                    Filters.expr("$$ y $$$$ z\u00a0camelCase $$ AND teamName\u00a0= 1").toSql(NamingPolicy.SNAKE_CASE));

            // On MySQL (where $$ and $tag$ are identifiers rather than dollar quotes), an unclosed tag must not
            // prevent Unicode-space splitting and identifier conversion on subsequent tokens.
            final Dsl mysql = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
            assertEquals("SELECT * FROM t WHERE $$ = 1 AND team_name = 2",
                    mysql.select("*").from("t").where(Filters.expr("$$ = 1 AND teamName\u00a0= 2")).build().query());
            assertEquals("SELECT * FROM t WHERE key_name = $tag$ AND team_name = 1",
                    mysql.select("*").from("t").where(Filters.expr("keyName = $tag$ AND teamName\u00a0= 1")).build().query());
            assertEquals("SELECT * FROM t WHERE a = $t1$ AND b = $t2$ AND team_name = 1",
                    mysql.select("*").from("t").where(Filters.expr("a = $t1$ AND b = $t2$ AND teamName\u00a0= 1")).build().query());
        }

        @Test
        void testAdjacentDollarQuotesKeepTheirBoundariesAndFinalSuffix() {
            final String many = "$$x$$".repeat(8_000);
            for (final String literals : List.of(many, "$tag$a b$tag$" + many, many + "$tag$c d$tag$", "$$a$$$$b$$")) {
                assertEquals(literals + "::text AND first_name = 1", Filters.expr(literals + "::text AND firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            }
            assertEquals("$$a$$$$b$$tail_name", Filters.expr("$$a$$$$b$$tailName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("$$a$$$$unclosed firstName", Filters.expr("$$a$$$$unclosed firstName").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testBracedMarkersWithQuotedClosingBracesPreserveUnicodeSpacesAndGluedSuffixes() {
            for (final String marker : List.of("${map['a}\u00a0camelCase']}", "${map[\"a}\u00a0camelCase\"]}", "${map['a''}\u00a0camelCase']}")) {
                assertEquals(marker, Filters.expr(marker).toSql(NamingPolicy.SNAKE_CASE), marker);
                assertEquals(marker + " AND team_name = 1", Filters.expr(marker + "\u00a0AND\u3000teamName\u00a0= 1").toSql(NamingPolicy.SNAKE_CASE), marker);
                assertEquals(marker + " AND team_name = 1", Dsl.PSC.renderCondition(Filters.expr(marker + "\u00a0AND\u3000teamName\u00a0= 1")).build().query(),
                        marker);
            }

            // Raw SqlExpression.toSql and hasEmptySortListItem also respect quoted closing braces inside #{...} markers.
            final String myBatisMarker = "#{map['a}\u00a0camelCase']}";
            assertEquals(myBatisMarker, Filters.expr(myBatisMarker).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(myBatisMarker + " AND team_name = 1", Filters.expr(myBatisMarker + "\u00a0AND\u3000teamName\u00a0= 1").toSql(NamingPolicy.SNAKE_CASE));
            assertFalse(QueryUtil.hasEmptySortListItem("#{map['a}, ,b']}"));
            assertTrue(QueryUtil.hasEmptySortListItem("#{map['a}, ,b']}, "));

            assertEquals("log_${map['a}.camelCase']}.created_at", Filters.expr("log_${map['a}.camelCase']}.createdAt").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("log_${map['a}\u00a0camelCase']}.created_at",
                    Filters.expr("log_${map['a}\u00a0camelCase']}.createdAt").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("log_${map['a}\u00a0camelCase']}.created_at",
                    Dsl.PSC.renderCondition(Filters.expr("log_${map['a}\u00a0camelCase']}.createdAt")).build().query());
        }

        @Test
        void testMySqlDollarIdentifiersDoNotHideUnicodeSpaces() {
            for (final String product : List.of("MySQL", "MariaDB")) {
                final Dsl mysql = dialect(product);
                for (final String suffix : List.of("$abc$", "'$abc$'")) {
                    final String expression = "x = $abc$ AND teamName\u3000IS\u00a0NULL OR y = " + suffix;
                    assertEquals("SELECT * FROM t WHERE x = $abc$ AND team_name IS NULL OR y = " + suffix,
                            mysql.select("*").from("t").where(Filters.expr(expression)).build().query());
                }
                assertEquals("SELECT * FROM t WHERE $$ = 1 AND team_name IS NULL OR x = '$$'",
                        mysql.select("*").from("t").where(Filters.expr("$$ = 1 AND teamName\u3000IS\u00a0NULL OR x = '$$'")).build().query());
            }
            assertEquals("SELECT * FROM t WHERE x = $abc$ teamName\u3000IS\u00a0NULL $abc$ AND last_name = 1",
                    dialect("PostgreSQL").select("*")
                            .from("t")
                            .where(Filters.expr("x = $abc$ teamName\u3000IS\u00a0NULL $abc$ AND lastName = 1"))
                            .build()
                            .query());
        }

        @Test
        void testUnicodeGapsAfterDollarMarkersAndLiteralsAreOutsideTheToken() {
            for (final String marker : List.of("$1", "${userName}", "#{userName,\u3000jdbcType=VARCHAR}", "$$A\u00a0B$$", "$tag$X\u3000Y$tag$",
                    "$tag$X \u3000 Y$tag$")) {
                final String expression = "keyName\u00a0= " + marker + "\u00a0AND\u3000teamName = 1";
                final String expected = "key_name = " + marker + " AND team_name = 1";
                assertEquals(expected, Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals(expected, Dsl.PSC.renderCondition(Filters.expr(expression)).build().query());
            }
            for (final String literal : List.of("$$payload${text$$", "$$payload ${text$$", "$tag$payload ${text$tag$")) {
                final String expression = "keyName = " + literal + " AND teamName\u3000IS\u00a0NULL OR id = ${id}";
                assertEquals("key_name = " + literal + " AND team_name IS NULL OR id = ${id}", Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE));
            }
        }

        @Test
        void testUnicodeSpacesBeforeAndAfterMultitokenDollarQuotes() {
            for (final String literal : List.of("$$ y $$", "$tag$ y $tag$", "$$x  y\u00a0z $$", "$$payload ${text$$")) {
                final String expression = "keyName =\u00a0" + literal + "\u00a0AND\u3000teamName = 1";
                final String expected = "key_name = " + literal + " AND team_name = 1";
                assertEquals(expected, Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals(expected, Dsl.PSC.renderCondition(Filters.expr(expression)).build().query());
            }
        }

        @Test
        void testDistinctCanIntroduceAComparisonOrAnAggregateArgument() {
            assertPredicate("e.event_day is distinct from e.origin", "day is distinct from from");
            assertPredicate("e.origin is not distinct from e.separate", "from is not distinct from distinct");
            assertPredicate("count(distinct e.event_day) > 0", "count(distinct day) > 0");
            assertPredicate("count(distinct e.origin) > 0", "count(distinct from) > 0");
            assertPredicate("count(distinct ?) > 0", "count(distinct ?) > 0");
            assertPredicate("sum(all e.all_rows) > 0", "sum(all all) > 0");
            assertPredicate("e.separate is not null and count(e.separate) > 0", "distinct is not null and count(distinct) > 0");
            assertPredicate("sum(e.separate + 1) > 0", "sum(distinct + 1) > 0");
            assertPredicate("(e.separate isnull) or sum(e.all_rows notnull) > 0", "(distinct isnull) or sum(all notnull) > 0");
            assertPredicate("(e.separate ? 'tag') or (e.all_rows regexp '[A-Z]')", "(distinct ? 'tag') or (all regexp '[A-Z]')");
        }

        @Test
        void testExtractPreservesTheFieldAndMapsTheSource() {
            assertPredicate("extract(day from e.created_on) = e.event_day", "extract(day from createdAt) = day");
            assertPredicate("ExTrAcT(day FrOm e.origin) = max(e.event_day)", "ExTrAcT(day FrOm from) = max(day)");
            assertPredicate("extract(e.event_day) = e.event_day", "extract(day) = day");
            assertEquals("extract(timezone_hour from createdAt)", Filters.expr("extract(timezone_hour from created_at)").toSql(NamingPolicy.CAMEL_CASE));
        }

        @Test
        void testIntervalDistinguishesQuantityAndUnitFromMappedProperties() {
            assertPredicate("e.created_on + interval e.event_day day > e.created_on", "createdAt + interval day day > createdAt");
            assertPredicate("e.created_on - interval :n day < e.created_on", "createdAt - interval :n day < createdAt");
            assertPredicate("e.created_on + interval e.event_day day_hour > e.created_on", "createdAt + interval day day_hour > createdAt");
            assertPredicate("e.duration > e.event_day", "interval > day");
        }

        @Test
        void testMixedCaseOperatorsDoNotAcquireUnderscores() {
            assertPredicate("e.event_day iS nOt DiStInCt fRoM e.created_on aNd COUNT(dIsTiNcT e.event_day) > 0",
                    "day iS nOt DiStInCt fRoM createdAt aNd COUNT(dIsTiNcT day) > 0");
            assertEquals("event_day > 0 aNd created_at iS nOt null", Filters.expr("eventDay > 0 aNd createdAt iS nOt null").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testNestedQueryGroupsEmptyParensAndDerivedTableBranches() {
            // Empty parens inside a nested query exercise NestedNames.markQueryGroup's empty-group return.
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT NOW(), u.fname FROM (SELECT 1) AS x)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT NOW(), u.firstName FROM (SELECT 1) AS x)").build().query());

            // Doubly-parenthesized branch inside a compound derived table exercises NestedNames.readNames branch unwinding.
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM (((SELECT 1 AS first_name)) UNION (SELECT 2 AS first_name)) AS u)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM (((SELECT 1 AS firstName)) UNION (SELECT 2 AS firstName)) AS u)")
                            .build()
                            .query());

            // Parenthesized query tails and set operators keep the wrapper classified as a query group.
            for (final String body : List.of("(SELECT 1 AS firstName) order by 1", "(SELECT 1 AS firstName) limit 1", "(SELECT 1 AS firstName) offset 0",
                    "(SELECT 1 AS firstName) fetch first 1 rows only", "(SELECT 1 AS firstName) for update",
                    "(SELECT 1 AS firstName) intersect (SELECT 1 AS firstName)", "(SELECT 1 AS firstName) except (SELECT 2 AS firstName)",
                    "(SELECT 1 AS firstName) minus (SELECT 2 AS firstName)")) {
                final String expected = "SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM (" + body.replace("firstName", "first_name") + ") AS u)";
                assertEquals(expected,
                        Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM (" + body + ") AS u)").build().query(),
                        body);
            }

            // LATERAL/APPLY, table-function outer arguments, quoted/non-word FROM names, and join group aliases.
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT 1 FROM t1, LATERAL (SELECT u.fname FROM t2) AS x)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT 1 FROM t1, LATERAL (SELECT u.firstName FROM t2) AS x)")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT 1 FROM t1 CROSS APPLY (SELECT u.fname FROM t2) AS x)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT 1 FROM t1 CROSS APPLY (SELECT u.firstName FROM t2) AS x)")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM t1, unnest(u.fname) AS u)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM t1, unnest(u . firstName) AS u)")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM t1 AS u, unnest(u.first_name) AS x)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM t1 AS u, unnest(u.firstName) AS x)")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM [dbo].\"u\")",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM [dbo].\"u\")").build().query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM [dbo].123, t1)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM [dbo].123, t1)").build().query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM 123)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM 123)").build().query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM (t1 JOIN t2 ON t1.id = t2.id) \"g\")",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM (t1 JOIN t2 ON t1.id = t2.id) \"g\")")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM (t1 JOIN t2 ON t1.id = t2.id) g)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM (t1 JOIN t2 ON t1.id = t2.id) g)")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM (t1 JOIN t2 ON t1.id = t2.id) WHERE 1 = 1)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM (t1 JOIN t2 ON t1.id = t2.id) WHERE 1 = 1)")
                            .build()
                            .query());

            // Additional NestedNames branches: ON/nested-paren subqueries, non-query union branch, non-word alias, subscript outerQuery, case-respelled localQualifier.
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM t1 ON (SELECT 1) = 1)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM t1 ON (SELECT 1) = 1)").build().query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM t1 JOIN t2 ON ((t1.id = (SELECT 1))))",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM t1 JOIN t2 ON ((t1.id = (SELECT 1))))")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM ((SELECT 1 AS first_name) UNION (1)))",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT u.firstName FROM ((SELECT 1 AS firstName) UNION (1)))")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM t1 123)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM t1 123)").build().query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.fname FROM \"a\"x)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM \"a\"x)").build().query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT arr[(SELECT u.first_name FROM t2)] FROM t1 AS u)",
                    Dsl.PSC.select("1")
                            .from(ShadowOuterUser.class, "u")
                            .where("EXISTS (SELECT arr[(SELECT u.firstName FROM t2)] FROM t1 AS u)")
                            .build()
                            .query());
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT ud.first_name FROM t1 AS u_d)",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT UD.firstName FROM t1 AS uD)").build().query());

            // Unclosed nested queries tested directly via appendRawExpression (bypassing builder balance checks).
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            for (final String expr : List.of("(SELECT u.firstName FROM t1 WHERE (", "(SELECT u.firstName FROM ((",
                    "(SELECT u.firstName FROM (t1 JOIN t2 ON t1.id = t2.id)", "(SELECT u.firstName FROM t1")) {
                final StringBuilder sb = new StringBuilder();
                QueryUtil.appendRawExpression(sb, expr, tokenizer.tokenize(expr), tokenizer, false,
                        w -> "u.firstName".equals(w) ? "u.fname" : QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE),
                        w -> QueryUtil.convertIdentifier(w, NamingPolicy.SNAKE_CASE), "u.firstName"::equals);
                assertTrue(sb.toString().contains("u.fname"), expr + " -> " + sb);
            }

            // joinMappedName trailing dot, same-length different mapping, restoreMappedPathComments (/* and --\n), stopAtResultAlias.
            final StringBuilder mappedDot = new StringBuilder();
            QueryUtil.appendRawExpression(mappedDot, "a . + 1", tokenizer.tokenize("a . + 1"), tokenizer, false, w -> "a.b".equals(w) ? "x" : w, w -> w,
                    "a.b"::equals);
            assertEquals("a . + 1", mappedDot.toString());

            final StringBuilder mappedSameLen = new StringBuilder();
            QueryUtil.appendRawExpression(mappedSameLen, "a . b", tokenizer.tokenize("a . b"), tokenizer, false, w -> "a.b".equals(w) ? "x.y" : w, w -> w,
                    "a.b"::equals);
            assertEquals("x.y", mappedSameLen.toString());

            final StringBuilder mappedComments = new StringBuilder();
            final String commentPath = "a /*+ h */ . --x\n b";
            QueryUtil.appendRawExpression(mappedComments, commentPath, QueryUtil.tokenizeExpression(commentPath), tokenizer, false,
                    w -> "a.b".equals(w) ? "mapped_col" : w, w -> w, "a.b"::equals);
            assertEquals("/*+ h */ mapped_col", mappedComments.toString());

            final StringBuilder stopPlaceholder = new StringBuilder();
            QueryUtil.appendRawExpression(stopPlaceholder, "#{a AS b} AS aliasName", tokenizer.tokenize("#{a AS b} AS aliasName"), tokenizer, false, w -> w,
                    w -> w, null, (n, nn) -> true, false, true, true);
            assertEquals("#{a AS b} ", stopPlaceholder.toString());

            final StringBuilder stopParen = new StringBuilder();
            QueryUtil.appendRawExpression(stopParen, "(1 AS x) AS aliasName", tokenizer.tokenize("(1 AS x) AS aliasName"), tokenizer, false, w -> w, w -> w,
                    null, (n, nn) -> true, false, true, true);
            assertEquals("(1 AS x) ", stopParen.toString());
        }

        @Test
        void testPreservesArrayResultCastClausesAggregateEdgesAndAdjacentLiterals() {
            for (final String preserving : List.of("", "+", "THEN", "ELSE", "SELECT", "FROM", "COALESCE", "IFNULL", "NULLIF", "NVL", "LEAST", "GREATEST",
                    "ARRAY_CAT", "ARRAY_CONCAT", "ARRAY_PREPEND")) {
                assertTrue(QueryUtil.preservesArrayResult(preserving), preserving);
            }
            for (final String nonPreserving : List.of("SUM", "CARDINALITY", "\"col\"", "'lit'")) {
                assertFalse(QueryUtil.preservesArrayResult(nonPreserving), nonPreserving);
            }

            assertPredicate("count(distinct ?, e.event_day) > 0", "count(distinct ?, day) > 0");
            assertPredicate("count(e.separate ? 'k') > 0", "count(distinct ? 'k') > 0");
            assertPredicate("e.created_on + interval '1' day > e.created_on", "createdAt + interval '1' day > createdAt");
            assertPredicate("e.created_on + interval (1 + 2) day > e.created_on", "createdAt + interval (1 + 2) day > createdAt");
            assertPredicate("e.duration ::int = 1", "interval ::int = 1");
            assertPredicate("e.duration + 1 = 2", "interval + 1 = 2");

            assertEquals("CAST(event_time AS VARCHAR format 'YYYY' at time zone time_zone)",
                    QueryUtil.convertPropName("CAST(eventTime AS VARCHAR format 'YYYY' at time zone timeZone)", NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(event_time AS FORMAT)", QueryUtil.convertPropName("CAST(eventTime AS FORMAT)", NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(event_time AS mySchema. FORMAT)", QueryUtil.convertPropName("CAST(eventTime AS mySchema. FORMAT)", NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(event_time AS myType FORMAT . mySubType)",
                    QueryUtil.convertPropName("CAST(eventTime AS myType FORMAT . mySubType)", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name :: \"MyType\" + second_name :: `MyType` + third_name :: [MyType]",
                    QueryUtil.convertPropName("firstName :: \"MyType\" + secondName :: `MyType` + thirdName :: [MyType]", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name::types.myType + second_name", QueryUtil.convertPropName("firstName::types.myType + secondName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name#{b}::int + second_name${c}::int",
                    QueryUtil.convertPropName("firstName#{b}::int + secondName${c}::int", NamingPolicy.SNAKE_CASE));
            assertEquals("(first_name::character varying ARRAY [10])[row_idx]",
                    QueryUtil.convertPropName("(firstName::character varying ARRAY [10])[rowIdx]", NamingPolicy.SNAKE_CASE));

            assertEquals("'a' /*+ h */\n'b'", QueryUtil.convertPropName("'a' /*+ h */\n'b'", NamingPolicy.SNAKE_CASE));
            assertEquals("'a' /*+ h */ 'b'", QueryUtil.convertPropName("'a' /*+ h */ 'b'", NamingPolicy.SNAKE_CASE));
            assertEquals("'a' /*+ h */ + first_name", QueryUtil.convertPropName("'a' /*+ h */ + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("'a' /*+ h */", QueryUtil.convertPropName("'a' /*+ h */", NamingPolicy.SNAKE_CASE));
            assertEquals("'a' ", QueryUtil.convertPropName("'a' ", NamingPolicy.SNAKE_CASE));
            assertEquals("", renderUnchanged("/* only comment */"));

            // strippedCommentGapStart, long keyword miss, aggregate/interval/cast/placeholder/dot/quote-end edge branches.
            final StringBuilder blankOnly = new StringBuilder();
            assertEquals(-1, appendUnchanged(blankOnly, " /* c */", List.of(" ")));
            assertEquals("", blankOnly.toString());
            final StringBuilder doubleBlank = new StringBuilder();
            assertEquals(-1, appendUnchanged(doubleBlank, " /* c */", List.of(" ", " ")));
            assertEquals(" ", doubleBlank.toString());
            final StringBuilder nbspGap = new StringBuilder();
            assertEquals(-1, appendUnchanged(nbspGap, "a \u00A0 /* c */", List.of("a", " ")));
            assertEquals("a", nbspGap.toString());

            final String longName = "veryLongIdentifierNameExceedingEverySqlKeywordLength";
            assertEquals(NamingPolicy.SNAKE_CASE.convert(longName), QueryUtil.convertPropName(longName, NamingPolicy.SNAKE_CASE));
            assertEquals("(1 + 2)(3)", QueryUtil.convertPropName("(1 + 2)(3)", NamingPolicy.SNAKE_CASE));
            assertEquals("EXTRACT(day)", QueryUtil.convertPropName("EXTRACT(day)", NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(a AS #{b} format 'y')", QueryUtil.convertPropName("CAST(a AS #{b} format 'y')", NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(a AS VARCHAR format", QueryUtil.convertPropName("CAST(a AS VARCHAR format", NamingPolicy.SNAKE_CASE));
            assertEquals("price ${op}.col_name", QueryUtil.convertPropName("price ${op}.colName", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name::#{b} ", QueryUtil.convertPropName("firstName::#{b} ", NamingPolicy.SNAKE_CASE));
            assertEquals("(a).firstName", QueryUtil.convertPropName("(a).firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT array", QueryUtil.convertPropName("SELECT ARRAY", NamingPolicy.SNAKE_CASE));
            assertEquals("array + 1", QueryUtil.convertPropName("ARRAY + 1", NamingPolicy.SNAKE_CASE));
            assertPredicate("e.event_day IS DISTINCT", "day IS DISTINCT");
            assertPredicate("e.created_on + interval ? day > e.created_on", "createdAt + interval ? day > createdAt");
            assertPredicate("e.duration", "interval");
            assertEquals("count(distinct ?", QueryUtil.convertPropName("count(distinct ?", NamingPolicy.SNAKE_CASE));

            // Backslash-escape operand, Oracle/comment/dash inside backslash token, and misaligned comment token alignment.
            final int[] vf = new int[1];
            assertEquals("ESCAPE'\\'", renderRaw("ESCAPE'\\'", false, vf));
            assertEquals(-1, vf[0]);
            assertEquals("abcdef'\\'", renderRaw("abcdef'\\'", false, vf));
            assertEquals(0, vf[0]);
            assertEquals("x'\\'", renderRaw("x'\\'", false, vf));
            assertEquals(0, vf[0]);
            assertEquals("q'ordinary' AND 'a\\'b' AND firstName = 1", renderRaw("q'ordinary' AND 'a\\'b' AND firstName = 1", false, vf));
            assertTrue(vf[0] > 0);
            assertEquals("q'open \\' + 'a'", renderRaw("q'open \\' + 'a'", false, vf));
            assertEquals(0, vf[0]);
            assertEquals("arr[/* c */ 'a\\'b'] + firstName", renderRaw("arr[/* c */ 'a\\'b'] + firstName", false, vf));
            assertEquals(0, vf[0]);
            assertEquals("arr[/* unclosed \\'] + firstName", renderRaw("arr[/* unclosed \\'] + firstName", false, vf));
            assertEquals(-1, vf[0]);
            assertEquals("arr[a / b 'a\\'b'] + firstName", renderRaw("arr[a / b 'a\\'b'] + firstName", false, vf));
            assertEquals(0, vf[0]);
            assertEquals("arr[-- c\n 'a\\'b'] + firstName", renderRaw("arr[-- c\n 'a\\'b'] + firstName", false, vf));
            assertEquals(0, vf[0]);
            assertEquals("arr[a - b 'a\\'b'] + firstName", renderRaw("arr[a - b 'a\\'b'] + firstName", false, vf));
            assertEquals(0, vf[0]);

            final SqlParser.Tokenizer tok = SqlParser.tokenizer();
            final StringBuilder misalignedDash = new StringBuilder();
            assertEquals(0, QueryUtil.appendRawExpression(misalignedDash, "--foo\n 'a\\'b'", List.of("--bar", "'a\\'b'"), tok, false, w -> w, w -> w));
            final StringBuilder misalignedBlock = new StringBuilder();
            assertEquals(0, QueryUtil.appendRawExpression(misalignedBlock, "/*foo*/ 'a\\'b'", List.of("/*bar*/", "'a\\'b'"), tok, false, w -> w, w -> w));
            final StringBuilder quoteEndedConverter = new StringBuilder();
            QueryUtil.appendRawExpression(quoteEndedConverter, "col", List.of("col"), tok, false, w -> "x'", w -> "x'");
            assertEquals("x'", quoteEndedConverter.toString());
        }
    }

    @Nested
    class RawExpressionSubscripts {
        @Test
        void testSubscriptInteriorStartingWithABracketStaysVerbatim() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            // Two closing brackets so the subscript is terminated; the interior starts with '['.
            // One token, so the leading name is converted and the bracket interior is scanned. The '[' that is not
            // glued to a name (a space precedes it) is what keeps the '#' from being re-tokenized as a comment.
            final String expr = "myTags[a [#]]";
            final StringBuilder rendered = new StringBuilder();
            QueryUtil.appendRawExpression(rendered, expr, List.of(expr), tokenizer, false, String::toUpperCase, String::toUpperCase);
            assertEquals("MYTAGS[a [#]]", rendered.toString());
        }

        @Test
        void testNonAsciiWhitespaceSplitSkipsBracedMarkersAndSubscripts() throws Exception {
            final var scan = QueryUtil.class.getDeclaredMethod("indexOfSplittableWhitespace", String.class, int.class, boolean.class, boolean.class,
                    boolean.class, String[].class, int[].class);
            scan.setAccessible(true);
            final String subscript = "data[lo\u3000:hi]\u3000AS";
            final String marker = "name#{id,\u3000jdbcType=VARCHAR}\u3000AS";
            final String unclosed = "name#{unclosed\u3000AS";
            assertEquals(subscript.lastIndexOf('\u3000'), scan.invoke(null, subscript, 0, true, false, true, new String[1], new int[1]));
            assertEquals(marker.lastIndexOf('\u3000'), scan.invoke(null, marker, 0, true, false, true, new String[1], new int[1]));
            // Unclosed "#{" reports openDelimiter and does not mask whitespace outside a complete marker (handled by splitAtNonSeparatorWhitespace).
            final String[] open = new String[1];
            final int[] openEnd = new int[1];
            assertEquals(-1, scan.invoke(null, unclosed, 0, true, false, true, open, openEnd));
            assertEquals("}", open[0]);
            assertEquals(unclosed.indexOf("#{") + 2, openEnd[0]);
        }

        @Test
        void testChainedSubscriptsKeepQuotedBracketsAndSpaces() {
            final Dsl postgres = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build());
            for (final String literal : List.of("'a]  as  b'", "E'a]  as  b'", "'a'']  as  b'", "\"a]  as  b\"", "$$a]  as  b$$", "$txt$a]  as  b$txt$")) {
                final String item = "arr[1][[" + literal + "]] AS outputAlias";
                for (final Dsl dsl : List.of(PSC, postgres)) {
                    assertEquals("SELECT " + item + " FROM t", dsl.select(item).from("t").build().query(), item);
                }
                assertEquals("my_list[[" + literal + "] + row_index]",
                        QueryUtil.convertPropName("myList[[" + literal + "] + rowIndex]", NamingPolicy.SNAKE_CASE));
            }
        }

        @Test
        void testCompactSliceAndJsonSeparatorsDoNotStartNamedBindings() {
            for (final String expression : List.of("arr[(firstName):lastName]", "arr[COALESCE(firstName, 0):lastName]", "arr[firstName[1]:lastName]",
                    "arr['k':lastName]", "arr[\"k\":lastName]", "arr[t.[k]:lastName]", "arr[firstName[1]:lastName[rowIdx][colIdx]]",
                    "JSON_OBJECT('k':lastName)", "JSON_OBJECT(CONCAT('a','b'):lastName)", "JSON_OBJECT('k':myFn(lastName))", "JSON_OBJECT(firstName:lastName)",
                    "JSON_OBJECT(t.firstName:lastName)", "JSON_OBJECT(1:lastName)", "JSON_OBJECT($$key$$:lastName)", "json_objectagg(firstName:lastName)",
                    "JSON_OBJECT('k':JSON_OBJECT(firstName:lastName))", "JSON_OBJECT(firstName:CAST(lastName AS customType))",
                    "JSON_OBJECT('k':CAST(lastName AS customType))")) {
                final String expected = expression.replace("firstName", "first_name")
                        .replace("lastName", "last_name")
                        .replace("rowIdx", "row_idx")
                        .replace("colIdx", "col_idx");
                assertEquals(List.of(), ParsedSql.parse("SELECT " + expression + " FROM t").namedParameters(), expression);
                assertEquals(expected, SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
            }
            assertEquals("SELECT JSON_OBJECT('k':acc.last_name) AS chosen FROM account acc",
                    PSC.select("JSON_OBJECT('k':lastName) AS chosen").from(Account.class).build().query());
            assertEquals("SELECT JSON_OBJECT(acc.first_name:acc.last_name) AS chosen FROM account acc",
                    PSC.select("JSON_OBJECT(firstName:lastName) AS chosen").from(Account.class).build().query());
            assertEquals("arr[(first_name) :lastName]", QueryUtil.convertPropName("arr[(firstName) :lastName]", NamingPolicy.SNAKE_CASE));
            assertEquals("JSON_OBJECT('k' :lastName)", QueryUtil.convertPropName("JSON_OBJECT('k' :lastName)", NamingPolicy.SNAKE_CASE));
            assertEquals("JSON_OBJECT(:firstName:lastName)", QueryUtil.convertPropName("JSON_OBJECT(:firstName:lastName)", NamingPolicy.SNAKE_CASE));

            // Outside the direct argument list a colon can be a case-sensitive JSON path operator.
            for (final String path : List.of("payload[0]:lastName", "\"payload\":lastName", "f(payload):lastName", "JSON_OBJECT('k':f(payload[0]:lastName))",
                    "JSON_OBJECT('k':payload) || f(payload[0]:lastName)")) {
                assertEquals(path, QueryUtil.convertPropName(path, NamingPolicy.SNAKE_CASE), path);
            }
        }

        @Test
        void testNamesAfterABackslashEscapeClauseAreConverted() {
            assertEquals("first_name LIKE ? escape '\\' AND last_name = ?",
                    SqlExpression.of("firstName LIKE ? ESCAPE '\\' AND lastName = ?").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name LIKE ? ESCAPE'\\' AND last_name = ?",
                    QueryUtil.convertPropName("firstName LIKE ? ESCAPE'\\' AND lastName = ?", NamingPolicy.SNAKE_CASE));
            assertEquals("a = 'C:\\' AND lastName = ?", SqlExpression.of("a = 'C:\\' AND lastName = ?").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testChainedSubscriptTailKeepsCastAndQualifierContext() {
            final int[] verbatimFrom = new int[1];
            // chained-subscript tail rescan preserves dollar quotes, CAST types, no trailing space before stripped
            // comments, and qualified-part routing for ".subField".
            assertEquals("(ARRAY[first_name])['] /* c */'] || $$lastName$$", renderRaw("(ARRAY[firstName])['] /* c */'] || $$lastName$$", false, verbatimFrom));
            assertEquals("CAST((ARRAY[first_name])['] /* c */'] AS myType)", renderRaw("CAST((ARRAY[firstName])['] /* c */'] AS myType)", false, verbatimFrom));
            assertEquals("(ARRAY[first_name])['] /* c */']", renderRaw("(ARRAY[firstName])['] /* c */'] -- comment", false, verbatimFrom));

            final StringBuilder subFieldOut = new StringBuilder();
            final String subFieldExpr = "(ARRAY[firstName])['] /* c */'].subField";
            QueryUtil.appendRawExpression(subFieldOut, subFieldExpr, SqlParser.tokenizer().tokenize(subFieldExpr), SqlParser.tokenizer(), false,
                    w -> "ARRAY".equals(w) ? w : "WORD_" + w, w -> "QUAL_" + w);
            assertEquals("(ARRAY[WORD_firstName])['] /* c */'].QUAL_subField", subFieldOut.toString());
        }

        @Test
        void testCustomSeparatorRetainsItsLeadingSpaceAfterANestedBracket() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" +").build());
            for (final String gap : List.of(" + ", "  + ", "+")) {
                final String expression = "arr[['a]  as  b']" + gap + "col]";
                final StringBuilder result = new StringBuilder();
                QueryUtil.appendRawExpression(result, expression, tokenizer.tokenize(expression), tokenizer, false, String::toUpperCase, String::toUpperCase);
                assertEquals("ARR[['a]  as  b']" + gap + "COL]", result.toString());
            }
        }

        @Test
        void testAmbiguousDollarQuotesInSubscriptsPreserveTheOuterTail() {
            for (final String expression : List.of("ARRAY[$tag$']$tag$]::text", "arr[$$'$$]::int", "arr[$$'$$].field", "(ARRAY[$$'$$])",
                    "ARRAY[$$'$$] || firstName", "arr[1][$$'$$] || firstName")) {
                assertEquals(expression, SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
                final String withComment = expression + " -- tail";
                assertEquals(withComment, SqlExpression.of(withComment).toSql(NamingPolicy.SNAKE_CASE), withComment);
                assertEquals("UPDATE t SET labels = " + withComment + "\n WHERE id = ?",
                        PSC.update("t").set("labels", Filters.expr(withComment)).where(Filters.eq("id", 1)).build().query());
            }
            assertEquals("my_tags[first_name || $$'$$] || lastName", SqlExpression.of("myTags[firstName || $$'$$] || lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("ARRAY[$$plain$$] || first_name", SqlExpression.of("ARRAY[$$plain$$] || firstName").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testArrayCastTypeAndOptionalBoundsPreserveTheirSpelling() {
            final Dsl h2 = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2")).build());
            for (final String type : List.of("VARCHAR ARRAY", "VARCHAR(20) aRrAy", "CHARACTER VARYING ARRAY", "VARCHAR ARRAY[10]", "VARCHAR ARRAY [10]")) {
                for (final String expression : List.of("CAST(ARRAY[firstName] AS " + type + ")", "((CAST(ARRAY[firstName] AS " + type + ")))",
                        "(ARRAY[firstName]::" + type + ")", "(ARRAY[firstName] :: " + type + ")")) {
                    final String expected = expression.replace("firstName", "acc.first_name");
                    assertEquals("SELECT " + expected + "[acc.id] AS chosen FROM account acc",
                            h2.select(expression + "[id] AS chosen").from(Account.class).build().query(), expression);
                }
            }
            for (final String expression : List.of("CAST(firstName AS VARCHAR ARRAY) [ResultAlias]", "CAST(firstName AS [ARRAY])[ResultAlias]",
                    "ARRAY_LENGTH(CAST(firstName AS VARCHAR ARRAY))[ResultAlias]", "CAST(firstName AS [MyType])[ResultAlias]")) {
                assertEquals(expression.replace("firstName", "first_name"), SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
            }
        }

        @Test
        void testArrayConstructorConvertsNestedRowsWithoutChangingQuotedNames() {
            for (final String expression : List.of("ARRAY[[firstName, lastName], [lastName, firstName]]", "aRrAy[[[firstName]], [[lastName]]][rowIdx]",
                    "ARRAY[ [firstName, 'a]  as  b'],  [lastName, '#'] ]", "ARRAY[[COALESCE(firstName, :defaultName), lastName]]")) {
                final String expected = expression.replace("firstName", "first_name").replace("lastName", "last_name").replace("rowIdx", "row_idx");
                assertEquals(expected, renderRaw(expression, false, new int[1]), expression);
            }

            final String item = "ARRAY[[firstName, lastName], [lastName, firstName]] AS names";
            assertEquals("SELECT ARRAY[[acc.first_name, acc.last_name], [acc.last_name, acc.first_name]] AS names FROM account acc",
                    PSC.select(item).from(Account.class).build().query());
            assertEquals("my_array[[firstName]] + [lastName]", renderRaw("myArray[[firstName]] + [lastName]", false, new int[1]));
            final String deep = "ARRAY" + "[".repeat(1000) + "firstName" + "]".repeat(1000);
            assertEquals(deep, renderRaw(deep, false, new int[1]));
        }

        @Test
        void testArrayConstructorWithCommentsPreservesEveryRow() {
            for (final String expression : List.of("ARRAY[[firstName], /* row */ [lastName]]", "ARRAY[[firstName], [lastName /* note */]]",
                    "ARRAY[[firstName], [lastName, #id]]", "ARRAY[[firstName], [lastName -- note\n]]")) {
                assertEquals(expression + "[row_idx]", renderRaw(expression + "[rowIdx]", false, new int[1]), expression);
            }
        }

        @Test
        void testArrayDollarQuotedBracketsPreserveTextAndTrailingComments() {
            for (final String literal : List.of("$$a]  as  b$$", "$txt$a]  as  b$txt$", "$$x]]\u3000 lastName$$")) {
                final String expression = "ARRAY[[" + literal + ", firstName], [" + literal + ", lastName]]";
                assertEquals("SELECT ARRAY[[" + literal + ", acc.first_name], [" + literal + ", acc.last_name]] AS names FROM account acc",
                        PSC.select(expression + " AS names").from(Account.class).build().query(), expression);
            }
            assertEquals("ARRAY[[first_name, $$a[$$], [last_name, $$b[$$]]",
                    SqlExpression.of("ARRAY[[firstName, $$a[$$], [lastName, $$b[$$]]").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name || $$x$$ || my_tags[$$']$$] -- tail",
                    SqlExpression.of("firstName || $$x$$ || myTags[$$']$$] -- tail").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("UPDATE t SET labels = ARRAY[$tag$']$tag$] -- tail\n WHERE id = ?",
                    PSC.update("t").set("labels", Filters.expr("ARRAY[$tag$']$tag$] -- tail")).where(Filters.eq("id", 1)).build().query());
        }

        @Test
        void testArrayRowsSeparatedByExpressionsKeepTheirIndividualMappings() {
            for (final String expression : List.of("ARRAY[[firstName], ARRAY[lastName], [firstName]]", "ARRAY[ARRAY[firstName], [lastName], ARRAY[firstName]]",
                    "ARRAY[[firstName]::text[], [lastName]::text[]]", "ARRAY[ [firstName] ,  ARRAY[COALESCE(lastName, '], comma')],  [firstName] ]",
                    "ARRAY[ARRAY[firstName], COALESCE(tags, [QuotedName]), [lastName]]")) {
                final String expected = expression.replace("firstName", "first_name").replace("lastName", "last_name");
                assertEquals(expected, SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
            }

            assertEquals("SELECT ARRAY[[acc.first_name], ARRAY[acc.last_name]] AS names FROM account acc",
                    PSC.select("ARRAY[[firstName], ARRAY[lastName]] AS names").from(Account.class).build().query());
        }

        @Test
        void testChainedSubscriptsAfterNumericLowerBoundSlice() {
            final int[] verbatimFrom = new int[1];
            assertEquals("arr[1:matrix[row_idx][col_idx]]", renderRaw("arr[1:matrix[rowIdx][colIdx]]", false, verbatimFrom));
            assertEquals("arr[1:matrix[row_idx][col_idx][depth_idx]]", renderRaw("arr[1:matrix[rowIdx][colIdx][depthIdx]]", false, verbatimFrom));
            assertEquals("arr[1:t.[colName]]", renderRaw("arr[1:t.[colName]]", false, verbatimFrom));
            assertEquals("arr[1:tag_count]", renderRaw("arr[1:tagCount]", false, verbatimFrom));
        }

        @Test
        void testClosedBindingMarkerDoesNotStopConversionOfASubscript() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;
            assertEquals("tag_name = ANY(ARRAY[#{first}, last_name])", SqlExpression.of("tagName = ANY(ARRAY[#{first}, lastName])").toSql(snake));
            assertEquals("score_list[#{idx, jdbcType=INTEGER} + start_offset]",
                    SqlExpression.of("scoreList[#{idx, jdbcType=INTEGER} + startOffset]").toSql(snake));
            assertEquals("ARRAY[[#{x}, a_b], [c_d, 1]]", SqlExpression.of("ARRAY[[#{x}, aB], [cD, 1]]").toSql(snake));
            assertEquals("arr[#{m['a]b']} + a_b]", SqlExpression.of("arr[#{m['a]b']} + aB]").toSql(snake));

            // A '#' that can start a comment still keeps the interior as written.
            for (final String expr : List.of("arr[aB #{x--y}]", "arr[aB # cD]", "arr[##{x} + aB]", "arr[#{x + aB]", "arr[#{} + aB]")) {
                assertEquals(expr, SqlExpression.of(expr).toSql(snake));
            }
        }

        @Test
        void testDollarQuotesInSubscriptCommentsDoNotStopOuterConversion() {
            for (final String comment : List.of("/* $$'$$ */", "/* outer /* $tag$']$tag$ */ inner */", "-- $$'$$\n", "-- $$'$$\r\n")) {
                final String subscript = "arr[" + comment + " firstName]";
                assertEquals(subscript + " || last_name", SqlExpression.of(subscript + " || lastName").toSql(NamingPolicy.SNAKE_CASE));
            }
            final String ambiguous = "arr[/* $$'$$ */ $$'$$] || lastName";
            assertEquals(ambiguous, SqlExpression.of(ambiguous).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testGluedColonScannerSkipsQuotedMarkersAndNestedSubscripts() throws Exception {
            final var scan = QueryUtil.class.getDeclaredMethod("containsGluedColon", String.class, int.class);
            scan.setAccessible(true);
            for (final String token : List.of("name'ignored:colon'", "name#{missing:brace", "array[lo:hi]", "array[nested[lo:hi]]")) {
                assertEquals(false, scan.invoke(null, token, 0), token);
            }
            assertEquals(true, scan.invoke(null, "array[lo:hi]::int", 0));
            assertEquals(true, scan.invoke(null, "name#{ignored:colon}:upper", 0));
        }

        @Test
        void testIndependentSubscriptsDoNotConsumeNestingDepth() {
            final String item = "(ARRAY[firstValue])[length(']')] + ";
            final String rendered = "(ARRAY[first_value])[length(']')] + ";
            // The ninth sibling used to exhaust the depth budget. A full suffix scan per sibling is also prohibitive.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final int count : List.of(8, 9, 10_000)) {
                    assertEquals(rendered.repeat(count) + "other_value", renderRaw(item.repeat(count) + "otherValue", false, new int[1]));
                }
            });
            assertEquals("(ARRAY[first_value])[length(']')][length(']')] + last_value",
                    renderRaw("(ARRAY[firstValue])[length(']')][length(']')] + lastValue", false, new int[1]));
            assertEquals("SUM(first_value)[Bob's total] + last_value", renderRaw("SUM(firstValue)[Bob's total] + lastValue", false, new int[1]));
            assertEquals("SUM(ARRAY[first_value])[Bob's total] + last_value", renderRaw("SUM(ARRAY[firstValue])[Bob's total] + lastValue", false, new int[1]));
            assertEquals("((first_value::text[]))[length(']')] + last_value", renderRaw("((firstValue::text[]))[length(']')] + lastValue", false, new int[1]));
        }

        @Test
        void testMixedTypedAndAlternativeLiteralsRespectEachQuoteConvention() {
            for (final int count : List.of(1, 128)) {
                final String prefix = "arr[" + "q'ordinary', ".repeat(count) + "q'[it\\'s]', ";
                final int[] verbatimFrom = new int[1];
                assertEquals(prefix + "first_name] + last_name", renderRaw(prefix + "firstName] + lastName", false, verbatimFrom));
                assertEquals(-1, verbatimFrom[0]);
            }

            // An unclosed punctuation delimiter still permits the conservative ordinary-string check.
            final String ambiguous = "q'[can\\'t close";
            final int[] verbatimFrom = new int[1];
            assertEquals(ambiguous, renderRaw(ambiguous, false, verbatimFrom));
            assertEquals(0, verbatimFrom[0]);
        }

        @Test
        void testNestedArrayGroupsMapIndexesWithoutLeakingThroughScalarCalls() {
            for (final String expression : List.of("((ARRAY[firstName]))[rowIndex]", "( ( ARRAY[firstName] ) )[rowIndex]", "((firstName::text[]))[rowIndex]",
                    "((firstName::public . varchar(32)[]))[rowIndex]", "((CAST(firstName AS text[])))[rowIndex]",
                    "COALESCE((ARRAY[firstName]), (ARRAY[firstName]))[rowIndex]", "IFNULL(NULL, (ARRAY[firstName]))[rowIndex]",
                    "GREATEST((ARRAY[firstName]), (ARRAY[firstName]))[rowIndex]", "ARRAY_CAT((ARRAY[firstName]), (ARRAY[firstName]))[rowIndex]",
                    "JSON_OBJECT('k':((ARRAY[firstName]))[rowIndex])", "CARDINALITY(ARRAY[firstName])[ResultAlias]",
                    "ARRAY_LENGTH(firstName::text[])[ResultAlias]", "TO_JSON(ARRAY[firstName])[ResultAlias]", "SUM(ARRAY[firstName])[ResultAlias]",
                    "ARRAY_LENGTH(firstName::varchar(10)[])[ResultAlias]", "COALESCE(NULL, ARRAY[firstName])[rowIndex]",
                    "CAST(firstName AS varchar(10)[])[rowIndex]", "ARRAY_CAT(ARRAY[firstName], ARRAY[firstName])[rowIndex]",
                    "ARRAY_LENGTH((ARRAY[firstName]))[ResultAlias]", "ARRAY_LENGTH(CAST(firstName AS text[]))[ResultAlias]",
                    "((ARRAY[firstName])) [ResultAlias]", "SUM((firstName))[ResultAlias]")) {
                final String expected = expression.replace("firstName", "first_name").replace("rowIndex", "row_index");
                assertEquals(expected, SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
            }
            assertEquals("SELECT ((ARRAY[acc.first_name]))[acc.id] AS chosen FROM account acc",
                    PSC.select("((ARRAY[firstName]))[id] AS chosen").from(Account.class).build().query());
            assertEquals("(((ARRAY[first_name] /* one */) /* two */))[row_index]",
                    renderRaw("-- Keep comments\n(((ARRAY[firstName] /* one */) /* two */))[rowIndex]", false, new int[1]));
            assertEquals("((ARRAY[first_name]))/* gap */[ResultAlias]",
                    renderRaw("-- Keep comments\n((ARRAY[firstName]))/* gap */[ResultAlias]", false, new int[1]));

            final String grouped = "(".repeat(4096) + "ARRAY[firstName]" + ")".repeat(4096);
            assertEquals(grouped.replace("firstName", "first_name") + "[row_index]", SqlExpression.of(grouped + "[rowIndex]").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testNestedBracketsKeepAdjacentColumnMappings() {
            final int[] verbatimFrom = new int[1];
            for (final String expression : List.of("myArray[['a]  as  b'] + firstName]", "myArray[firstName + ['a]  as  b']]",
                    "myArray[1][['a]  as  b'] + firstName + ['x]  as  y']][colName]", "myArray[otherArray[['a]  as  b']][colName] + firstName]",
                    "ARRAY[['a]  as  b', 'x]  as  y'], ['c]  as  d', 'e']]")) {
                final String expected = expression.replace("myArray", "my_array")
                        .replace("firstName", "first_name")
                        .replace("colName", "col_name")
                        .replace("otherArray", "other_array");
                assertEquals(expected, renderRaw(expression, false, verbatimFrom), expression);
                assertEquals(-1, verbatimFrom[0], expression);
            }
        }

        @Test
        void testOracleAlternativeQuotesKeepLiteralAndFollowingColumn() {
            final Dsl oracle = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("Oracle")).build());
            for (final String literal : List.of("q'[it's ]  as  b]'", "NQ'!don't ]  as  b!'", "Q'{isn't /* a comment */ ]  as  b}'", "q'[it's \u3000  as  b]'",
                    "q'!it\\'s ]  as  b!'")) {
                for (final String expression : List.of("arr[" + literal + " || firstName]", "arr[1][" + literal + " || firstName]",
                        "arr[1][[" + literal + "] || firstName]")) {
                    final String expected = expression.replace("firstName", "first_name");
                    assertEquals(expected, renderRaw(expression, false, new int[1]), expression);
                    for (final Dsl dsl : List.of(PSC, oracle)) {
                        assertEquals("SELECT " + expected + " AS outputAlias FROM t", dsl.select(expression + " AS outputAlias").from("t").build().query(),
                                expression);
                    }
                }
            }
        }

        @Test
        void testParenthesizedArraysMapIndexesWithoutChangingBracketedAliases() {
            assertEquals("SELECT (ARRAY[[acc.first_name], [acc.last_name]])[acc.id][col_index] AS chosen FROM account acc",
                    PSC.select("(ARRAY[[firstName], [lastName]])[id][colIndex] AS chosen").from(Account.class).build().query());
            for (final String type : List.of("text[]", "varchar(10)[]", "numeric(10, 2)[]", "public . myType[]", "\"Schema\".myType[]",
                    "public . varchar(32)[]", " \"Schema\".\"myType\"[]")) {
                assertEquals("SELECT (acc.first_name::" + type + ")[acc.id] AS chosen FROM account acc",
                        PSC.select("(firstName::" + type + ")[id] AS chosen").from(Account.class).build().query());
            }
            for (final String expression : List.of("(ARRAY[firstName]::text[])[rowIndex]", "CAST(ARRAY[firstName] AS text[])[rowIndex]",
                    "(firstName::text[])[rowIndex]", "(firstName::varchar(10)[])[rowIndex]", "(firstName::numeric(10, 2)[])[rowIndex]",
                    "ARRAY[[t.myTags[rowIndex]], [\"T\".myTags[firstName:lastName]]]", "CAST(firstName AS [CustomType])[ResultAlias]",
                    "SUM(firstName)[ResultAlias]", "(ARRAY[firstName]) [ResultAlias]")) {
                final String expected = expression.replace("firstName", "first_name")
                        .replace("lastName", "last_name")
                        .replace("myTags", "my_tags")
                        .replace("rowIndex", "row_index");
                assertEquals(expected, SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
            }
        }

        @Test
        void testParenthesizedSubscriptPreservesDialectAndCommentTokens() {
            final Dsl postgres = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build());
            final Dsl mysql = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
            final String item = "(ARRAY[firstValue])[length(']')]";
            final String prefix = "SELECT id FROM t WHERE (ARRAY[first_value])[length(']')]";
            assertEquals(prefix + " # mask_value = 0 AND active = true",
                    postgres.select("id").from("t").where(item + " # maskValue = 0 AND active = true").build().query());
            assertEquals(prefix + " # 1 = ? AND active = ?", postgres.select("id").from("t").where(item + " # 1 = ? AND active = ?").build().query());
            assertEquals("SELECT id FROM t WHERE CAST((ARRAY[first_value])[length(']')] AS myType) # mask_value = 0",
                    postgres.select("id").from("t").where("CAST(" + item + " AS myType) # maskValue = 0").build().query());
            for (final String comment : List.of("/* outer /* nested */ end */", "/*+ HINT */", "/*!50000 + 1 */")) {
                assertEquals(prefix + " " + comment + " + other_value = 0",
                        postgres.select("id").from("t").where(item + " " + comment + " + otherValue = 0").build().query());
            }
            assertEquals(prefix + " + other_value # note\n = 0", mysql.select("id").from("t").where(item + " + otherValue # note\n = 0").build().query());
        }

        @Test
        void testQuotedSubscriptTextDoesNotStopColumnConversion() {
            for (final String quoted : List.of("'a[$$''$$]'", "'x[$$\"$$]'", "\"a[$$'$$]\"", "`a[$$'$$]`", "E'a[$$''$$]'", "q'{a[$$''$$]}'", "q'[a[$$''$$]]'",
                    "'prefix''a[$$''$$]'", "\"prefix\"\"a[$$'$$]\"")) {
                final String expression = quoted + " || lastName";
                assertEquals(quoted + " || last_name", SqlExpression.of(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
                assertEquals("SELECT " + quoted + " || acc.last_name AS label FROM account acc",
                        PSC.select(expression + " AS label").from(Account.class).build().query(), expression);
            }
        }

        @Test
        void testSubscriptCommentGuardPreservesQuotedAndBracketedText() throws Exception {
            final var contains = QueryUtil.class.getDeclaredMethod("containsUnquotedCommentOrHash", String.class, boolean.class, boolean.class);
            contains.setAccessible(true);
            assertEquals(true, contains.invoke(null, "[name'#']", false, true));
            assertEquals(false, contains.invoke(null, "'#' / -", false, true));
            assertEquals(true, contains.invoke(null, "'#' + #", false, true));
            assertEquals(false, contains.invoke(null, "[firstName, '#'], [lastName]", true, true));
            assertEquals(true, contains.invoke(null, "[firstName, '#'], /* gap */ [lastName]", true, true));
            final var ends = QueryUtil.class.getDeclaredMethod("endsWithDelimiter", String.class);
            ends.setAccessible(true);
            assertEquals(false, ends.invoke(null, ""));
            assertEquals(false, ends.invoke(null, "'"));
            assertEquals(false, ends.invoke(null, "name"));
            assertEquals(true, ends.invoke(null, "`name`"));
        }

        @Test
        void testSubscriptInteriorTreatsAnUngluedBracketAsQuoted() {
            assertEquals("TAGS[[#]]", renderUpper("tags[[#]]"));
            assertEquals("TAGS[a [#]]", renderUpper("tags[a [#]]"));
            assertEquals("TAGS[a[#]]", renderUpper("tags[a[#]]"));
        }

        @Test
        void testSubscriptRenderingPreservesCommentAndQuotedContents() {
            final int[] verbatimFrom = new int[1];
            for (final String interior : List.of("'a''b\\c'", "/* \\ ignored */ firstName", "-- \\ ignored\n firstName", "/* \\ unclosed", "$$firstName$$",
                    "$$firstName")) {
                final String expression = "myTags[" + interior + "]";
                assertEquals("my_tags[" + interior + "]", renderRaw(expression, false, verbatimFrom), expression);
            }
        }

        @Test
        void testSubscriptsPreserveAdjacentAndUnclosedDollarQuotes() throws Exception {
            // adjacent and unterminated dollar quotes inside subscripts.
            final int[] verbatimFrom = new int[1];
            assertEquals("my_tags[$$a$$$$'$$]", renderRaw("myTags[$$a$$$$'$$]", false, verbatimFrom));
            assertEquals("my_tags[$$a$$$$#b$$]", renderRaw("myTags[$$a$$$$#b$$]", false, verbatimFrom));
            assertEquals("my_tags[$$unclosed]", renderRaw("myTags[$$unclosed]", false, verbatimFrom));
            final var containsCommentOrHash = QueryUtil.class.getDeclaredMethod("containsUnquotedCommentOrHash", String.class, boolean.class, boolean.class);
            containsCommentOrHash.setAccessible(true);
            assertEquals(false, containsCommentOrHash.invoke(null, "myTags[$$a$$$$#b$$]", false, true));
        }

        @Test
        void testCastTypeModifiersAndSubscriptsDistinguishAliasesFromIndexes() {
            assertEquals("(scores:: numeric (10, 2)[])[my_index]", QueryUtil.convertPropName("(scores:: numeric (10, 2)[])[myIndex]", NamingPolicy.SNAKE_CASE));
            assertEquals("(scores:: myType[])[my_index]", QueryUtil.convertPropName("(scores:: myType[])[myIndex]", NamingPolicy.SNAKE_CASE));
            assertEquals("(foo(bar)[])[MyAlias]", QueryUtil.convertPropName("(foo(bar)[])[MyAlias]", NamingPolicy.SNAKE_CASE));
            assertEquals("\"Column\"x + first_name", QueryUtil.convertPropName("\"Column\"x + firstName", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testMisalignedDollarQuotedSubscriptIsCopiedVerbatim() {
            final String source = "items[$$a'b$$]";
            final StringBuilder rendered = new StringBuilder();
            // If custom tokens cannot be located, converting only a guessed prefix could corrupt the literal.
            final int start = QueryUtil.appendRawExpression(rendered, source, List.of("other[$$a'b$$]"), SqlParser.tokenizer(), false, word -> "converted",
                    word -> "converted");
            assertEquals(0, start);
            assertEquals(source, rendered.toString());
        }

        @Test
        void testUnclosedChainedSubscriptsArrayConstructorsAndNestedBracketGroups() {
            // Unclosed '[' after a glued subscript or standalone ARRAY falls back to appending the raw token.
            assertEquals("matrix[row_idx][colIdx", QueryUtil.convertPropName("matrix[rowIdx][colIdx", NamingPolicy.SNAKE_CASE));
            assertEquals("array [firstName", QueryUtil.convertPropName("ARRAY [firstName", NamingPolicy.SNAKE_CASE));

            // Array-preserving parenthesized groups and cast array types chain into trailing subscripts.
            assertEquals("(ARRAY[first_name])[row_idx]", QueryUtil.convertPropName("(ARRAY[firstName])[rowIdx]", NamingPolicy.SNAKE_CASE));
            assertEquals("(array [first_name])[row_idx]", QueryUtil.convertPropName("(ARRAY [firstName])[rowIdx]", NamingPolicy.SNAKE_CASE));
            assertEquals("(COALESCE(ARRAY[first_name]))[row_idx]", QueryUtil.convertPropName("(COALESCE(ARRAY[firstName]))[rowIdx]", NamingPolicy.SNAKE_CASE));
            assertEquals("(x::int ARRAY)[row_idx]", QueryUtil.convertPropName("(x::int ARRAY)[rowIdx]", NamingPolicy.SNAKE_CASE));
            assertEquals("(x::int ARRAY [10])[row_idx]", QueryUtil.convertPropName("(x::int ARRAY [10])[rowIdx]", NamingPolicy.SNAKE_CASE));
            assertEquals("(CAST(first_name AS int[]))[row_idx]", QueryUtil.convertPropName("(CAST(firstName AS int[]))[rowIdx]", NamingPolicy.SNAKE_CASE));

            // Compact JSON_OBJECT values, slices, nested ARRAY rows, and nested bracket groups with each delimiter kind.
            assertEquals("JSON_OBJECT($$key$$:first_name, k:ARRAY[last_name], k2:N'abc')",
                    QueryUtil.convertPropName("JSON_OBJECT($$key$$:firstName, k:ARRAY[lastName], k2:N'abc')", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[a[0]:first_name]", QueryUtil.convertPropName("arr[a[0]:firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[2:first_name]", QueryUtil.convertPropName("arr[2:firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[2::int]", QueryUtil.convertPropName("arr[2::int]", NamingPolicy.SNAKE_CASE));
            assertEquals("ARRAY[[first_name, last_name], $$a$$$$b$$, 'x']",
                    QueryUtil.convertPropName("ARRAY[[firstName, lastName], $$a$$$$b$$, 'x']", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[['a]b'] + first_name]", QueryUtil.convertPropName("arr[['a]b'] + firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[[\"a]b\"] + first_name]", QueryUtil.convertPropName("arr[[\"a]b\"] + firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[[`a]b`] + first_name]", QueryUtil.convertPropName("arr[[`a]b`] + firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[[$$a]b$$] + first_name]", QueryUtil.convertPropName("arr[[$$a]b$$] + firstName]", NamingPolicy.SNAKE_CASE));

            // Comment-like or blank MyBatis markers inside subscripts keep the interior verbatim.
            for (final String marker : List.of("#{ }", "#{a#b}", "#{a--b}", "#{a/*b}")) {
                final String expr = "arr[" + marker + " + firstName]";
                assertEquals(expr, QueryUtil.convertPropName(expr, NamingPolicy.SNAKE_CASE), expr);
            }

            // Chained subscript with dollar-quoted delimiters goes verbatim from the subscript end; clean dollar quotes keep converting.
            final int[] verbatimFrom = new int[1];
            assertEquals("arr[0][$$a'b$$] + lastName", renderRaw("arr[0][$$a'b$$] + lastName", false, verbatimFrom));
            assertTrue(verbatimFrom[0] > 0);
            assertEquals("arr[$$ab$$$$cd$$] + last_name", renderRaw("arr[$$ab$$$$cd$$] + lastName", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);
            for (final String delimiter : List.of("'", "\"", "`", "[", "#", "--", "/*")) {
                final String expr = "arr[$$" + delimiter + "$$] + lastName";
                assertEquals(expr, renderRaw(expr, false, verbatimFrom), delimiter);
                assertTrue(verbatimFrom[0] > 0, delimiter);
            }

            // Dollar-quote subscript edge branches: chained after ')', dollar before '[', comment/quote tokens with '[', '/' & '-' in $$, MySQL dollarQuotes=false.
            assertEquals("(arr)[$$a'b$$] + lastName", renderRaw("(arr)[$$a'b$$] + lastName", false, verbatimFrom));
            assertTrue(verbatimFrom[0] > 0);
            assertEquals("$$a$$arr[$$b'c$$] + lastName", renderRaw("$$a$$arr[$$b'c$$] + lastName", false, verbatimFrom));
            assertTrue(verbatimFrom[0] > 0);
            assertEquals("a$b[0] + last_name", renderRaw("a$b[0] + lastName", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);
            assertEquals("/*+ a[$] */ + first_name", QueryUtil.convertPropName("/*+ a[$] */ + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("+ first_name", QueryUtil.convertPropName("--a[$]\n + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("E'x a[$]' + \"x a[$]\" + `x a[$]` + first_name",
                    QueryUtil.convertPropName("E'x a[$]' + \"x a[$]\" + `x a[$]` + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[$$a/b$$] + arr[$$a-b$$] + last_name", renderRaw("arr[$$a/b$$] + arr[$$a-b$$] + lastName", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);

            // Subscript region scanning, clean markers inside subscripts, MySQL dollar-quote disablement, glued casts, function colons, and marker prefix guards.
            assertEquals("arr[#{a} + first_name]", QueryUtil.convertPropName("arr[#{a} + firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[['a]b'] ]", QueryUtil.convertPropName("arr[['a]b']   ]", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[[a] + first_name]", QueryUtil.convertPropName("arr[[a] + firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("ARRAY[[first_name], $1 + last_name]", QueryUtil.convertPropName("ARRAY[[firstName], $1 + lastName]", NamingPolicy.SNAKE_CASE));
            assertEquals("ARRAY[first_name[0], [last_name]]", QueryUtil.convertPropName("ARRAY[firstName[0], [lastName]]", NamingPolicy.SNAKE_CASE));
            assertEquals("ARRAY[[first_name], $$a$$]", renderRaw("ARRAY[[firstName], $$a$$]", true, verbatimFrom));
            assertEquals("arr[[$$a]b$$] + 'q' + first_name]", renderRaw("arr[[$$a]b$$] + 'q' + firstName]", true, verbatimFrom));
            assertEquals("arr[/* unclosed $] + lastName", renderRaw("arr[/* unclosed $] + lastName", false, verbatimFrom));
            assertEquals("arr[/* closed */ $] + last_name", renderRaw("arr[/* closed */ $] + lastName", false, verbatimFrom));
            assertEquals("arr[-- line\n $] + last_name", renderRaw("arr[-- line\n $] + lastName", false, verbatimFrom));
            assertEquals("(ARRAY[a])[0] + ARRAY[x", QueryUtil.convertPropName("(ARRAY[a])[0] + ARRAY[x", NamingPolicy.SNAKE_CASE));
            assertEquals("(ARRAY[a])[0] + (array [firstName)", QueryUtil.convertPropName("(ARRAY[a])[0] + (ARRAY [firstName)", NamingPolicy.SNAKE_CASE));
            assertEquals("(ARRAY[a])[0] + (x::int ARRAY [10)", QueryUtil.convertPropName("(ARRAY[a])[0] + (x::int ARRAY [10)", NamingPolicy.SNAKE_CASE));

            assertEquals("first_name#x::int", QueryUtil.convertPropName("firstName#x::int", NamingPolicy.SNAKE_CASE));
            assertEquals("first_name$x::int + second_name:a::int", QueryUtil.convertPropName("firstName$x::int + secondName:a::int", NamingPolicy.SNAKE_CASE));
            assertEquals("firstName'a'::int + secondName\"a\"::int + thirdName`a`::int",
                    QueryUtil.convertPropName("firstName'a'::int + secondName\"a\"::int + thirdName`a`::int", NamingPolicy.SNAKE_CASE));
            assertEquals("fn#{a}'b'(first_name) + fn#{a}\"b\"(first_name) + fn#{a}`b`(first_name)",
                    QueryUtil.convertPropName("fn#{a}'b'(firstName) + fn#{a}\"b\"(firstName) + fn#{a}`b`(firstName)", NamingPolicy.SNAKE_CASE));
            assertEquals("fn#{a}(first_name) + fn${a}(first_name) + fn#{unclosed(first_name)",
                    QueryUtil.convertPropName("fn#{a}(firstName) + fn${a}(firstName) + fn#{unclosed(firstName)", NamingPolicy.SNAKE_CASE));
            assertEquals("JSON_OBJECT($1:firstName, k:1, k2:, a#{b}:first_name, k3:_latin1\"a\", k4:x`b`, k5:foo[first_name])", QueryUtil.convertPropName(
                    "JSON_OBJECT($1:firstName, k:1, k2:, a#{b}:firstName, k3:_latin1\"a\", k4:x`b`, k5:foo[firstName])", NamingPolicy.SNAKE_CASE));
            assertEquals("arr[2:1] + arr[2:]", QueryUtil.convertPropName("arr[2:1] + arr[2:]", NamingPolicy.SNAKE_CASE));
            assertEquals("log_${m}.array[first_name]", QueryUtil.convertPropName("log_${m}.ARRAY[firstName]", NamingPolicy.SNAKE_CASE));
            assertEquals("'a{b}' + \"a{b}\" + `a{b}` + [a{b}] + /*+ a{b} */ + + $$a{b}$$ + $1{b + first_name", QueryUtil
                    .convertPropName("'a{b}' + \"a{b}\" + `a{b}` + [a{b}] + /*+ a{b} */ + --a{b}\n + $$a{b}$$ + $1{b + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("#{map[\"a}b\"]} + #{map[`a}b`]} + first_name",
                    QueryUtil.convertPropName("#{map[\"a}b\"]} + #{map[`a}b`]} + firstName", NamingPolicy.SNAKE_CASE));
            assertEquals("#{a 'x}' \"x}\" `x}` [x}] /*+ x} */ $$x}$$ b} + first_name",
                    QueryUtil.convertPropName("#{a 'x}' \"x}\" `x}` [x}] /*+ x} */ --x}\n $$x}$$ b} + firstName", NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class TableMetadata {
        @Test
        void testQuotedColumnDotsDoNotSuppressTableAliases() {
            final ImmutableMap<String, QueryUtil.ColumnInfo> map = QueryUtil.propToColumnInfoMap(QuotedColumnNames.class, NamingPolicy.SNAKE_CASE);

            for (final String propName : List.of("doubleQuoted", "backtickQuoted", "bracketQuoted", "escapedQuote", "escapedBracket")) {
                final QueryUtil.ColumnInfo column = map.get(propName);
                assertTrue(column.isUnqualified(), propName);
                assertEquals(column, map.get(column.columnName()));
                final Selection selection = Selection.builder(QuotedColumnNames.class).tableAlias("q").includedPropNames(List.of(propName)).build();
                assertEquals("SELECT q." + column.columnName() + " AS \"" + propName + "\" FROM quoted_columns q", PSC.selectFrom(selection).build().query());
            }

            assertFalse(map.get("qualified").isUnqualified());
            final Selection qualified = Selection.builder(QuotedColumnNames.class).tableAlias("q").includedPropNames(List.of("qualified")).build();
            assertEquals("SELECT source.\"qualified.dot\" AS \"qualified\" FROM quoted_columns q", PSC.selectFrom(qualified).build().query());
        }

        @Test
        void testGetTableAlias() {
            assertEquals("acc", QueryUtil.tableAlias(Account.class));
            for (final String name : List.of("[team]", "\"my team\"", "`my team`", "'my team'")) {
                assertEquals(name, QueryUtil.tableQualifier("AS" + name));
                assertEquals(name, QueryUtil.tableQualifier("as  " + name));
            }

            // Normalizing Unicode spaces must not erase a line break before the builder can reject it.
            final SqlBuilder query = PSC.select("id");
            assertThrows(IllegalArgumentException.class, () -> query.from(BrokenAliasEntity.class));
            assertEquals("SELECT id FROM t", query.from("t").build().query());
        }

        @Test
        void testGetTableAlias_NullCheck() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.tableAlias(null);
            });
        }

        @Test
        void testGetTableAliasRejectsIncompleteOrMultilineDeclarations() {
            for (final Class<?> type : List.of(BrokenAliasEntity.class, PaddedLineBreakAlias.class, MissingAliasIdentifier.class)) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.tableAlias(type));
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.tableNameAndAlias(type));
                assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(type));
                final SqlBuilder builder = PSC.select("id").from("t");
                assertThrows(IllegalArgumentException.class, () -> builder.join(type));
                assertEquals("SELECT id FROM t", builder.build().query());
            }
        }

        @Test
        void testTableAliasAndNameIgnoreNbspOnlyAlias() {
            assertEquals("", QueryUtil.tableAlias(NbspAliasBean.class));
            assertEquals("nbsp_tbl", QueryUtil.tableNameAndAlias(NbspAliasBean.class));
            assertEquals("SELECT id FROM nbsp_tbl WHERE id = 1",
                    Filters.subQuery(NbspAliasBean.class, List.of("id"), Filters.expr("id = 1")).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testTableAliasOmitsTableAndIndexHints() {
            assertEquals("a", QueryUtil.tableAlias(IndexHintAliasEntity.class));
            assertEquals("a", QueryUtil.tableAlias(TableHintAliasEntity.class));
            assertEquals("\"a b\"", QueryUtil.tableAlias(QuotedTableHintAliasEntity.class));
            // The declaration, hints included, is still rendered after the table name.
            assertEquals("profile a USE INDEX (i)", QueryUtil.tableNameAndAlias(IndexHintAliasEntity.class));
        }

        @Test
        void testGetTableNameAndAlias() {
            String tableName = QueryUtil.tableNameAndAlias(Account.class);
            assertNotNull(tableName);
        }

        @Test
        void testGetTableNameAndAlias_AliaslessAnnotation() {
            String tableName = QueryUtil.tableNameAndAlias(QueryUtilTest.AliaslessEntity.class, null);

            assertEquals("aliasless_table", tableName);
        }

        @Test
        void testGetTableNameAndAlias_BlankAliasIsIgnored() {
            // A whitespace-only @Table alias means "no alias", as in the FROM clause the builders render.
            assertEquals("blank_alias_table", QueryUtil.tableNameAndAlias(BlankAliasEntity.class));
            assertEquals("blank_alias_table", QueryUtil.tableNameAndAlias(BlankAliasEntity.class, NamingPolicy.SNAKE_CASE));
            assertEquals("", QueryUtil.tableAlias(BlankAliasEntity.class));
        }

        @Test
        void testGetTableNameAndAlias_MatchesBuilderResolverForEveryNamingPolicy() {
            // Regression: the class-name-derived branch applied NamingPolicy.convert() directly, while the
            // builders go through SqlBuilder.getTableName(), which keeps the simple class name untouched for
            // KEBAB_CASE / UPPER_CAMEL_CASE -- so the helper rendered "alias-only-entity ao" where the
            // FROM clause said "AliasOnlyEntity ao".
            for (final NamingPolicy np : NamingPolicy.values()) {
                assertEquals(AbstractQueryBuilder.getTableName(AliasOnlyEntity.class, np) + " ao", QueryUtil.tableNameAndAlias(AliasOnlyEntity.class, np),
                        np.name());
                assertEquals(AbstractQueryBuilder.getTableName(Account.class, np) + " " + AbstractQueryBuilder.tableAlias(Account.class),
                        QueryUtil.tableNameAndAlias(Account.class, np), np.name());
            }

            assertEquals("AliasOnlyEntity ao", QueryUtil.tableNameAndAlias(AliasOnlyEntity.class, NamingPolicy.KEBAB_CASE));
            assertEquals("alias_only_entity ao", QueryUtil.tableNameAndAlias(AliasOnlyEntity.class, NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "tableNameAndAlias({0})")
        @EnumSource(value = NamingPolicy.class, names = { "NO_CHANGE", "SCREAMING_SNAKE_CASE", "SNAKE_CASE" })
        void testGetTableNameAndAliasWithNamingPolicyReturnsNonNull(final NamingPolicy policy) {
            final String tableName = QueryUtil.tableNameAndAlias(Account.class, policy);
            assertNotNull(tableName);
        }

        @Test
        void testGetTableNameAndAlias_NullCheck() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.tableNameAndAlias(null);
            });
        }

        @Test
        void testGetTableNameAndAlias_NullCheckWithPolicy() {
            assertThrows(IllegalArgumentException.class, () -> {
                QueryUtil.tableNameAndAlias(null, NamingPolicy.SNAKE_CASE);
            });
        }

        @Test
        void testGetTableNameAndAliasHonorsTableValueAndAliasOnly() {
            // Regression (2026-07-03): only @Table.name() was read, so the deprecated @Table("...") value
            // form returned "" and an alias-only @Table returned " ao" (leading-space garbage) -- both
            // diverging from the FROM clause the query builders render for the same class.
            assertEquals("value_form_accounts", QueryUtil.tableNameAndAlias(ValueFormEntity.class, NamingPolicy.SNAKE_CASE));
            assertEquals("alias_only_entity ao", QueryUtil.tableNameAndAlias(AliasOnlyEntity.class, NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testTableNameAndAliasWithoutAnnotationDerivesTheClassName() {
            assertEquals("simple_entity", QueryUtil.tableNameAndAlias(SimpleEntity.class, NamingPolicy.SNAKE_CASE));
            assertFalse(QueryUtil.isAliasKeyword("AS", -1, false));
            assertTrue(QueryUtil.isAliasKeyword("AS", 0, false));
            assertTrue(QueryUtil.isAliasKeyword("AS ", 0, false));
            assertFalse(QueryUtil.isAliasKeyword("ASx", 0, false));
            assertTrue(QueryUtil.isAliasKeyword("AS#c", 0, true));
            assertFalse(QueryUtil.isAliasKeyword("AS#c", 0, false));
        }
    }

    @Nested
    class DigitLedColumnNames {
        @Test
        void testDigitLedColumnNamesDistinguishPrefixesAndNumericLiterals() {
            // isDigitLedColumnName accepts bare "0x"/"0b", rejects "1.5col"/"1e+2col", and validates null/bounds.
            assertTrue(QueryUtil.isDigitLedColumnName("0x", 0));
            assertTrue(QueryUtil.isDigitLedColumnName("0b", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("1.5col", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("1e+2col", 0));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.isDigitLedColumnName(null, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.isDigitLedColumnName("0x", -1));
            assertThrows(IndexOutOfBoundsException.class, () -> QueryUtil.isDigitLedColumnName("0x", 3));
        }

        // MySQL's 0x and 0b prefixes are case-sensitive, so 0X1F (like 0B101) is a digit-led name.
        @Test
        void testIsDigitLedColumnNameUpperCaseHexPrefixIsAName() {
            assertTrue(QueryUtil.isDigitLedColumnName("0X1F", 0));
            assertTrue(QueryUtil.isDigitLedColumnName("0X", 0));
            assertTrue(QueryUtil.isDigitLedColumnName("(a, 0X1F)", 4));
            assertTrue(QueryUtil.isDigitLedColumnName("0B101", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("0x1F", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("0b101", 0));
        }

        @Test
        void testDigitLedColumnUsesTheRequestedOffset() {
            assertFalse(QueryUtil.isDigitLedColumnName("1.name", 2));
            assertFalse(QueryUtil.isDigitLedColumnName("t.0x1a", 2));
            assertTrue(QueryUtil.isDigitLedColumnName("t.0X1a", 2));
            assertTrue(QueryUtil.isDigitLedColumnName("t.0b10flag", 2));
            for (final String number : List.of("0", "0x7eE", "0b01", "1e3", "1.2e-3")) {
                assertFalse(QueryUtil.isDigitLedColumnName("t." + number, 2), number);
            }
            for (final String name : List.of("0x", "0x_f", "0x7FG", "0B10", "0b7", "1e", "1e3t", "1_foo", "2$part")) {
                assertTrue(QueryUtil.isDigitLedColumnName("t." + name, 2), name);
            }
            assertFalse(QueryUtil.isDigitLedColumnName("1e+2", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("1e-2", 0));
            assertTrue(QueryUtil.isDigitLedColumnName("1e+a", 0));
            assertTrue(QueryUtil.isDigitLedColumnName("1e+", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("1E2", 0));
            assertTrue(QueryUtil.isDigitLedColumnName("0x1G", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("0x09afAF", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("0x1:", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("0x1`", 0));
            assertFalse(QueryUtil.isDigitLedColumnName("0x1/", 0));
        }
    }

    @Nested
    class TokenAndSpaceBoundaries {
        @Test
        void testUnicodeEscapeClausesRejectTruncationAndWhitespaceEscapes() {
            final var columns = QueryUtil.propToColumnInfoMap(IncompleteUnicodeColumns.class, NamingPolicy.NO_CHANGE);
            for (final String property : List.of("unclosed", "missingLiteral", "trailingBackslash", "formFeed", "carriageReturn", "tab")) {
                assertFalse(columns.get(property).isUnqualified(), property);
            }
            // A backspace is a single non-whitespace character, so it remains a valid escape delimiter.
            assertTrue(columns.get("backspace").isUnqualified());
        }

        @Test
        void testSingleTokenAlignmentPreservesVerbatimSuffixAfterSkippedComment() {
            final int[] verbatimFrom = new int[1];
            final String expr = "firstName /* note */ = 'a\\'b' AND lastName = 'c'";
            assertEquals("first_name = 'a\\'b' AND lastName = 'c'", renderRaw(expr, false, verbatimFrom));
            assertEquals(expr.indexOf("'a"), verbatimFrom[0]);
            assertEquals("first_name + last_name", renderRaw("firstName + lastName -- note", false, verbatimFrom));
            assertEquals(-1, verbatimFrom[0]);
        }

        @Test
        void testWhitespaceInsideADollarQuoteSkipsAnUnlocatedToken() {
            final StringBuilder rendered = new StringBuilder();

            assertEquals(-1, QueryUtil.appendRawExpression(rendered, "$$hello$$", List.of("$$hello$$", " ", "orphan"), SqlParser.tokenizer(), false,
                    String::toUpperCase, String::toUpperCase));
            assertEquals("$$hello$$ ORPHAN", rendered.toString());
        }

        @Test
        void testStripControlAndSpacePaddingPreservesInternalSpaces() {
            assertNull(QueryUtil.stripControlAndSpacePadding(null));
            assertEquals("", QueryUtil.stripControlAndSpacePadding("\u007f\u2007\t"));
            assertEquals("AS t", QueryUtil.stripControlAndSpacePadding("\u00a0AS t\t"));
            assertEquals("a\u2007b", QueryUtil.stripControlAndSpacePadding("\u001fa\u2007b\u202f"));
            final String name = "firstName";
            assertSame(name, QueryUtil.stripControlAndSpacePadding(name));
        }

        @Test
        void testBlankOrControlOrSpaceOnlyAndSqlTokenOutsideCommentsContracts() {
            for (final String blank : new String[] { null, "", "   ", "\u00A0", "\u2007\u202F", "\u3000", "\u0001\u0000", "\t\r\n", "\u007F",
                    " \u007F\u0001 " }) {
                assertTrue(QueryUtil.isBlankOrControlOrSpaceOnly(blank), String.valueOf(blank));
                // null is accepted (distinctOn(null) falls back exactly like blank text) and reports no token.
                assertFalse(QueryUtil.hasSqlTokenOutsideComments(blank), String.valueOf(blank));
            }

            assertFalse(QueryUtil.isBlankOrControlOrSpaceOnly("a"));
            assertFalse(QueryUtil.isBlankOrControlOrSpaceOnly("\u00A0x"));

            for (final String commentOnly : new String[] { "-- c", "# c", "/* c */", " /* a */ -- b", "-- Keep comments", "/* unterminated" }) {
                assertFalse(QueryUtil.hasSqlTokenOutsideComments(commentOnly), commentOnly);
            }

            for (final String withToken : new String[] { "a", "a -- c", "/* c */ b", "$$x$$", "'-- not a comment'" }) {
                assertTrue(QueryUtil.hasSqlTokenOutsideComments(withToken), withToken);
            }

            assertThrows(IllegalArgumentException.class, () -> QueryUtil.hasSqlTokenOutsideComments(null, "a"));
        }

        @Test
        void testTokenizeExpressionKeepsNestedCommentsAndFollowingTokensSeparate() {
            final String comment = "/* outer /* inner */ -- :hidden */";
            assertEquals(List.of("price", "+", "tax"), QueryUtil.tokenizeExpression("price+tax"));
            assertEquals(List.of("a", comment, "+", "b"), QueryUtil.tokenizeExpression("a" + comment + "+b"));
            assertFalse(QueryUtil.hasSqlTokenOutsideComments(comment));
            assertTrue(QueryUtil.hasSqlTokenOutsideComments(comment + "a"));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.tokenizeExpression(null));
        }

        @Test
        void testUnmatchedDelimitersDoNotSuppressUnicodeSpaceSplitting() throws Exception {
            // unmatched #{ / ${ / $tag$ does not abort non-ASCII whitespace splitting for the remainder of the token.
            final var splitWs = QueryUtil.class.getDeclaredMethod("splitAtNonSeparatorWhitespace", List.class, boolean.class);
            splitWs.setAccessible(true);
            assertEquals(List.of("$unclosed$firstName", " ", "lastName"), splitWs.invoke(null, List.of("$unclosed$firstName\u3000lastName"), true));
            assertEquals(List.of("#{unclosed", " ", "firstName", " ", "lastName"),
                    splitWs.invoke(null, List.of("#{unclosed\u3000firstName\u3000lastName"), true));
        }

        @Test
        void testWhitespaceAfterQuotedCommentTextIsPreserved() {
            final String sql = "'/* data */' ";
            assertEquals(sql, renderUnchanged(sql));

            final StringBuilder rendered = new StringBuilder();
            assertEquals(-1, appendUnchanged(rendered, "source /* comment */", List.of("unlocated", " ")));
            assertEquals("unlocated ", rendered.toString());
        }

        @Test
        void testOverlappingDelimitersCanStartANestedComment() {
            final String unit = "'/*'+2*/* /* */ ";
            assertFalse(QueryUtil.tokenizeExpression(unit.repeat(2048) + "lastColumn").isEmpty());
            assertTrue(QueryUtil.tokenizeExpression(unit + " */ id").contains("id"));
        }

        @Test
        void testUnicodeSpaceSplittingTracksRepeatedUnmatchedDollarTagsAndMarkers() throws Exception {
            // Multiple unmatched dollar tags populate lastDollarTagTokenIndexes; a matching later tag still stays opaque.
            final var splitWs = QueryUtil.class.getDeclaredMethod("splitAtNonSeparatorWhitespace", List.class, boolean.class);
            splitWs.setAccessible(true);
            assertEquals(List.of("$a$firstName", " ", "lastName", " ", "$b$middleName\u3000other", " ", "$b$"),
                    splitWs.invoke(null, List.of("$a$firstName\u3000lastName", " ", "$b$middleName\u3000other", " ", "$b$"), true));
            assertEquals(List.of("$a$firstName", " ", "lastName", " ", "$1$other", " ", "name", " ", "$c$tail", " ", "col"),
                    splitWs.invoke(null, List.of("$a$firstName\u3000lastName", " ", "$1$other\u3000name", " ", "$c$tail\u3000col"), true));
            assertEquals(List.of("#{un1", " ", "a", " ", "#{un2", " ", "b"), splitWs.invoke(null, List.of("#{un1\u3000a", " ", "#{un2\u3000b"), true));
            assertEquals(List.of("'a\u3000b'", "\"c\u3000d\"", "`e\u3000f`", "/* g\u3000h */", "--x\u3000y\n", "firstName", " ", "lastName"), splitWs
                    .invoke(null, List.of("'a\u3000b'", "\"c\u3000d\"", "`e\u3000f`", "/* g\u3000h */", "--x\u3000y\n", "firstName\u3000lastName"), true));
            assertEquals(List.of("$a$firstName", " ", "lastName", " ", "$$x$$"),
                    splitWs.invoke(null, List.of("$a$firstName\u3000lastName", " ", "$$x$$"), true));
            assertEquals(List.of("a"), splitWs.invoke(null, List.of("\u3000a"), true));
            assertEquals(List.of("", "a'x\u3000y'b", "a\"x\u3000y\"b", "a`x\u3000y`b", "firstName", " ", "lastName"),
                    splitWs.invoke(null, List.of("", "a'x\u3000y'b", "a\"x\u3000y\"b", "a`x\u3000y`b", "firstName\u3000lastName"), true));
        }
    }

    @Nested
    class SortListValidation {
        @Test
        void testCheckRenderedSortItemsAsciiOnlyKeywords() {
            for (final boolean mysqlHashComments : new boolean[] { false, true }) {
                for (final String unicodeColumn : List.of("a\u017Fc", "de\u017Fc", "nulls f\u0131rst", "null\u017F first", "nulls la\u017Ft")) {
                    assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(null, unicodeColumn, mysqlHashComments), unicodeColumn);
                    assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(unicodeColumn + " # c", unicodeColumn, mysqlHashComments), unicodeColumn);
                }

                for (final String asciiDirectionOnly : List.of("asc", "desc", "nulls first", "nulls last")) {
                    assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, asciiDirectionOnly, mysqlHashComments),
                            asciiDirectionOnly);
                    assertThrows(IllegalArgumentException.class,
                            () -> QueryUtil.checkRenderedSortItems(asciiDirectionOnly + " # c", asciiDirectionOnly, mysqlHashComments), asciiDirectionOnly);
                }
            }
        }

        @Test
        void testCheckRenderedSortItemsRejectsEmptyTopLevelItems() {
            for (final String valid : List.of("COALESCE(a, b), id", "'a,,b', [c,d]", "$q$a,,b$q$, c", "firstName /* , */, lastName")) {
                assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(valid), valid);
            }

            for (final String invalid : List.of("", "\u00a0", ",id", "id,", "a, ,b", "id, /* missing */", "a, /* a /* b */ c */, b", "id, -- omitted",
                    "-- Keep comments\nid, -- omitted")) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(invalid), invalid);
            }
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null));
        }

        @Test
        void testRenderedSortItemsRejectEmptyPositionsAroundHashText() {
            // Rendered sort items with empty comma slot are rejected even when column mapping introduced '#' into rendered SQL.
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("a, b # note", "\"col#1\", ", false));
            // Bracket-quoted column before '#{' must not cause skipMyBatisMarkerTokens to swallow an empty sort item.
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("t.[#{a], , ${x}", "t.[#{a], , ${x}", false));
        }

        @Test
        void testRetainedCompactLineCommentDoesNotHideUnaffectedSortItems() {
            // The tokenizer keeps the compact "--x" comment (MySQL arithmetic) as one token. It must still align, so only the
            // item that held the '#' is checked: "DESC" there is a column name, not a lost key's direction.
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a --x\n, b # c\n, DESC", "a --x\n, b , DESC"));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, b # c\n, DESC", "a, b , DESC"));
            assertEquals("SELECT id FROM t GROUP BY a , b , DESC",
                    PSC.select("id").from("t").append(Filters.groupBy(Filters.expr("a --x\n, b # c\n, DESC"))).build().query());

            // An item that lost its key to a hash comment is still rejected, and the message names the caller's text.
            final IllegalArgumentException lost = assertThrows(IllegalArgumentException.class,
                    () -> QueryUtil.checkRenderedSortItems("a, # c\n DESC", "a, DESC"));
            assertEquals("Each GROUP BY or ORDER BY item must contain more than comments: a, # c\n DESC", lost.getMessage());
            final IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
                    () -> new com.landawn.abacus.query.condition.GroupBy("#temp.id").toString());
            assertEquals("Each GROUP BY or ORDER BY item must contain more than comments: #temp.id", empty.getMessage());
        }

        @Test
        void testSortListChecksEscapeAndStandardStringReadings() {
            // sort-list emptiness handles E'...' escapes alongside standard-SQL backslash literals.
            assertTrue(QueryUtil.hasEmptySortListItem("E'a\\'', , id"));
            assertTrue(QueryUtil.hasEmptySortListItem("'a\\', , 'b'"));
            assertFalse(QueryUtil.hasEmptySortListItem("E'a\\', b', id"));
        }

        @Test
        void testSortListDetectsMissingKeyAfterBacktickEscape() {
            assertTrue(QueryUtil.hasEmptySortListItem("`a\\`, "));
        }

        @Test
        void testEmptySortItemBeforeAnUnclosedRegion() {
            for (final String tail : List.of("'unterminated", "\"column", "#{field", "$tag$literal")) {
                assertTrue(QueryUtil.hasEmptySortListItem("id, , " + tail), tail);
            }
            assertFalse(QueryUtil.hasEmptySortListItem("id, #{field, jdbcType=INTEGER}"));
        }

        @Test
        void testSortListValidationHandlesLineBreaksInMarkersModifiersAndMySqlTrivia() {
            // Line breaks inside or across a multi-token MyBatis marker terminate skipMyBatisMarkerTokens cleanly.
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{a'x\ny' , b}", "a, #{a'x\ny' , b}", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{a'x\ry' , b}", "a, #{a'x\ry' , b}", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{x 'a\nb' }", "a, #{x 'a\nb' }", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{x 'a\rb' }", "a, #{x 'a\rb' }", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{x #{y} }", "a, #{x #{y} }", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{   }", "a, #{   }", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, #{x", "a, #{x", false));

            // Non-MySQL modifier-only vs valid NULLS / direction combinations.
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, "a, NULLS /* c */ FIRST", false));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, "a, NULLS /* c */ LAST", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(null, "a, NULLS foo", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(null, "a, NULLS", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(null, "a, ASC DESC", false));

            // hasEmptySortListItem edge readings: null, no comma, standard/open-quote fallback, open dollar, operators.
            assertFalse(QueryUtil.hasEmptySortListItem(null));
            assertFalse(QueryUtil.hasEmptySortListItem("a"));
            assertFalse(QueryUtil.hasEmptySortListItem("'a\\', , b'"));
            assertFalse(QueryUtil.hasEmptySortListItem("'a\\', , 'b"));
            assertTrue(QueryUtil.hasEmptySortListItem("'a\\', , \"b"));
            assertFalse(QueryUtil.hasEmptySortListItem("$tag$a, b"));
            assertTrue(QueryUtil.hasEmptySortListItem("$tag$a, , 'open"));
            assertFalse(QueryUtil.hasEmptySortListItem("a / b, c - d, ${x, y}, $1, a), b"));
            assertTrue(QueryUtil.hasEmptySortListItem("a, /* unclosed"));
            assertFalse(QueryUtil.hasEmptySortListItem("a, ${unclosed"));

            // MySQL mode checkRenderedSortItems, skipMySqlSortTrivia, sortItemsWithMySqlHashes, and equalsAsciiIgnoreCase.
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a /* c */, b -- d\n, c --x, 'd', \"e\", `f`, #{g}, (h, i), j), k # h\n, l",
                    "a /* c */, b -- d\n, c --x, 'd', \"e\", `f`, #{g}, (h, i), j), k_1$2, _m / 2 - 1", true));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("a # c\n, /* unclosed", "a, /* unclosed", true));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("a # c\n, -- eof", "a, -- eof", true));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("a # c\n, # eof", "a, # eof", true));
            assertThrows(IllegalArgumentException.class,
                    () -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS /* d */ -- e\n # f\n FIRST", "a, NULLS /* d */ -- e\n # f\n FIRST", true));
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS LAST", "a, NULLS LAST", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS /* unclosed", "a, NULLS /* unclosed", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS -- eof", "a, NULLS -- eof", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS # eof", "a, NULLS # eof", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS + 1", "a, NULLS + 1", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS foo", "a, NULLS foo", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n ASC DESC", "a, ASC DESC", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(null, "(ASC)", false));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems(null, "(ASC)", true));
            assertFalse(QueryUtil.hasEmptySortListItem("a, /"));
            assertFalse(QueryUtil.hasEmptySortListItem("a, -"));
            assertFalse(QueryUtil.hasEmptySortListItem("a, $"));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a # c\n, /", "a, /", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a # c\n, -", "a, -", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS / 2", "a, NULLS / 2", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS /", "a, NULLS /", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS - 2", "a, NULLS - 2", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS -", "a, NULLS -", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS --x", "a, NULLS --x", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, # c\n NULLS #{x}", "a, NULLS #{x}", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a / 2, b /, c - 1, d -, e # f", "a / 2, b /, c - 1, d -, e", true));
            assertDoesNotThrow(() -> QueryUtil.checkRenderedSortItems("a, $1, x'#{b}', y\"#{c}\", z`#{d}`, #{\u3000, b}, #{x # }, #{x # y} # c",
                    "a, $1, x'#{b}', y\"#{c}\", z`#{d}`, #{\u3000, b}, #{x # }, #{x # y}", false));
            assertFalse(QueryUtil.equalsAsciiIgnoreCase(null, "ASC"));
            assertTrue(QueryUtil.equalsAsciiIgnoreCase("asc", "ASC"));
        }
    }

    @Nested
    class TemporaryTableNames {
        @Test
        void testTemporaryTableNameAllowsOneOrTwoLeadingHashes() {
            // ### (3+ leading '#') is not a SQL Server temporary table name.
            assertFalse(QueryUtil.startsWithTemporaryTableName("###tmp"));
            assertTrue(QueryUtil.startsWithTemporaryTableName("##tmp"));
            assertTrue(QueryUtil.startsWithTemporaryTableName("#tmp"));
        }

        @Test
        void testTemporaryTableNameRequiresANameAfterThePrefix() {
            assertFalse(QueryUtil.startsWithTemporaryTableName(null));
            assertFalse(QueryUtil.startsWithTemporaryTableName(" \t#"));
            assertFalse(QueryUtil.startsWithTemporaryTableName(" ##"));
            assertFalse(QueryUtil.startsWithTemporaryTableName(" #{id}"));
            assertTrue(QueryUtil.startsWithTemporaryTableName(" \t##staging"));
        }
    }

    private static int appendUnchanged(final StringBuilder rendered, final String expr, final List<String> tokens) {
        return QueryUtil.appendRawExpression(rendered, expr, tokens, SqlParser.tokenizer(), false, word -> word, word -> word);
    }

    private static String renderUnchanged(final String expr) {
        final StringBuilder rendered = new StringBuilder();
        appendUnchanged(rendered, expr, SqlParser.tokenizer().tokenize(expr));
        return rendered.toString();
    }

    private static String renderUpper(final String expr) {
        final StringBuilder rendered = new StringBuilder();
        QueryUtil.appendRawExpression(rendered, expr, List.of(expr), SqlParser.tokenizer(), false, String::toUpperCase, String::toUpperCase);
        return rendered.toString();
    }

    private static String renderMapped(final String source) {
        final var tokenizer = SqlParser.tokenizer();
        final StringBuilder sql = new StringBuilder();
        QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "col_" + word, word -> "attr_" + word);
        return sql.toString();
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }

    private static void assertPredicate(final String expected, final String predicate) {
        assertEquals("SELECT 1 FROM events e WHERE " + expected, Dsl.PSC.select("1").from(Event.class, "e").where(predicate).build().query());
    }

    private static <T> List<T> concurrentMetadata(final Supplier<T> supplier) throws Exception {
        final int readers = 16;
        final CountDownLatch ready = new CountDownLatch(readers);
        final CountDownLatch start = new CountDownLatch(1);
        final ExecutorService executor = Executors.newFixedThreadPool(readers);
        final List<Future<T>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < readers; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return supplier.get();
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS), "Metadata readers did not reach the start barrier");
            start.countDown();
            final List<T> results = new ArrayList<>();
            for (final Future<T> future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private static Set<String> exclusionMisses(final int count) {
        final Set<String> exclusions = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            exclusions.add("missing" + i);
        }
        return exclusions;
    }

    /** The value of the per-class metadata slot {@code slotName} that QueryUtil keeps for {@code type}, read reflectively. */
    private static Object metadataSlot(final Class<?> type, final String slotName) throws Exception {
        final var resolve = QueryUtil.class.getDeclaredMethod("metadataFor", Class.class);
        resolve.setAccessible(true);
        final Object metadata = resolve.invoke(null, type);
        final Field slotField = metadata.getClass().getDeclaredField(slotName);
        slotField.setAccessible(true);
        return slotField.get(metadata);
    }

    /** Whether nothing has been published to a metadata slot (an {@code AtomicReference} or an {@code AtomicReferenceArray}). */
    private static boolean isUnpublished(final Object slot) {
        if (slot instanceof final AtomicReference<?> reference) {
            return reference.get() == null;
        }

        final AtomicReferenceArray<?> slots = (AtomicReferenceArray<?>) slot;

        for (int i = 0; i < slots.length(); i++) {
            if (slots.get(i) != null) {
                return false;
            }
        }

        return true;
    }

    private static String metadataProbeClasspath() throws Exception {
        final Set<String> entries = new LinkedHashSet<>();
        // Prefer the actually loaded classes, including when a console launcher uses its own child classloader.
        for (final Class<?> type : new Class<?>[] { QueryUtilTest.class, QueryUtil.class, ParserUtil.class, Test.class, ParameterizedTest.class,
                jakarta.xml.bind.annotation.XmlRootElement.class }) {
            entries.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        entries.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        return String.join(File.pathSeparator, entries);
    }

    private static final class CountingExclusions extends AbstractSet<String> {
        private final Set<String> delegate;
        private long visits;

        private CountingExclusions(final Set<String> delegate) {
            this.delegate = delegate;
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public Iterator<String> iterator() {
            final Iterator<String> iterator = delegate.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return iterator.hasNext();
                }

                @Override
                public String next() {
                    visits++;
                    return iterator.next();
                }
            };
        }
    }

    public static class ExclusionRoot {
        private String visible;
        private ExclusionLeaf child;
        private String childish;

        public String getVisible() {
            return visible;
        }

        public void setVisible(final String value) {
            visible = value;
        }

        public ExclusionLeaf getChild() {
            return child;
        }

        public void setChild(final ExclusionLeaf value) {
            child = value;
        }

        public String getChildish() {
            return childish;
        }

        public void setChildish(final String value) {
            childish = value;
        }
    }

    @Table(alias = "leaf")
    public static class ExclusionLeaf {
        private String firstName;
        private String lastName;

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String value) {
            firstName = value;
        }

        public String getLastName() {
            return lastName;
        }

        public void setLastName(final String value) {
            lastName = value;
        }
    }

    public static class ConcurrentMetadataBase {
        private ExclusionLeaf first;
        private ExclusionLeaf second;
        private ExclusionLeaf third;

        public ExclusionLeaf getFirst() {
            return first;
        }

        public void setFirst(final ExclusionLeaf value) {
            first = value;
        }

        public ExclusionLeaf getSecond() {
            return second;
        }

        public void setSecond(final ExclusionLeaf value) {
            second = value;
        }

        public ExclusionLeaf getThird() {
            return third;
        }

        public void setThird(final ExclusionLeaf value) {
            third = value;
        }
    }

    public static class ConcurrentColumnEntity extends ConcurrentMetadataBase {
    }

    public static class ColumnInfoLockOrderEntity extends ConcurrentMetadataBase {
    }

    public static class ConcurrentNameEntity extends ConcurrentMetadataBase {
    }

    public static class FailedNestedRoot {
        private InvalidNestedDate child;

        public InvalidNestedDate getChild() {
            return child;
        }

        public void setChild(final InvalidNestedDate value) {
            child = value;
        }
    }

    public static class InvalidNestedDate {
        @JsonXmlField(dateFormat = "long")
        private LocalDate date;

        public LocalDate getDate() {
            return date;
        }

        public void setDate(final LocalDate value) {
            date = value;
        }
    }

    /** Runs only in a child JVM started with {@code -Dabacus.query.maxNestedPropDepth=0} (read once by QueryUtil). */
    public static final class ZeroNestedDepthProbe {
        public static void main(final String[] args) {
            final String sql = PSC.selectFrom(Account.class, true).build().query();

            if (!sql.contains("device.name AS \"devices.name\"") || sql.contains("devices.name AS")
                    || !QueryUtil.propToColumnInfoMap(Account.class, null).containsKey("devices.name")) {
                System.out.println("unexpected: " + sql);
                System.exit(1);
            }

            System.out.println("depth0-check=passed");
            System.exit(0);
        }
    }

    /** Runs only in a child JVM, so a failed lock-order regression cannot poison the remaining tests. */
    public static final class MetadataCallbackProbe {
        private static final AtomicReference<Supplier<?>> CALLBACK = new AtomicReference<>();
        private static final AtomicReference<Object> CALLBACK_RESULT = new AtomicReference<>();
        private static volatile CountDownLatch constructorEntered;
        private static volatile CountDownLatch callbackAllowed;

        public static void main(final String[] args) {
            try {
                ParserUtil.getBeanInfo(CallbackRoot.class); // Warm only the root; the nested leaf remains cold.
                // Every metadata cache gets its own cold classes: ParserUtil runs a bean constructor only on the bean's first lookup.
                verifyCallbacks(CallbackEntity.class, () -> QueryUtil.propToColumnNameMap(CallbackRoot.class, NamingPolicy.SNAKE_CASE), "child.name");
                verifyCallbacks(ColumnCallbackEntity.class, () -> QueryUtil.columnToPropNameMap(ColumnCallbackTarget.class), "TARGET_NAME");
                verifyCallbacks(InsertCallbackEntity.class, () -> QueryUtil.insertPropNames(new InsertCallbackTarget(), null), "name");
                verifyCallbacks(SelectCallbackEntity.class, () -> QueryUtil.selectPropNames(SelectCallbackRoot.class, true, null), "child.name");
                verifyCallbacks(SubEntityCallbackEntity.class, () -> AbstractQueryBuilder.getSubEntityPropNames(SubEntityCallbackRoot.class), "child");
                System.out.println("metadata-callback-check=passed");
                System.exit(0);
            } catch (final Throwable error) {
                error.printStackTrace(System.err);
                System.exit(1);
            }
        }

        private static void verifyCallbacks(final Class<?> callbackEntity, final Supplier<?> query, final String expected) throws Exception {
            final String name = callbackEntity.getSimpleName();
            final Field field = ParserUtil.class.getDeclaredField("beanInfoPool");
            field.setAccessible(true);
            final Object beanInfoMonitor = field.get(null);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicReference<Object> concurrentResult = new AtomicReference<>();
            final CountDownLatch completed = new CountDownLatch(2);
            constructorEntered = new CountDownLatch(1);
            callbackAllowed = new CountDownLatch(1);
            CALLBACK_RESULT.set(null);
            CALLBACK.set(query);
            final Thread callbackThread = new Thread(() -> {
                try {
                    ParserUtil.getBeanInfo(callbackEntity);
                } catch (final Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    completed.countDown();
                }
            }, "metadata-constructor-callback");
            final Thread queryThread = new Thread(() -> {
                try {
                    concurrentResult.set(query.get());
                } catch (final Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    completed.countDown();
                }
            }, "metadata-nested-query");
            callbackThread.setDaemon(true);
            queryThread.setDaemon(true);

            try {
                callbackThread.start();
                require(constructorEntered.await(10, TimeUnit.SECONDS), name + ": bean constructor did not reach its callback barrier");
                queryThread.start();
                // abacus-common up to 8.3.4 runs bean constructors while holding ParserUtil's monitor: the query then
                // waits for that monitor while the constructor owns it, the interleaving this probe exists to force.
                // Later versions build bean metadata outside the monitor, so the query may finish without ever blocking.
                // Either way, only now allow the constructor to re-enter the same top-level QueryUtil mapping.
                awaitDependencyMonitorOrCompletion(queryThread, callbackThread, beanInfoMonitor);
                callbackAllowed.countDown();
                require(completed.await(10, TimeUnit.SECONDS), name + ": metadata callbacks did not finish; possible policy/dependency lock inversion");
                if (failure.get() != null) {
                    throw new AssertionError(name + ": metadata worker failed", failure.get());
                }
                final Object result = concurrentResult.get();
                require(result instanceof Map<?, ?> map ? map.containsKey(expected) : result instanceof Collection<?> names && names.contains(expected),
                        name + ": metadata was incomplete: " + result);
                require(CALLBACK_RESULT.get() == result, name + ": concurrent builds did not return the published winner");
                System.out.println(name + "=passed");
            } finally {
                callbackAllowed.countDown();
            }
        }

        /**
         * Waits until {@code waiting} is blocked on {@code monitor} owned by {@code owner}, or until {@code waiting}
         * finishes because the dependency no longer holds that monitor while it runs bean constructors.
         *
         * @return {@code true} if the blocked interleaving was reached; {@code false} if the query completed without blocking
         */
        private static boolean awaitDependencyMonitorOrCompletion(final Thread waiting, final Thread owner, final Object monitor) throws InterruptedException {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiting.threadId());
                if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == owner.threadId() && info.getLockInfo() != null
                        && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)) {
                    return true;
                }
                if (!waiting.isAlive()) {
                    return false;
                }
                Thread.sleep(1);
            }
            throw new AssertionError("Nested query neither reached the dependency-monitor barrier nor completed");
        }

        private static void require(final boolean condition, final String message) {
            if (!condition) {
                throw new AssertionError(message);
            }
        }

        public static class CallbackRoot {
            private CallbackLeaf child;

            public CallbackLeaf getChild() {
                return child;
            }

            public void setChild(final CallbackLeaf value) {
                child = value;
            }
        }

        public static class CallbackLeaf {
            private String name;

            public String getName() {
                return name;
            }

            public void setName(final String value) {
                name = value;
            }
        }

        public static class CallbackEntity {
            private String name;

            public CallbackEntity() {
                final Supplier<?> callback = CALLBACK.getAndSet(null);

                if (callback == null) {
                    return;
                }

                constructorEntered.countDown();
                try {
                    require(callbackAllowed.await(15, TimeUnit.SECONDS), "Metadata callback was not released");
                } catch (final InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
                CALLBACK_RESULT.set(callback.get());
            }

            public String getName() {
                return name;
            }

            public void setName(final String value) {
                name = value;
            }
        }

        public static class ColumnCallbackEntity extends CallbackEntity {
        }

        public static class InsertCallbackEntity extends CallbackEntity {
        }

        public static class SelectCallbackEntity extends CallbackEntity {
        }

        public static class SubEntityCallbackEntity extends CallbackEntity {
        }

        public static class ColumnCallbackTarget {
            @Column("TARGET_NAME")
            private String name;

            public String getName() {
                return name;
            }

            public void setName(final String value) {
                name = value;
            }
        }

        public static class InsertCallbackTarget extends CallbackLeaf {
            private long id;

            public long getId() {
                return id;
            }

            public void setId(final long value) {
                id = value;
            }
        }

        public static class SelectCallbackRoot extends CallbackRoot {
        }

        public static class SubEntityCallbackRoot extends CallbackRoot {
        }
    }

    /** A bean whose constructor, run by ParserUtil while it builds the bean's metadata, asks QueryUtil about its own class. */
    public static class RecursiveMetadataCallback {
        private static Supplier<?> callback;
        private static Object callbackResult;

        @Column("CALLBACK_NAME")
        private String name;
        private long id;

        public RecursiveMetadataCallback() {
            final Supplier<?> action = callback;
            callback = null; // Call back once: the callback may construct this class again.

            if (action != null) {
                callbackResult = action.get();
            }
        }

        public String getName() {
            return name;
        }

        public void setName(final String value) {
            name = value;
        }

        public long getId() {
            return id;
        }

        public void setId(final long value) {
            id = value;
        }
    }

    public static class RecursiveColumnCallback extends RecursiveMetadataCallback {
    }

    public static class RecursiveInsertCallback extends RecursiveMetadataCallback {
    }

    public static class RecursiveSelectCallback extends RecursiveMetadataCallback {
    }

    public static class MappingParent {
        private String label;
        private MappingChild child;

        public String getLabel() {
            return label;
        }

        public void setLabel(final String value) {
            label = value;
        }

        public MappingChild getChild() {
            return child;
        }

        public void setChild(final MappingChild value) {
            child = value;
        }
    }

    /** Used only by the concurrent first-use cache test, so no other test publishes its CAMEL_CASE map first. */
    public static class LockFreeCacheBean {
        private long id;
        private String someValue;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getSomeValue() {
            return someValue;
        }

        public void setSomeValue(final String someValue) {
            this.someValue = someValue;
        }
    }

    public static class MappingChild {
        private String code;
        private MappingParent parent;

        public String getCode() {
            return code;
        }

        public void setCode(final String value) {
            code = value;
        }

        public MappingParent getParent() {
            return parent;
        }

        public void setParent(final MappingParent value) {
            parent = value;
        }
    }

    private static final class UnmappedMap extends HashMap<String, String> {
        private static final long serialVersionUID = 1L;
    }

    @lombok.Data
    static class IncompleteUnicodeColumns {
        @Column("U&\"unclosed")
        private String unclosed;
        @Column("U&\"name\" UESCAPE")
        private String missingLiteral;
        @Column("U&\"name\" UESCAPE E'\\")
        private String trailingBackslash;
        @Column("U&\"name\" UESCAPE E'\\b'")
        private String backspace;
        @Column("U&\"name\" UESCAPE E'\\f'")
        private String formFeed;
        @Column("U&\"name\" UESCAPE E'\\r'")
        private String carriageReturn;
        @Column("U&\"name\" UESCAPE E'\\t'")
        private String tab;
    }

    @Table("value_form_accounts")
    static class ValueFormEntity {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    @Table(alias = "ao")
    static class AliasOnlyEntity {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    @Table(name = "blank_alias_table", alias = " ")
    static class BlankAliasEntity {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    @Table(name = "broken_alias_table", alias = "AS\u00a0\r\n bad")
    static class BrokenAliasEntity extends AliasOnlyEntity {
    }

    @Table(name = "padded_line_break", alias = "\r\n AS e\t")
    static class PaddedLineBreakAlias extends AliasOnlyEntity {
    }

    @Table(name = "incomplete_alias", alias = "aS\u00a0")
    static class MissingAliasIdentifier extends AliasOnlyEntity {
    }

    static class CaseDistinctColumns {
        @Column("code")
        private String lowerCaseColumn;

        @Column("CODE")
        private String upperCaseColumn;

        public String getLowerCaseColumn() {
            return lowerCaseColumn;
        }

        public void setLowerCaseColumn(final String lowerCaseColumn) {
            this.lowerCaseColumn = lowerCaseColumn;
        }

        public String getUpperCaseColumn() {
            return upperCaseColumn;
        }

        public void setUpperCaseColumn(final String upperCaseColumn) {
            this.upperCaseColumn = upperCaseColumn;
        }
    }

    @Table(alias = "q")
    static class QualifiedColumnEntity {
        @Column("source.value")
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(final String value) {
            this.value = value;
        }
    }

    @lombok.Data
    @Table(name = "quoted_columns", alias = "q")
    static class QuotedColumnNames {
        @Column("\"double.dot\"")
        private String doubleQuoted;

        @Column("`backtick.dot`")
        private String backtickQuoted;

        @Column("[bracket.dot]")
        private String bracketQuoted;

        @Column("\"escaped\"\".dot\"")
        private String escapedQuote;

        @Column("[escaped]].dot]")
        private String escapedBracket;

        @Column("source.\"qualified.dot\"")
        private String qualified;
    }

    @lombok.Data
    static class NestedQuotedColumns {
        private QuotedColumnNames child;
    }

    @lombok.Data
    @Table(name = "unicode_columns", alias = "u")
    static class UnicodeColumnNames {
        @Column("cafe\u0301")
        private String combiningMark;

        @Column("\u0915\u093e")
        private String spacingMark;

        @Column("x\u20dd")
        private String enclosingMark;

        @Column("\uD801\uDC00col")
        private String supplementaryLetter;

        @Column("\u2163value")
        private String letterNumber;

        @Column("a\u203fb")
        private String connectorPunctuation;

        @Column("\uD83D\uDE00value")
        private String supplementarySymbol;

        @Column("U&\"caf\\00e9\"")
        private String unicodeQuoted;

        @Column("u&\"na.me\"")
        private String unicodeQuotedDot;

        @Column("u&\"na\"\"me\"")
        private String unicodeEscapedQuote;

        @Column("U&\"caf!00e9\" UESCAPE '!'")
        private String customEscape;

        @Column("U&\"caf.00e9\" uescape '.'")
        private String dotEscape;

        @Column("U&\"caf[00e9\" UESCAPE '['")
        private String bracketEscape;

        @Column("U&\"caf!00e9\" UESCAPE E'!'")
        private String escapeString;

        @Column("U&\"caf.00e9\" UESCAPE e'.'")
        private String lowercaseEscapeString;

        @Column("U&\"caf\\00e9\" UESCAPE E'\\\\'")
        private String escapedBackslash;

        @Column("U&\"caf!00e9\" UESCAPE E'\\041'")
        private String octalEscapeString;

        @Column("U&\"caf!00e9\" UESCAPE E'\\x21'")
        private String hexEscapeString;

        @Column("U&\"caf!00e9\" UESCAPE E'\\u0021'")
        private String unicodeEscapeString;

        @Column("U&\"name\" UESCAPE E'\\x'")
        private String literalXEscapeString;

        @Column("U&\"value\" UESCAPE E'\\n'")
        private String invalidWhitespaceEscape;

        @Column("U&\"value\" UESCAPE E'\\u002b'")
        private String invalidPlusEscape;

        @Column("U&\"value\" UESCAPE E'!!'")
        private String invalidMultipleEscapes;

        @Column("U&\"value\" UESCAPEE'!'")
        private String invalidEscapeKeyword;

        @Column("U&\"value\" UESCAPE E''")
        private String invalidEmptyEscape;

        @Column("U&\"value\" UESCAPE E'\\u021'")
        private String invalidShortUnicodeEscape;

        @Column("U&\"value\" UESCAPE E'\\U00110000'")
        private String invalidOutOfRangeUnicodeEscape;

        @Column("U&\"value\" UESCAPE E'\\000'")
        private String invalidNullEscape;

        @Column("U&\"value\" UESCAPE E'\\uD800'")
        private String invalidSurrogateEscape;

        @Column("U&\"value\" UESCAPE E'\\x41'")
        private String invalidHexDigitEscape;

        @Column("U&\"value\" UESCAPE E'!' || 'suffix'")
        private String escapeStringExpression;

        @Column("t.U&\"caf\\00e9\"")
        private String qualifiedUnicode;

        @Column("U&\"schema\\002e\".\"value\"")
        private String unicodeQuotedQualifier;

        @Column("U&\"table\" UESCAPE '.'.value")
        private String escapedQualifier;

        @Column("U&\"value\" || 'x'")
        private String unicodeExpression;

        @Column("U&\"value\" UESCAPE '!' || 'x'")
        private String unicodeEscapeExpression;
    }

    @lombok.Data
    static class NestedUnicodeColumns {
        private UnicodeColumnNames child;
    }

    @lombok.Data
    @Table(name = "lexical_columns", alias = "l")
    static class LexicalColumnNames {
        // A mapped column is a rendered identifier, not a SQL script: none of the constructs below hides
        // the qualifier that the generated SQL actually carries.
        @Column("#temp.column")
        private String hashQualified;

        @Column("\"a\\\".b")
        private String backslashQualified;

        @Column("COALESCE(x, 'N.A')")
        private String literalDotExpression;

        @Column("a--b.c")
        private String dashQualified;

        // Expression mappings: punctuation inside them must never be read as identifier quoting, in either
        // direction -- neither hiding a qualifier that follows, nor making the expression look prefixable.
        @Column("COALESCE(x, '[N.A]')")
        private String bracketedLiteral;

        @Column("COALESCE(x, '[') || t.suffix")
        private String unterminatedBracketLiteral;

        @Column("COALESCE(x, 1)")
        private String dotlessExpression;
    }

    @Table(columnFields = { "visible", "hiddenByAnnotation" }, nonColumnFields = { "hiddenByTable" })
    static class ReverseLookupFilteredEntity {
        @Column("visible_column")
        private String visible;

        @Column("hidden_annotation_column")
        @NonColumn
        private String hiddenByAnnotation;

        @Column("hidden_table_column")
        private String hiddenByTable;

        public String getVisible() {
            return visible;
        }

        public void setVisible(final String visible) {
            this.visible = visible;
        }

        public String getHiddenByAnnotation() {
            return hiddenByAnnotation;
        }

        public void setHiddenByAnnotation(final String hiddenByAnnotation) {
            this.hiddenByAnnotation = hiddenByAnnotation;
        }

        public String getHiddenByTable() {
            return hiddenByTable;
        }

        public void setHiddenByTable(final String hiddenByTable) {
            this.hiddenByTable = hiddenByTable;
        }
    }

    @lombok.Data
    static class NestedLexicalColumns {
        private LexicalColumnNames child;
    }

    @Table(name = "test_user", alias = "tu", columnFields = { "id", "name" }, nonColumnFields = { "tempData" })
    static class TestUser {
        @Id
        private Long id;

        @Column("user_name")
        private String name;

        private String email;

        @NonColumn
        private String nonColumnField;

        @Column
        private String tempData;

        private TestAddress address;

        // Getters and setters
        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }

        public String getNonColumnField() {
            return nonColumnField;
        }

        public void setNonColumnField(String notColumnField) {
            this.nonColumnField = notColumnField;
        }

        public String getTempData() {
            return tempData;
        }

        public void setTempData(String tempData) {
            this.tempData = tempData;
        }

        public TestAddress getAddress() {
            return address;
        }

        public void setAddress(TestAddress address) {
            this.address = address;
        }
    }

    static class TestAddress {
        private String street;
        private String city;

        public String getStreet() {
            return street;
        }

        public void setStreet(String street) {
            this.street = street;
        }

        public String getCity() {
            return city;
        }

        public void setCity(String city) {
            this.city = city;
        }
    }

    static class NestedLeaf {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    static class NestedBranch {
        private NestedLeaf firstLeaf;
        private NestedLeaf secondLeaf;

        public NestedLeaf getFirstLeaf() {
            return firstLeaf;
        }

        public void setFirstLeaf(NestedLeaf firstLeaf) {
            this.firstLeaf = firstLeaf;
        }

        public NestedLeaf getSecondLeaf() {
            return secondLeaf;
        }

        public void setSecondLeaf(NestedLeaf secondLeaf) {
            this.secondLeaf = secondLeaf;
        }
    }

    static class NestedRoot {
        private NestedBranch branch;

        public NestedBranch getBranch() {
            return branch;
        }

        public void setBranch(NestedBranch branch) {
            this.branch = branch;
        }
    }

    static class DeepNestedRoot {
        private DeepNestedMiddle middle;

        public DeepNestedMiddle getMiddle() {
            return middle;
        }

        public void setMiddle(DeepNestedMiddle middle) {
            this.middle = middle;
        }
    }

    static class DeepNestedMiddle {
        private DeepNestedLeaf leaf;

        public DeepNestedLeaf getLeaf() {
            return leaf;
        }

        public void setLeaf(DeepNestedLeaf leaf) {
            this.leaf = leaf;
        }
    }

    static class DeepNestedLeaf {
        private DeepNestedTail tail;

        public DeepNestedTail getTail() {
            return tail;
        }

        public void setTail(DeepNestedTail tail) {
            this.tail = tail;
        }
    }

    static class DeepNestedTail {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    static class SimpleEntity {
        @Id
        private Integer id;
        private String name;

        public Integer getId() {
            return id;
        }

        public void setId(Integer id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    static class ConcurrentCacheEntity {
        private long id;
        private String value;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getValue() {
            return value;
        }

        public void setValue(final String value) {
            this.value = value;
        }
    }

    @Table(name = "aliasless_table")
    static class AliaslessEntity {
        private String simpleValue;

        public String getSimpleValue() {
            return simpleValue;
        }

        public void setSimpleValue(String simpleValue) {
            this.simpleValue = simpleValue;
        }
    }

    static class NonColumnOnlyEntity {
        @NonColumn
        private String hiddenValue;

        public String getHiddenValue() {
            return hiddenValue;
        }

        public void setHiddenValue(String hiddenValue) {
            this.hiddenValue = hiddenValue;
        }
    }

    static class NoIdEntity {
        private String data;

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }
    }

    static class SelfReferentialEntity {
        @Id
        private Long id;
        private SelfReferentialEntity parent;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public SelfReferentialEntity getParent() {
            return parent;
        }

        public void setParent(SelfReferentialEntity parent) {
            this.parent = parent;
        }
    }

    static class ParentWithFilteredChild {
        private long id;

        private FilteredChild child;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public FilteredChild getChild() {
            return child;
        }

        public void setChild(final FilteredChild child) {
            this.child = child;
        }
    }

    @Table(nonColumnFields = { "hiddenByTable" })
    static class FilteredChild {
        private String visible;

        @NonColumn
        private String hiddenByAnnotation;

        private String hiddenByTable;

        public String getVisible() {
            return visible;
        }

        public void setVisible(final String visible) {
            this.visible = visible;
        }

        public String getHiddenByAnnotation() {
            return hiddenByAnnotation;
        }

        public void setHiddenByAnnotation(final String hiddenByAnnotation) {
            this.hiddenByAnnotation = hiddenByAnnotation;
        }

        public String getHiddenByTable() {
            return hiddenByTable;
        }

        public void setHiddenByTable(final String hiddenByTable) {
            this.hiddenByTable = hiddenByTable;
        }
    }

    public static class ColumnBeanGeo {
        private double lat;

        public double getLat() {
            return lat;
        }

        public void setLat(final double lat) {
            this.lat = lat;
        }
    }

    @Table(name = "address", alias = "ad")
    public static class ColumnBeanAddress {
        private long id;
        private String street;
        @Column
        private ColumnBeanGeo geo;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }

        public ColumnBeanGeo getGeo() {
            return geo;
        }

        public void setGeo(final ColumnBeanGeo geo) {
            this.geo = geo;
        }
    }

    @Table(name = "person", alias = "p")
    public static class ColumnBeanPerson {
        private long id;
        private ColumnBeanAddress addr;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public ColumnBeanAddress getAddr() {
            return addr;
        }

        public void setAddr(final ColumnBeanAddress addr) {
            this.addr = addr;
        }
    }

    private static String renderRaw(final String expr, final boolean backslashEscapesOnly, final int[] verbatimFrom) {
        final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
        final StringBuilder sb = new StringBuilder();
        // Upper-case words stand in for the keyword exemption a real converter applies.
        final java.util.function.UnaryOperator<String> snake = word -> word.equals(word.toUpperCase()) ? word
                : QueryUtil.convertIdentifier(word, NamingPolicy.SNAKE_CASE);

        verbatimFrom[0] = QueryUtil.appendRawExpression(sb, expr, tokenizer.tokenize(expr), tokenizer, backslashEscapesOnly, snake, snake);

        return sb.toString();
    }

    @Table(name = "nbsp_tbl", alias = "\u00A0")
    static class NbspAliasBean {
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public static class AllNonColumnBean {
        @NonColumn
        private String ignored;

        public String getIgnored() {
            return ignored;
        }

        public void setIgnored(final String ignored) {
            this.ignored = ignored;
        }
    }

    @Table(name = "profile", alias = "a USE INDEX (i)")
    static class IndexHintAliasEntity {
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @Table(name = "profile", alias = "AS a WITH (NOLOCK)")
    static class TableHintAliasEntity {
    }

    @Table(name = "profile", alias = "\"a b\" WITH (NOLOCK)")
    static class QuotedTableHintAliasEntity {
    }

    @lombok.Data
    static class TransientOnly {
        @Transient
        private String note;
    }

    @Test
    public void testAmbiguousMyBatisOgnlKeyAndExecutableComments() {
        // Quoted OGNL index keys inside an open quote or dialect-specific literal alter literal boundaries on substitution.
        assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("x = q'k it's #{map['k']} k' -- '"));
        assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("x = q'k it's #{map['k']}"));
        assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("x = 'a #{map['E']}\\' -- '"));
        assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("x = 'a #{map['q']} it's ]' ' -- '"));
        assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("x = #{map['k']} AND y = 'ok'"));
        assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("x = 1 -- #{map['k']}"));

        // Overlapping "/*/" inside executable comments and escaped "\#{" inside/before executable comments.
        assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("/*!/*/"));
        assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("a = 1 /*! /*/"));
        assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("a = 1 /*M!100001 /*/"));
        assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("a = 1 /*! /*/ AND b = 2 */ */"));
        assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("/*! a = \\#{b} */"));
        assertNull(QueryUtil.exposeUnconditionalMySqlComments("b \\#{x} /*! ON 1 = 1 */"));
        assertEquals("b     /*/ ON a.id = b.id */   ", QueryUtil.withExecutableCommentDelimitersBlanked("b /*! /*/ ON a.id = b.id */ */", true, true));
        assertEquals("b     /* */ JOIN c    ON a.id = b.id",
                QueryUtil.withExecutableCommentDelimitersBlanked("b /*! /* */ JOIN c */ ON a.id = b.id", true, true));

        final Dsl mysqlDsl = Dsl.forDialect(SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
        assertThrows(IllegalArgumentException.class, () -> mysqlDsl.select("*").from("t").where("a = 1 /*! /*/"));
        assertThrows(IllegalArgumentException.class, () -> Dsl.PSC.select("*").from("t").where("a = 1 /*! /*/ AND b = 2 */ */"));
        assertThrows(IllegalStateException.class, () -> mysqlDsl.select("*").from("a").join("b /*! /*/ ON a.id = b.id */ */").build());
        assertThrows(IllegalStateException.class, () -> Dsl.PSC.select("*").from("a").join("b /*! /* */ JOIN c */ ON a.id = b.id").build());
    }

    @Test
    public void testBracedPlaceholderEndAndSubscriptBackslashModeAndGluedArray() {
        // Unclosed '#{' before comments, dollar-quoted strings, or bracket identifiers must not corrupt conversion.
        assertEquals("a = #{unclosed /*+ } */ + first_name",
                com.landawn.abacus.query.condition.SqlExpression.of("a = #{unclosed /*+ } */ + firstName").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("a = #{unclosed /*+ }\u3000}.firstName*/",
                com.landawn.abacus.query.condition.SqlExpression.of("a = #{unclosed /*+ }\u3000}.firstName*/").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("a = #{unclosed + $$x}.firstName$$",
                com.landawn.abacus.query.condition.SqlExpression.of("a = #{unclosed + $$x}.firstName$$").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("a = #{unclosed + first_name + [a}b]",
                com.landawn.abacus.query.condition.SqlExpression.of("a = #{unclosed + firstName + [a}b]").toSql(NamingPolicy.SNAKE_CASE));

        // MySQL backslashEscapesOnly=true must not treat $$ inside subscripts as PostgreSQL dollar-quoted strings.
        final int[] vf = { 0 };
        assertEquals("arr[$$colA + first_name]", renderRaw("arr[$$colA + firstName]", true, vf));
        assertEquals(-1, vf[0]);
        assertEquals("arr[$$a + first_name + $$b]", renderRaw("arr[$$a + \u3000firstName + $$b]", true, vf));
        assertEquals("arr[$$a#b$$]", renderRaw("arr[$$a#b$$]", true, vf));

        // JSON_OBJECT(keyName:ARRAY[[aB, cD]]) preserves ARRAY and converts elements inside nested bare rows.
        assertEquals("JSON_OBJECT(key_name:ARRAY[[a_b, c_d]])",
                com.landawn.abacus.query.condition.SqlExpression.of("JSON_OBJECT(keyName:ARRAY[[aB, cD]])").toSql(NamingPolicy.SNAKE_CASE));
        final StringBuilder mapped = new StringBuilder();
        final String expr = "JSON_OBJECT(keyName:ARRAY[[aB, cD]])";
        final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
        QueryUtil.appendRawExpression(mapped, expr, tokenizer.tokenize(expr), tokenizer, false, w -> "col_" + w, w -> "col_" + w);
        assertEquals("JSON_OBJECT(col_keyName:ARRAY[[col_aB, col_cD]])", mapped.toString());

        // MySQL digit-led column names reject '#' (comment) and '@' (variable).
        for (final String invalid : List.of("123#comment", "0x1F#comment", "0b101#comment", "1e2#comment", "123@x", "0x1F@x", "0b101@x", "1e2@x")) {
            assertFalse(QueryUtil.isDigitLedColumnName(invalid, 0), invalid);
        }
        assertTrue(QueryUtil.isDigitLedColumnName("0x#comment", 0));
        assertTrue(QueryUtil.isDigitLedColumnName("0b#comment", 0));
        assertTrue(QueryUtil.isDigitLedColumnName("1st_col", 0));
        assertTrue(QueryUtil.isDigitLedColumnName("2$part", 0));
    }

    @Test
    public void testNestedNamesQuotedSchemaGroupedScopesCompoundDerivedAndOuterMappedPath() {
        // Quoted-schema and spaced-dot table references declare their local alias and shadow outer entity u.
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM \"schema\".t1 u)",
                Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM \"schema\".t1 u)").build().query());
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM \"schema\".t1 AS u)",
                Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM \"schema\".t1 AS u)").build().query());
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM [dbo].u)",
                Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM [dbo].u)").build().query());
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM `db`.u)",
                Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM `db`.u)").build().query());
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM [db]..u)",
                Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM [db]..u)").build().query());
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM schema .t1 u)",
                Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM schema .t1 u)").build().query());

        // Aliased join group + top-level alias (in both orders) and sibling aliased join groups preserve local visibility.
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM (t1 AS u JOIN t2 ON u.id = t2.id) AS g JOIN t3 AS u ON g.id = u.id)",
                Dsl.PSC.select("1")
                        .from(ShadowOuterUser.class, "u")
                        .where("EXISTS (SELECT u.firstName FROM (t1 AS u JOIN t2 ON u.id = t2.id) AS g JOIN t3 AS u ON g.id = u.id)")
                        .build()
                        .query());
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM t3 AS u JOIN (t1 AS u JOIN t2 ON u.id = t2.id) AS g ON g.id = u.id)",
                Dsl.PSC.select("1")
                        .from(ShadowOuterUser.class, "u")
                        .where("EXISTS (SELECT u.firstName FROM t3 AS u JOIN (t1 AS u JOIN t2 ON u.id = t2.id) AS g ON g.id = u.id)")
                        .build()
                        .query());
        assertEquals(
                "SELECT 1 FROM users u WHERE EXISTS (SELECT 1 FROM (t1 AS u JOIN t2 ON u.first_name = t2.x) AS g1 JOIN (t3 AS u JOIN t4 ON u.first_name = t4.x) AS g2 ON g1.id = g2.id)",
                Dsl.PSC.select("1")
                        .from(ShadowOuterUser.class, "u")
                        .where("EXISTS (SELECT 1 FROM (t1 AS u JOIN t2 ON u.firstName = t2.x) AS g1 JOIN (t3 AS u JOIN t4 ON u.firstName = t4.x) AS g2 ON g1.id = g2.id)")
                        .build()
                        .query());

        // The first derived table inside a grouped join still declares its alias in this scope.
        for (final String table : List.of("(SELECT 1 AS first_name)", "((SELECT 1 AS first_name))",
                "((SELECT 1 AS first_name) UNION (SELECT 2 AS first_name))")) {
            final String join = "(" + table + " AS u JOIN t2 ON u.firstName = t2.x)";
            assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM " + join.replace("firstName", "first_name") + ")",
                    Dsl.PSC.select("1").from(ShadowOuterUser.class, "u").where("EXISTS (SELECT u.firstName FROM " + join + ")").build().query());
        }

        // Double-parenthesized compound derived table preserves local alias u.
        assertEquals("SELECT 1 FROM users u WHERE EXISTS (SELECT u.first_name FROM ((SELECT 1 AS first_name) UNION (SELECT 2 AS first_name)) AS u)",
                Dsl.PSC.select("1")
                        .from(ShadowOuterUser.class, "u")
                        .where("EXISTS (SELECT u.firstName FROM ((SELECT 1 AS firstName) UNION (SELECT 2 AS firstName)) AS u)")
                        .build()
                        .query());

        // Outer entity property named "not" must not leak mappedPath() into a nested query's afterOperand state.
        assertEquals("SELECT 1 FROM outer_not_tbl o WHERE EXISTS (SELECT 1 FROM t1 WHERE not d_esc = 1)",
                Dsl.PSC.select("1").from(OuterNotPropEntity.class, "o").where("EXISTS (SELECT 1 FROM t1 WHERE not dEsc = 1)").build().query());
    }

    @Table(name = "users", alias = "u")
    static class ShadowOuterUser {
        @Column("fname")
        private String firstName;

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }
    }

    @Test
    void testSpacedArrayIsSyntaxEvenWhenItMatchesAProperty() {
        assertEquals("aRRay [first_name]", SqlExpression.of("aRRay [firstName]").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("array [[first_name, last_name]]", SqlExpression.of("ARRAY [[firstName, lastName]]").toSql(NamingPolicy.SNAKE_CASE));
        final String sql = Dsl.PSC.select("array [firstName]", "array").from(ArrayProperty.class, "p").build().query();
        assertEquals("SELECT array [p.fname] AS \"array [firstName]\", p.arr_col AS \"array\" FROM array_properties p", sql);
    }

    @Test
    void testSpacedArrayIsAnAliasedNameOnSqlServerAndSqlite() {
        // Neither has an ARRAY constructor: "array [firstName]" is a column (or table) with a bracket-quoted alias.
        for (final String product : List.of("SQL Server", "SQLite")) {
            final Dsl dsl = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
            assertEquals("SELECT array [firstName] FROM t", dsl.select("array [firstName]").from("t").build().query());

            for (final String gap : List.of(" ", " /* c */ ", "\n")) {
                final String nested = "id IN (SELECT id FROM array" + gap + "[oI] WHERE [oI].id = 1)";
                final String expected = "SELECT id FROM t WHERE id IN (SELECT id FROM array [oI] WHERE [oI].id = 1)";
                assertEquals(expected, dsl.select("id").from("t").where(nested).build().query());
                assertEquals(expected, dsl.select("id").from("t").where(Filters.expr(nested)).build().query());
            }
            assertEquals("SELECT id FROM t WHERE a = E'x\\' AND id IN (SELECT id FROM array [oI])",
                    dsl.select("id").from("t").where("a = E'x\\' AND id IN (SELECT id FROM array [oI])").build().query());
            assertEquals("SELECT id FROM t WHERE id IN (SELECT id FROM array [oI]) AND a = E'x\\'",
                    dsl.select("id").from("t").where("id IN (SELECT id FROM array [oI]) AND a = E'x\\'").build().query());
            assertEquals("SELECT id FROM t WHERE id IN (SELECT array [firstName] FROM u)",
                    dsl.select("id").from("t").where(Filters.in("id", new SubQuery("u", List.of("array [firstName]"), null))).build().query());
        }

        // SQLite keeps a "--" comment that a lone '\r' does not end, and maps the text on each side of it.
        final Dsl sqlite = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("SQLite")).build());
        assertEquals("SELECT id FROM t WHERE a = 1 -- c\r x\nAND id IN (SELECT id FROM array [oI])",
                sqlite.select("id").from("t").where("a = 1 -- c\r x\nAND id IN (SELECT id FROM array [oI])").build().query());

        // The other targets have arrays or read no brackets as quotes, so the constructor stays.
        for (final String product : List.of("PostgreSQL", "H2")) {
            final Dsl dsl = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
            assertEquals("SELECT id FROM t WHERE x = f(array [first_name])", dsl.select("id").from("t").where("x = f(array [firstName])").build().query());
        }
    }

    @Table(name = "array_properties")
    static class ArrayProperty {
        @Column("arr_col")
        private String array;
        @Column("fname")
        private String firstName;

        public String getArray() {
            return array;
        }

        public void setArray(final String array) {
            this.array = array;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }
    }

    @Table(name = "outer_not_tbl", alias = "o")
    static class OuterNotPropEntity {
        @Column("not_flag")
        private boolean not;

        public boolean isNot() {
            return not;
        }

        public void setNot(final boolean not) {
            this.not = not;
        }
    }

    @Table(name = "events")
    public record Event(@Column("event_day") int day, @Column("created_on") String createdAt, @Column("separate") boolean distinct,
            @Column("origin") String from, @Column("duration") int interval, @Column("all_rows") int all) {
    }
}
