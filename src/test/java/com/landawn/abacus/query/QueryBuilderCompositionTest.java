package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.OperationType;

class QueryBuilderCompositionTest {

    @Nested
    class ProjectionBounds {
        @Test
        void testSingleSelectionWildcardOmitsInsertTargetList() {
            final Selection all = Selection.builder(Account.class).includedPropNames(List.of("*")).build();
            QueryTestSupport.assertSql("INSERT INTO dst SELECT * FROM src", List.of(), Dsl.PSC.select(all).into("dst").from("src").build());
            final Selection extra = Selection.builder(Account.class).includedPropNames(List.of("id")).build();
            final SqlBuilder mixed = Dsl.PSC.select(List.of(all, extra));
            assertThrows(IllegalArgumentException.class, () -> mixed.into("dst"));
            final SP fresh = Dsl.PSC.select(List.of(all, extra)).from("src").build();
            QueryTestSupport.assertSql("SELECT *, id AS \"id\" FROM src", List.of(), fresh);
            assertEquals(fresh, mixed.from("src").build());
        }

        @Test
        void testProtectedMultiSelectNormalizesClassAliasesBeforeRendering() {
            class DirectBuilder extends SqlBuilder {
                DirectBuilder(final List<Selection> selections) {
                    super(Dsl.PSC.sqlDialect());
                    checkMultiSelects(selections);
                    _op = OperationType.QUERY;
                    _multiSelects = selections;
                }
            }

            for (final String padding : List.of("\u000b", "\f", "\u2028", "\u2029", " \t")) {
                final Selection selection = Selection.builder(Account.class).classAlias(padding + "acct" + padding).includedPropNames(List.of("id")).build();
                final List<Selection> selections = List.of(selection);
                final String expected = Dsl.PSC.select(selections).from("account").build().query();
                assertTrue(expected.contains("\"acct.id\""), expected);
                assertEquals(expected, new DirectBuilder(selections).from("account").build().query());
                assertEquals(padding + "acct" + padding, selection.classAlias());
            }
            for (final String invalid : List.of("ac\u2028ct", "\nacct", "acct\r", "\u0085acct")) {
                final Selection selection = Selection.builder(Account.class).classAlias(invalid).build();
                assertThrows(IllegalArgumentException.class, () -> SqlBuilder.checkMultiSelects(List.of(selection)));
            }
        }

        @Test
        void testDefaultProjectionBoundExcludesLargeTail() throws ReflectiveOperationException {
            final String tail = "x".repeat(65536);
            final SqlBuilder builder = Dsl.PSB.select(Map.of("coalesce(id, 0)", "resultId"))
                    .from("t")
                    .where("payload = '" + tail + "'")
                    .union("SELECT id FROM u");
            assertTrue(projectionEnd(builder) < 100);
            assertTrue(builder.orderBy("resultId").build().query().endsWith(" ORDER BY \"resultId\""));
        }

        @Test
        void testProjectionBoundPreservesCustomAndAmbiguousPrefixes() throws ReflectiveOperationException {
            final Dsl custom = Dsl
                    .forDialect(Dsl.PSB.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator(" FROM ").build()).build());
            final SqlBuilder configured = custom.select(Map.of("id", "resultId")).from("t").union("SELECT id FROM u");
            assertEquals(configured._sb.length(), projectionEnd(configured));
            configured.build();

            for (final String prefix : List.of("$$ FROM $$ AS x", "'\\' AS x", "[field] AS x")) {
                final SqlBuilder builder = Dsl.PSB.select(prefix, "id").from("t").union("SELECT id, id FROM u");
                assertEquals(builder._sb.indexOf(" FROM t UNION") + 5, projectionEnd(builder), prefix);
                builder.build();
            }
            final SqlBuilder commented = Dsl.PSB.select("id").selectModifier("/* kept */").from("t").union("SELECT id FROM u");
            assertEquals(commented._sb.indexOf(" FROM t UNION") + 5, projectionEnd(commented));
            commented.build();

            // A late modifier moves the first FROM. A later operand's modifier must not move that boundary again.
            final SqlBuilder late = Dsl.PSC.select("displayName").from("t").distinct().unionSelect(List.of("name")).from("u").distinct();
            assertEquals(late._sb.indexOf(" FROM t UNION") + 5, projectionEnd(late));
            assertEquals(Set.of("displayName"), resultLabels(late));
            assertTrue(late.orderBy("displayName").build().query().endsWith(" ORDER BY \"displayName\""));
        }

        @Test
        void testLowercaseFromBoundsIndependentProjection() throws ReflectiveOperationException {
            for (final String from : List.of("FROM", "from", "FrOm", "fRoM")) {
                final SqlBuilder builder = Dsl.PSB.select(Map.of("coalesce(id, 0)", "result"))
                        .from("t")
                        .where("payload = '" + "x".repeat(65536) + "'")
                        .union("SELECT id FROM u");
                final int start = builder._sb.indexOf(" FROM t") + 1;
                builder._sb.replace(start, start + 4, from);
                final String prefix = "SELECT coalesce(id, 0) AS \"result\" " + from;
                try {
                    assertEquals(prefix.length(), projectionEnd(builder));
                    assertEquals(Set.of("result"), resultLabels(builder));
                } finally {
                    builder.build();
                }
            }

            for (final String sql : List.of("SELECT " + "x".repeat(65536), "SELECT xfrom AS result", "SELECT \"from\" AS result",
                    "SELECT (id from t) AS result", "SELECT id AS result from_table", "SELECT id AS result FROM")) {
                final SqlBuilder builder = rawProjection(Dsl.PSB, sql);
                try {
                    assertEquals(sql.length(), projectionEnd(builder));
                } finally {
                    builder.build();
                }
            }
        }

        @Test
        void testProjectionBoundIgnoresFromInPrefixInsertedByExtension() throws ReflectiveOperationException {
            final SqlBuilder builder = Dsl.PSC.select("id").from("t");
            // A subclass can update the protected SELECT position, but not the private projection boundary.
            // Put a different " FROM " at the saved offset to exercise the range check, not the spelling check.
            final String prefix = "/*prefixx FROM */ ";
            assertEquals(builder._sb.indexOf(" FROM "), prefix.indexOf(" FROM "));
            builder._sb.insert(0, prefix);
            builder._selectKeywordEndIdx += prefix.length();
            builder.union("SELECT id FROM u");
            assertEquals(builder._sb.length(), projectionEnd(builder));
            assertEquals(prefix + "SELECT id FROM t UNION SELECT id FROM u ORDER BY id", builder.orderBy("id").build().query());
        }
    }

    @Nested
    class ResultLabels {
        @Test
        void testDecimalPointContextPreservesQualification() throws ReflectiveOperationException {
            final List<Dsl> dsls = new ArrayList<>(List.of(Dsl.PSB));
            for (final String separator : List.of(".", ". ", " . ", ". \u001c")) {
                dsls.add(Dsl.forDialect(
                        Dsl.PSB.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator(separator).build()).build()));
            }

            for (final Dsl dsl : dsls) {
                for (final String operand : List.of("1. ", "10.\t", "-1./*kept*/", "1. /*kept*/ ", "1. \u001c ")) {
                    final SqlBuilder builder = rawProjection(dsl,
                            "SELECT-- Keep comments\nid AS head, " + operand + "IS NOT DISTINCT FROM 2 AS result, y AS later FROM t");
                    try {
                        assertEquals(Set.of("head", "result", "later"), resultLabels(builder), operand);
                    } finally {
                        builder.build();
                    }
                }

                for (final String operand : List.of("q. ", "q . ", "q1. ", "q.1. ", "q . 1. ", "\"1\". ", "1 . ", "1 /*kept*/ . ")) {
                    final SqlBuilder builder = rawProjection(dsl,
                            "SELECT-- Keep comments\nid AS head, " + operand + "IS DISTINCT FROM t AS late, y AS after FROM u");
                    try {
                        assertEquals(Set.of("head"), resultLabels(builder), operand);
                    } finally {
                        builder.build();
                    }
                }
            }
        }

        @Test
        void testDistinctFromTokenBoundariesAndRetainedComments() throws ReflectiveOperationException {
            final List<Dsl> dsls = new ArrayList<>(List.of(Dsl.PSB));
            for (final String separator : List.of(".", ". ", " . ", ". \u001c", "::", "IS NOT", "IS DISTINCT", "NOT DISTINCT", "IS NOT DISTINCT",
                    "IS \t NOT")) {
                dsls.add(Dsl.forDialect(
                        Dsl.PSB.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator(separator).build()).build()));
            }

            for (final Dsl dsl : dsls) {
                for (final String operator : List.of("IS DISTINCT FROM", "IS NOT DISTINCT FROM", "Is NoT DiStInCt FrOm", "IS \t NOT DISTINCT FROM",
                        "IS /*one*/ NOT /*two*/ DISTINCT /*three*/ FROM", "IS/*one*/NOT /*two*/ DISTINCT/*three*/FROM", "IS -- comment\n DISTINCT FROM")) {
                    final SqlBuilder builder = rawProjection(dsl, "SELECT-- Keep comments\na " + operator + " b AS result, y AS later FROM t");
                    try {
                        assertEquals(Set.of("result", "later"), resultLabels(builder), operator);
                    } finally {
                        builder.build();
                    }
                }

                for (final String prefix : List.of("\"IS\" DISTINCT", "IS \"NOT\" DISTINCT", "IS \"DISTINCT\"", "q.IS DISTINCT", "q. IS DISTINCT",
                        "q. \u001c IS DISTINCT", "q . /*kept*/ IS DISTINCT", "IS (NOT) DISTINCT", "IS NOT, DISTINCT", "IS NOT + DISTINCT", "IS\u000bDISTINCT",
                        "IS\u001cDISTINCT")) {
                    final SqlBuilder builder = rawProjection(dsl, "SELECT-- Keep comments\nid AS head, " + prefix + " FROM t AS late, y AS after FROM u");
                    try {
                        assertEquals(Set.of("head"), resultLabels(builder), prefix);
                    } finally {
                        builder.build();
                    }
                }
            }

            for (final char blank : new char[] { '\u000b', '\u001c', '\u001d', '\u001e', '\u001f' }) {
                final SqlBuilder builder = rawProjection(Dsl.PSB, "SELECT a IS NOT DISTINCT " + blank + " FROM b AS result, y AS later FROM t");
                try {
                    assertEquals(Set.of("result", "later"), resultLabels(builder));
                } finally {
                    builder.build();
                }
            }

            final SqlBuilder commented = rawProjection(Dsl.PSB,
                    "SELECT-- Keep comments\na IS /*kept*/ DISTINCT FROM b AS result, id AS /*kept*/ hidden, y AS later FROM t");
            try {
                assertEquals(Set.of("result", "later"), resultLabels(commented));
            } finally {
                commented.build();
            }
        }

        @Test
        void testCompoundOrderByKeepsLabelsAfterDecimalOperands() throws ReflectiveOperationException {
            final List<Dsl> dsls = new ArrayList<>(List.of(Dsl.PSC));
            for (final String separator : List.of(".", ". ", " . ", ". \u001c", "+1.", "-1.", "IS NOT DISTINCT")) {
                dsls.add(Dsl.forDialect(
                        Dsl.PSC.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator(separator).build()).build()));
            }

            for (final Dsl dsl : dsls) {
                for (final String operand : List.of("1.", "10.", "0.", "0001.", "+1.", "-1.", "123456789012345678901234567890.", "1.0", "(1.)")) {
                    for (final String operator : List.of("IS DISTINCT FROM", "IS NOT DISTINCT FROM", "is distinct from", "is not distinct from")) {
                        final String expression = operand + " " + operator + " 2";
                        final Map<String, String> columns = new LinkedHashMap<>();
                        columns.put(expression, "resultFlag");
                        columns.put("y", "firstName");
                        final SqlBuilder builder = dsl.select(columns).from("t").where(Filters.eq("active", 42)).union("SELECT true, y FROM u");
                        final Set<?> labels = resultLabels(builder);
                        final SP result = builder.orderBy("resultFlag", "firstName").build();
                        assertEquals(Set.of("resultFlag", "firstName"), labels, expression);
                        assertTrue(result.query().endsWith(" ORDER BY \"resultFlag\", \"firstName\""), result.query());
                        assertEquals(List.of(42), result.parameters());
                    }
                }
            }
        }

        @Test
        void testCompoundOrderByKeepsLabelsAfterDistinctFromOperators() throws ReflectiveOperationException {
            final Dsl pg = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build());
            for (final Dsl dsl : List.of(Dsl.PSC, pg)) {
                for (final String expression : List.of("a IS DISTINCT FROM b", "a IS NOT DISTINCT FROM b", "a is distinct from b", "a is not distinct from b",
                        "(a + 1) IS DISTINCT FROM (SELECT b FROM u)", "CASE WHEN a IS DISTINCT FROM b THEN 1 ELSE 0 END",
                        "a IS DISTINCT FROM b IS NOT DISTINCT FROM c")) {
                    final Map<String, String> columns = new LinkedHashMap<>();
                    columns.put(expression, "resultFlag");
                    columns.put("firstName", "firstName");
                    final SqlBuilder builder = dsl.select(columns).from("t").where(Filters.eq("active", 42)).union("SELECT false, first_name FROM u");
                    assertEquals(builder._sb.indexOf(" FROM t WHERE") + 5, projectionEnd(builder), expression);
                    assertEquals(Set.of("resultFlag", "firstName"), resultLabels(builder), expression);
                    final SP result = builder.orderBy("resultFlag", "firstName").build();
                    assertTrue(result.query().endsWith(" ORDER BY \"resultFlag\", \"firstName\""), result.query());
                    assertEquals(List.of(42), result.parameters());
                }
            }
        }

        @Test
        void testCompoundResultLabelsUnescapeDoubledDelimiters() throws ReflectiveOperationException {
            final SqlBuilder builder = rawProjection(Dsl.PSC, "SELECT id AS \"a\"\"b\", price AS amount FROM t UNION SELECT id, price FROM u");
            try {
                assertEquals(Set.of("a\"b", "amount"), resultLabels(builder));
            } finally {
                builder.releaseResources();
            }
            final SqlBuilder simple = Dsl.PSC.select("id").from("t");
            try {
                assertEquals(Set.of(), resultLabels(simple));
            } finally {
                simple.releaseResources();
            }
        }
    }

    @Nested
    class BuilderOwnership {
        @Test
        void testAConsumedChildCannotChangeItsPublishedPlaceholderNames() {
            final SqlBuilder child = Dsl.NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SubQuerySnapshot snapshot = child.buildSubQuery();
            final SqlBuilder parent = Dsl.NSC.select("id").from("u").where(Filters.eq("name", "a"));
            assertThrows(IllegalStateException.class, () -> parent.seedNamedParameterOccurrences(child));
            assertThrows(IllegalArgumentException.class, () -> parent.adoptNamedParameterOccurrences(parent));
            assertEquals(Set.of("id"), snapshot.generatedNamedParameterNames);
            final SP result = parent.append(Criteria.builder().union(snapshot).build()).build();
            assertEquals("SELECT id FROM u WHERE name = :name UNION SELECT id FROM t WHERE id = :id", result.query());
            assertEquals(List.of("a", 1), result.parameters());
        }

        @Test
        void testRecursiveBuildCannotConsumeAStagedUpdate() {
            final AtomicReference<SqlBuilder> current = new AtomicReference<>();
            final Dsl dsl = Dsl.forDialect(Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
                final SqlBuilder builder = current.getAndSet(null);
                if (builder != null) {
                    assertThrows(IllegalStateException.class, builder::build);
                }
                sql.append(':').append(name);
            }).build());
            final SqlBuilder builder = dsl.update(Account.class);
            current.set(builder);
            final SP result = builder.build();
            assertNull(current.get());
            assertEquals(Dsl.NSC.update(Account.class).build(), result);
            assertThrows(IllegalStateException.class, builder::build);
        }

        @Test
        void testANestedTerminalCallCannotRecycleTheBufferOfAnActiveMutation() {
            final SqlBuilder builder = Dsl.NSC.select("id").from("t");
            assertThrows(IllegalStateException.class, () -> builder.mutateAtomically(() -> {
                builder.where(Filters.eq("id", 7));
                builder.toSubQuery();
            }));
            assertEquals("SELECT id FROM t WHERE id = :id", builder.where(Filters.eq("id", 9)).build().query());
        }

        @Test
        void testSubclassMetadataIsDetachedWhenASnapshotIsPublished() {
            final SqlBuilder child = new SqlBuilder(Dsl.NSC.sqlDialect()) {
            };
            child._op = OperationType.QUERY;
            child._propOrColumnNames = List.of("id");
            final SubQuerySnapshot snapshot = child.from("u").where(Filters.eq("id", 2)).buildSubQuery();
            final int originalHash = snapshot.hashCode();
            child._namedParameterNameOccurrences.clear();
            child._generatedNamedParameterNames.clear();
            child._renderedNamedParameterTokens.put("id", "@id");
            assertEquals(originalHash, snapshot.hashCode());
            final SP sp = Dsl.NSC.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.exists(snapshot))).build();
            assertEquals("SELECT id FROM t WHERE (id = :id) AND (EXISTS (SELECT id FROM u WHERE id = :id_2))", sp.query());
            assertEquals(List.of(1, 2), sp.parameters());
        }

        @Test
        void testNamedHandlerCannotConsumeBuilderDuringWhere() {
            final AtomicReference<SqlBuilder> current = new AtomicReference<>();
            final Dsl dsl = Dsl.forDialect(Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
                final SqlBuilder builder = current.getAndSet(null);
                if (builder != null) {
                    builder.build();
                }
                sql.append(':').append(name);
            }).build());
            final SqlBuilder builder = dsl.select("id").from("t");
            current.set(builder);
            assertThrows(IllegalStateException.class, () -> builder.where(Filters.eq("id", 1)));
            final SP result = builder.where(Filters.eq("id", 2)).build();
            assertEquals("SELECT id FROM t WHERE id = :id", result.query());
            assertEquals(List.of(2), result.parameters());
        }
    }

    @Nested
    class NameCollisions {
        @Test
        @SuppressWarnings("unchecked")
        void testCollisionIntervalsAvoidRepeatedSearchesAndKeepExactNames() throws ReflectiveOperationException {
            final int n = 128;
            for (final SqlPolicy policy : List.of(SqlPolicy.NAMED_SQL, SqlPolicy.IBATIS_SQL)) {
                final Dsl dsl = Dsl.forDialect(Dsl.NSB.sqlDialect().toBuilder().sqlPolicy(policy).build());
                final SqlBuilder parent = dsl.select("id").from("t").where(denseParent(n));
                final Field field = AbstractQueryBuilder.class.getDeclaredField("_generatedNamedParameterNames");
                field.setAccessible(true);
                final CountingSet names = new CountingSet((Set<String>) field.get(parent));
                field.set(parent, names);
                final SP result = parent.union(dsl.select("id").from("u").where(repeated(n))).build();
                final List<String> expectedNames = new ArrayList<>();
                final List<Integer> expectedValues = new ArrayList<>();
                for (int i = 2; i <= 2 * n; i++) {
                    expectedNames.add("id_" + i);
                    expectedValues.add(i);
                }
                for (int i = 1; i <= n; i++) {
                    expectedNames.add(i == 1 ? "id" : "id_" + (3 * n + 1 - i));
                    expectedValues.add(i - 1);
                }
                assertEquals(expectedNames, ParsedSql.parse(result.query(), null).namedParameters());
                assertEquals(expectedValues, result.parameters());
                assertTrue(names.lookups < 16L * n, "Repeated occupied-range scans: " + names.lookups);
            }
        }

        @Test
        void testOverflowFallsBackWithoutChangingNames() {
            final List<Condition> parentConditions = new ArrayList<>(List.of(Filters.eq("id", -1)));
            for (int i = 12; i >= 0; i--) {
                parentConditions.add(Filters.eq("id_" + (Integer.MAX_VALUE - i), i));
            }
            final SqlBuilder parent = Dsl.NSB.select("id").from("t").where(Filters.and(parentConditions));
            parent._namedParameterNameOccurrences.put("id", Integer.MAX_VALUE - 15);
            final SP result = parent.union(Dsl.NSB.select("id").from("u").where(repeated(3))).build();
            assertTrue(result.query().contains(":id_" + (Integer.MAX_VALUE - 14)));
            assertTrue(result.query().contains(":id_" + (Integer.MAX_VALUE - 13)));
            assertTrue(result.query().contains(":id_" + Integer.MIN_VALUE));
            assertEquals(17, result.parameters().size());
        }

        @Test
        void testCustomHandlerOrderAndFailureRetryRemainUnchanged() {
            final List<String> calls = new ArrayList<>();
            final AtomicBoolean fail = new AtomicBoolean(false);
            final Dsl dsl = Dsl.forDialect(Dsl.NSB.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
                calls.add(name);
                if (fail.get() && name.equals("id_35")) {
                    throw new IllegalArgumentException("planned handler failure");
                }
                sql.append('@').append(name);
            }).build());
            final SqlBuilder parent = dsl.select("id").from("t").where(denseParent(16));
            calls.clear();
            fail.set(true);
            assertThrows(IllegalArgumentException.class, () -> parent.union(Dsl.NSB.select("id").from("u").where(repeated(16))));
            assertEquals(List.of("id_33", "id_34", "id_35"), calls);
            calls.clear();
            fail.set(false);
            final SP result = parent.union(Dsl.NSB.select("id").from("u").where(repeated(16))).build();
            final List<String> expectedCalls = new ArrayList<>();
            for (int i = 33; i <= 47; i++) {
                expectedCalls.add("id_" + i);
            }
            expectedCalls.add("id");
            assertEquals(expectedCalls, calls);
            assertEquals(47, result.parameters().size());
            assertTrue(result.query().contains("id = @id"));
        }

        @Test
        void testCustomPlaceholderTokensCannotConsistOfPaddingAlone() {
            for (final String padding : List.of(" \t\n", "\u00a0\u2007\u202f", "\u007f")) {
                final Dsl dsl = Dsl.forDialect(Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
                    if ("valid".equals(name)) {
                        sql.append(' ').append(':').append(name).append(' ');
                    } else {
                        sql.append(padding);
                    }
                }).build());
                final SqlBuilder parent = dsl.select("id").from("t");
                assertThrows(IllegalStateException.class, () -> parent.where(Filters.eq("id", 1)));
                assertThrows(IllegalStateException.class, () -> parent.where(Filters.exists(new SubQuery("SELECT id FROM u WHERE id = ?", List.of(2)))));
                final SubQuery child = Dsl.NSC.select("id").from("u").where(Filters.eq("id", 3)).toSubQuery();
                assertThrows(IllegalStateException.class, () -> parent.where(Filters.exists(child)));
                final SP result = parent.where(Filters.eq("valid", 4)).build();
                assertEquals("SELECT id FROM t WHERE valid =  :valid ", result.query());
                assertEquals(List.of(4), result.parameters());
            }
        }

        @Test
        void testFreedLowerSuffixesRemainAvailable() {
            final SP result = Dsl.NSB.select("id").from("t").where(Filters.eq("id", -1)).union(Dsl.NSB.select("id").from("u").where(repeated(32))).build();
            final List<String> expectedNames = new ArrayList<>(List.of("id"));
            for (int i = 2; i <= 33; i++) {
                expectedNames.add("id_" + i);
            }
            assertEquals(expectedNames, ParsedSql.parse(result.query(), null).namedParameters());
        }

        @Test
        void testLastAvailableSuffixIsUsedBeforeOverflow() {
            final List<Condition> occupied = new ArrayList<>(List.of(Filters.eq("id", 0)));
            for (int i = 1; i <= 10; i++) {
                occupied.add(Filters.eq("id_" + (Integer.MAX_VALUE - i), i));
            }
            final SqlBuilder parent = Dsl.NSB.select("id").from("t").where(Filters.and(occupied));
            // Model a near-exhausted counter without generating billions of bindings.
            parent._namedParameterNameOccurrences.put("id", Integer.MAX_VALUE - 12);
            final SP result = parent.union(Dsl.NSB.select("id").from("u").where(repeated(2))).build();
            final List<String> names = ParsedSql.parse(result.query()).namedParameters();
            assertEquals(List.of("id_" + (Integer.MAX_VALUE - 11), "id_" + Integer.MAX_VALUE), names.subList(11, 13));
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0, 1), result.parameters());
        }
    }

    @Nested
    class SnapshotBindings {
        @SuppressWarnings("deprecation")
        @Test
        void testComposedQueriesRenameOnlyLiveBindingsPastDollarQuotedText() {
            for (final Dsl base : List.of(NSC, Dsl.MSC)) {
                final String first = base == NSC ? ":id" : "#{id}";
                final String second = base == NSC ? ":id_2" : "#{id_2}";
                for (final Dsl dsl : List.of(base, dialect(base, "PostgreSQL"), dialect(base, "H2"))) {
                    for (final String literal : List.of("$$it's$$", "$$" + first + "$$", "$$a ' " + first + "$$")) {
                        final String child = "SELECT " + literal + " AS title FROM u WHERE id = " + second;
                        assertSql("SELECT title FROM t WHERE id = " + first + " UNION " + child, List.of(1, 2),
                                dsl.select("title")
                                        .from("t")
                                        .where(Filters.eq("id", 1))
                                        .union(dsl.select(literal + " AS title").from("u").where(Filters.eq("id", 2)))
                                        .build());

                        final SubQuery snapshot = dsl.select(literal + " AS title").from("u").where(Filters.eq("id", 2)).toSubQuery();
                        assertSql("SELECT title FROM t WHERE (id = " + first + ") AND (title IN (" + child + "))", List.of(1, 2),
                                dsl.select("title").from("t").where(Filters.and(Filters.eq("id", 1), Filters.in("title", snapshot))).build());
                        assertSql("SELECT title FROM t WHERE id = " + first + " UNION " + child, List.of(1, 2),
                                dsl.select("title").from("t").append(Criteria.builder().where(Filters.eq("id", 1)).union(snapshot).build()).build());
                    }
                }
            }
        }

        @Test
        void testGrowingNameMapDuringAFailedMutationDoesNotChangeChildRenames() {
            for (final Dsl dsl : List.of(NSC, Dsl.MSC)) {
                final AbstractQueryBuilder.SP direct = composedWithOverlappingNames(dsl, false);
                final AbstractQueryBuilder.SP retried = composedWithOverlappingNames(dsl, true);
                assertEquals(direct.query(), retried.query());
                assertEquals(List.of(0, 1, 2, 3), retried.parameters());
                assertEquals(4, ParsedSql.parse(retried.query()).namedParameters().stream().distinct().count());
            }
        }

        @Test
        void testHashOperatorsDoNotHideChildParameterRenames() {
            for (final Dsl base : List.of(NSC, Dsl.MSC)) {
                final String first = base == NSC ? ":id" : "#{id}";
                final String second = base == NSC ? ":id_2" : "#{id_2}";
                for (final Dsl dsl : List.of(base, dialect(base, "PostgreSQL"))) {
                    final List<String> expressions = dsl == base ? List.of("p ## line")
                            : List.of("p ## line", "flags # 2", "flags#mask", "flags #mask", "flags # mask");
                    for (final String expression : expressions) {
                        final Condition clause = Filters.and(Filters.expr(expression + " = 0"), Filters.eq("id", 2));
                        final String child = "SELECT id FROM u WHERE (" + expression + " = 0) AND (id = " + second + ")\n";
                        assertSql("SELECT id FROM t WHERE id = " + first + " UNION " + child, List.of(1, 2),
                                dsl.select("id").from("t").where(Filters.eq("id", 1)).union(dsl.select("id").from("u").where(clause)).build());
                        final SubQuery snapshot = dsl.select("id").from("u").where(clause).toSubQuery();
                        assertSql("SELECT id FROM t WHERE (id = " + first + ") AND (EXISTS (" + child + "))", List.of(1, 2),
                                dsl.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.exists(snapshot))).build());
                    }
                }
            }
        }

        @Test
        void testChildRenamesKeepLiteralPathsAndEvenBackslashesIntact() {
            final String paths = "path = 'C:\\x' OR path = 'D:\\\\' OR description = ':id'";
            final SqlBuilder child = Dsl.NSC.select("id").from("a").where(Filters.eq("id", 2)).append("AND (" + paths + ")");
            final AbstractQueryBuilder.SP result = Dsl.NSC.select("id").from("b").where(Filters.eq("id", 1)).union(child).build();
            assertEquals("SELECT id FROM b WHERE id = :id UNION SELECT id FROM a WHERE id = :id_2 AND (" + paths + ")", result.query());
            assertEquals(List.of(1, 2), result.parameters());
        }

        @Test
        void testDisjointUnionChildPublishesNamesForLaterOperands() {
            final SP result = Dsl.NSC.select("id")
                    .from("a")
                    .where(Filters.eq("region", "US"))
                    .unionAll(Dsl.NSC.select("id").from("b").where(Filters.eq("status", 1)))
                    .unionAll(Dsl.NSC.select("id").from("c").where(Filters.eq("status", 2)))
                    .build();
            QueryTestSupport.assertSql("SELECT id FROM a WHERE region = :region UNION ALL SELECT id FROM b WHERE status = :status"
                    + " UNION ALL SELECT id FROM c WHERE status = :status_2", List.of("US", 1, 2), result);
        }

        @Test
        void testSelfSeedingAndCollidingCustomTokens() {
            final SqlBuilder query = Dsl.NSC.select("*").from("u").where(Filters.eq("id", 1));
            assertThrows(IllegalArgumentException.class, () -> query.seedNamedParameterOccurrences(query));
            assertEquals("SELECT * FROM u WHERE id = :id", query.build().query());

            final Dsl custom = Dsl.forDialect(Dsl.NSC.sqlDialect()
                    .toBuilder()
                    .namedParameterHandler((sql, name) -> sql.append('@').append(name.endsWith("_2") ? name : "shared"))
                    .build());
            final var predicate = Filters.and(Filters.eq("a", 1), Filters.eq("b", 2));
            final String sql = custom.select("*").from("t").where(predicate).union(custom.select("*").from("u").where(predicate)).build().query();
            assertTrue(sql.endsWith("WHERE (a = @a_2) AND (b = @a_2)"), sql);
        }

        @Test
        void testRollbackAfterSnapshotRenamingLeavesNoCachedState() {
            final SubQuery snapshot = Dsl.NSB.select("id").from("u").where(repeated(32)).toSubQuery();
            final Condition valid = Filters.and(denseParent(32), Filters.exists(snapshot), Filters.exists(snapshot));
            final Condition unsupported = new Condition() {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }

                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    throw new AssertionError("Unsupported dispatch");
                }
            };
            final SqlBuilder retry = Dsl.NSB.select("id").from("t");
            assertThrows(IllegalArgumentException.class, () -> retry.where(Filters.and(valid, unsupported)));
            final SP retried = retry.where(valid).build();
            final SP fresh = Dsl.NSB.select("id").from("t").where(valid).build();
            assertEquals(fresh.query(), retried.query());
            assertEquals(fresh.parameters(), retried.parameters());
        }

        @Test
        void testSeededChildWithoutBindingsStillRequiresCompatibleNamingState() {
            final SqlBuilder named = Dsl.NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder child = Dsl.NSC.select("id").from("u");
            final SqlBuilder parent = Dsl.PSC.select("id").from("v");
            try {
                named.seedNamedParameterOccurrences(child);
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> parent.union(child));
                assertTrue(failure.getMessage().contains("same SQL policy"), failure.getMessage());
                QueryTestSupport.assertSql("SELECT id FROM v UNION SELECT id FROM u", List.of(), parent.union("SELECT id FROM u").build());
            } finally {
                named.releaseResources();
                child.releaseResources();
                parent.releaseResources();
            }
        }

        @Test
        void testSeedingCopiesInheritedNamesAndCustomTokens() {
            final SqlBuilder outer = Dsl.NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder middle = Dsl.NSC.select("id").from("u");
            final Dsl custom = Dsl.forDialect(Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name)).build());
            final SqlBuilder inner = custom.select("id").from("v");
            final SqlBuilder positional = Dsl.PSC.select("id").from("w");
            try {
                outer.seedStructuredNamedParameterOccurrences(middle);
                middle.where(Filters.eq("id", 2));
                middle.seedNamedParameterOccurrences(inner);
                inner.where(Filters.eq("id", 3));
                inner.seedNamedParameterOccurrences(positional);
                assertEquals(Map.of("id_3", "@id_3"), positional._renderedNamedParameterTokens);
                QueryTestSupport.assertSql("SELECT id FROM w WHERE id = ?", List.of(4), positional.where(Filters.eq("id", 4)).build());
                QueryTestSupport.assertSql("SELECT id FROM v WHERE id = @id_3", List.of(3), inner.build());
                QueryTestSupport.assertSql("SELECT id FROM u WHERE id = :id_2", List.of(2), middle.build());
                QueryTestSupport.assertSql("SELECT id FROM t WHERE id = :id", List.of(1), outer.build());
            } finally {
                positional.releaseResources();
                inner.releaseResources();
                middle.releaseResources();
                outer.releaseResources();
            }
        }

        @Test
        void testSnapshotMergesCheckGeneratedNamesInStructuredAncestors() {
            for (final SqlPolicy policy : List.of(SqlPolicy.NAMED_SQL, SqlPolicy.IBATIS_SQL)) {
                final Dsl dsl = Dsl.forDialect(Dsl.NSC.sqlDialect().toBuilder().sqlPolicy(policy).build());
                final SubQuery snapshot = dsl.select("id").from("leaf").where(Filters.and(Filters.eq("id", 1), Filters.eq("id", 2))).toSubQuery();
                final SubQuery nested = new SubQuery("mid", "id", Filters.exists(snapshot));
                for (final boolean collision : List.of(false, true, false)) {
                    final String first = collision ? "id_2" : "flag";
                    final String second = collision ? "id_3" : "id_2";
                    final String last = collision ? "id_4" : "id_3";
                    final SP result = dsl.select("id").from("t").where(Filters.and(Filters.eq(first, 0), Filters.exists(nested), Filters.eq("id", 3))).build();
                    final String sql = "SELECT id FROM t WHERE (" + first + " = :" + first
                            + ") AND (EXISTS (SELECT id FROM mid WHERE EXISTS (SELECT id FROM leaf WHERE (id = :id) AND (id = :" + second + ")))) AND (id = :"
                            + last + ")";
                    assertEquals(policy == SqlPolicy.NAMED_SQL ? sql : sql.replaceAll(":([a-z_0-9]+)", "#{$1}"), result.query());
                    assertEquals(List.of(0, 1, 2, 3), result.parameters());
                }
            }
        }

        @Test
        void testSubclassChildInheritsNamesFromEveryAncestorDuringUnion() {
            final SqlBuilder outer = Dsl.NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder middle = Dsl.NSC.select("id").from("u");
            final SqlBuilder child = new SqlBuilder(Dsl.NSC.sqlDialect()) {
            };
            try {
                outer.seedStructuredNamedParameterOccurrences(middle);
                child._op = OperationType.QUERY;
                child._propOrColumnNames = List.of("id");
                child.from("v").where(Filters.eq("id", 2));
                QueryTestSupport.assertSql("SELECT id FROM u UNION SELECT id FROM v WHERE id = :id_2", List.of(2), middle.union(child).build());
                QueryTestSupport.assertSql("SELECT id FROM t WHERE id = :id", List.of(1), outer.build());
            } finally {
                child.releaseResources();
                middle.releaseResources();
                outer.releaseResources();
            }
        }

        @Test
        void testOracleAlternativeQuotesPreserveMarkerTextWhenRenamingNestedBindings() {
            for (final Dsl dsl : List.of(NSC, dialect(NSC, "Oracle"))) {
                // An ordinary quote scan would see both marker names between the two apostrophes.
                for (final String literal : List.of("q'[it's :param :label Jane's]'", "nQ'<it's :param :label Jane's>'")) {
                    final SubQuery raw = new SubQuery("SELECT " + literal + " FROM details WHERE customer_id = ?", List.of(22));
                    final SubQuery child = dsl.select("id").from("nested").where(Filters.and(Filters.exists(raw), Filters.eq("label", 33))).toSubQuery();
                    final AbstractQueryBuilder.SP result = dsl.select("id")
                            .from("owner")
                            .where(Filters.and(Filters.eq("param", 11), Filters.eq("label", 14), Filters.exists(child)))
                            .build();

                    assertSql("SELECT id FROM owner WHERE (param = :param) AND (label = :label) AND (EXISTS (SELECT id FROM nested WHERE (EXISTS (SELECT "
                            + literal + " FROM details WHERE customer_id = :param_2)) AND (label = :label_2)))", List.of(11, 14, 22, 33), result);
                    assertEquals(List.of("param", "label", "param_2", "label_2"), ParsedSql.parse(result.query()).namedParameters());
                }
            }
        }

        @Test
        void testRenameSkipsLiteralColonsAndIncompleteMyBatisMarkers() {
            final SqlBuilder named = Dsl.NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder json = Dsl.NSC.select("JSON_OBJECT('key' : value)").from("u").where(Filters.eq("id", 2));
            QueryTestSupport.assertSql("SELECT id FROM t WHERE id = :id UNION SELECT JSON_OBJECT('key' : value) FROM u WHERE id = :id_2", List.of(1, 2),
                    named.union(json).build());

            final SqlBuilder myBatis = Dsl.MSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder incomplete = Dsl.MSC.select("x = #{open").from("s").where(Filters.eq("id", 2));
            QueryTestSupport.assertSql("SELECT id FROM t WHERE id = #{id} UNION SELECT x = #{open FROM s WHERE id = #{id_2}", List.of(1, 2),
                    myBatis.union(incomplete).build());
        }
    }

    private static Condition denseParent(final int n) {
        final List<Condition> conditions = new ArrayList<>();
        for (int i = 2; i <= 2 * n; i++) {
            conditions.add(Filters.eq("id_" + i, i));
        }
        return Filters.and(conditions);
    }

    private static int projectionEnd(final SqlBuilder builder) throws ReflectiveOperationException {
        final Method method = AbstractQueryBuilder.class.getDeclaredMethod("firstOperandProjectionEnd");
        method.setAccessible(true);
        return (int) method.invoke(builder);
    }

    private static SqlBuilder rawProjection(final Dsl dsl, final String sql) {
        final SqlBuilder builder = dsl.select("id").from("t").union("SELECT id FROM u");
        builder._sb.setLength(0);
        builder._sb.append(sql);
        return builder;
    }

    private static Condition repeated(final int n) {
        final List<Condition> conditions = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            conditions.add(Filters.eq("id", i));
        }
        return Filters.and(conditions);
    }

    private static Set<?> resultLabels(final SqlBuilder builder) throws ReflectiveOperationException {
        final Method method = AbstractQueryBuilder.class.getDeclaredMethod("firstOperandResultColumns");
        method.setAccessible(true);
        final Map<?, ?> result = (Map<?, ?>) method.invoke(builder);
        return result == null ? Set.of() : result.keySet();
    }

    private static AbstractQueryBuilder.SP composedWithOverlappingNames(final Dsl dsl, final boolean retry) {
        // "val_2" can be the second occurrence of val or a base name in its own right.
        final SqlBuilder child = dsl.select("k").from("u").where(Filters.and(Filters.eq("val", 1), Filters.eq("val", 2), Filters.eq("val_2", 3)));
        if (retry) {
            assertThrows(IllegalStateException.class, () -> child.mutateAtomically(() -> {
                for (int i = 0; i < 512; i++) {
                    child.nextNamedParameterName("extra" + i);
                }
                throw new IllegalStateException("abort");
            }));
        }

        return dsl.select("k").from("t").where(Filters.eq("val_2", 0)).union(child).build();
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static final class CountingSet extends HashSet<String> {
        long lookups;

        CountingSet(final Set<String> values) {
            super(values);
        }

        @Override
        public boolean contains(final Object value) {
            lookups++;
            return super.contains(value);
        }
    }
}
