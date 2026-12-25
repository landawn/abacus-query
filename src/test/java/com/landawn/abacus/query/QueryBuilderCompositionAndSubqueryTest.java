package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.MSC;
import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.OperationType;

/** Composed query bounds, result labels, subquery validation, named parameter renaming, and binding boundaries. */
class QueryBuilderCompositionAndSubqueryTest extends TestBase {

    @Nested
    class ProjectionBoundsAndLabels {
        @Test
        void testSingleSelectionWildcardOmitsInsertTargetList() {
            final Selection all = Selection.builder(Account.class).includedPropNames(List.of("*")).build();
            assertSql("INSERT INTO dst SELECT * FROM src", List.of(), PSC.select(all).into("dst").from("src").build());
            final Selection extra = Selection.builder(Account.class).includedPropNames(List.of("id")).build();
            final SqlBuilder mixed = PSC.select(List.of(all, extra));
            assertThrows(IllegalArgumentException.class, () -> mixed.into("dst"));
            final SP fresh = PSC.select(List.of(all, extra)).from("src").build();
            assertSql("SELECT *, id AS \"id\" FROM src", List.of(), fresh);
            assertEquals(fresh, mixed.from("src").build());
        }

        @Test
        void testProtectedMultiSelectNormalizesClassAliasesBeforeRendering() {
            class DirectBuilder extends SqlBuilder {
                DirectBuilder(final List<Selection> selections) {
                    super(PSC.sqlDialect());
                    checkMultiSelects(selections);
                    _op = OperationType.QUERY;
                    _multiSelects = selections;
                }
            }

            for (final String padding : List.of("\u000b", "\f", "\u2028", "\u2029", " \t")) {
                final Selection selection = Selection.builder(Account.class).classAlias(padding + "acct" + padding).includedPropNames(List.of("id")).build();
                final List<Selection> selections = List.of(selection);
                final String expected = PSC.select(selections).from("account").build().query();
                assertTrue(expected.contains("\"acct.id\""), expected);
                assertEquals(expected, new DirectBuilder(selections).from("account").build().query());
                assertEquals(padding + "acct" + padding, selection.classAlias());
            }
            for (final String invalid : List.of("ac\u2028ct", "\nacct", "acct\r", "\u0085acct")) {
                final Selection selection = Selection.builder(Account.class).classAlias(invalid).build();
                assertThrows(IllegalArgumentException.class, () -> AbstractQueryBuilder.checkMultiSelects(List.of(selection)));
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
            final SqlBuilder late = PSC.select("displayName").from("t").distinct().unionSelect(List.of("name")).from("u").distinct();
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
            final SqlBuilder builder = PSC.select("id").from("t");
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
            final List<Dsl> dsls = new ArrayList<>(List.of(PSC));
            for (final String separator : List.of(".", ". ", " . ", ". \u001c", "+1.", "-1.", "IS NOT DISTINCT")) {
                dsls.add(Dsl.forDialect(
                        PSC.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator(separator).build()).build()));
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
            final Dsl pg = dialect("PostgreSQL");
            for (final Dsl dsl : List.of(PSC, pg)) {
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
            final SqlBuilder builder = rawProjection(PSC, "SELECT id AS \"a\"\"b\", price AS amount FROM t UNION SELECT id, price FROM u");
            try {
                assertEquals(Set.of("a\"b", "amount"), resultLabels(builder));
            } finally {
                builder.releaseResources();
            }
            final SqlBuilder simple = PSC.select("id").from("t");
            try {
                assertEquals(Set.of(), resultLabels(simple));
            } finally {
                simple.releaseResources();
            }
        }

        @Test
        void testMysqlAnsiQuotesProjectionRecognizesLabelAfterBackslashIdentifier() throws ReflectiveOperationException {
            final Dsl mysqlAnsi = Dsl.forDialect(PSC.sqlDialect()
                    .toBuilder()
                    .productInfo(SqlDialect.ProductInfo.of("MySQL"))
                    .identifierQuote(SqlDialect.IdentifierQuote.DOUBLE_QUOTE)
                    .build());
            final SqlBuilder builder = rawProjection(mysqlAnsi, "SELECT \"col\\\" AS total FROM t UNION SELECT 1 FROM u");
            try {
                assertEquals(Set.of("total"), resultLabels(builder));
            } finally {
                builder.releaseResources();
            }
        }

        @Test
        void testProjectionForLabelScanHandlesDialectCommentsTempTablesOperatorsAndUnquoting() throws ReflectiveOperationException {
            // SQLite bracket label vs invalid doubled-bracket label, plus '--' comment spanning lone '\r'.
            final Dsl sqlite = dialect("SQLite");
            final SqlBuilder sqliteLabels = rawProjection(sqlite,
                    "SELECT id AS [myLabel], name AS [my]]Bad], x -- c\r AS hidden\n, y AS realLabel FROM t UNION SELECT 1, 2, 3, 4 FROM u");
            try {
                assertEquals(Set.of("myLabel", "realLabel"), resultLabels(sqliteLabels));
            } finally {
                sqliteLabels.releaseResources();
            }

            // SQL Server unescapes doubled ']]' in bracket labels and masks #tmp / ##tmp identifiers.
            final Dsl sqlServer = dialect("SQL Server");
            final SqlBuilder msLabels = rawProjection(sqlServer, "SELECT #tmp.a AS [my]]Label], ##tmp.b AS twoHash FROM #tmp UNION SELECT 1, 2 FROM u");
            try {
                assertEquals(Set.of("my]Label", "twoHash"), resultLabels(msLabels));
            } finally {
                msLabels.releaseResources();
            }

            // PostgreSQL '#' and '##' operators and dollar-quoted / backslash strings.
            final Dsl pg = dialect("PostgreSQL");
            final SqlBuilder pgLabels = rawProjection(pg,
                    "SELECT a # b AS xorLabel, a ## b AS pairLabel, $$x$$ AS dollarLabel, 'C:\\' AS strLabel FROM t UNION SELECT 1, 2, 3, 4 FROM u");
            try {
                assertEquals(Set.of("xorLabel", "pairLabel", "dollarLabel", "strLabel"), resultLabels(pgLabels));
            } finally {
                pgLabels.releaseResources();
            }

            // H2 '//' comment inside projection.
            final Dsl h2 = dialect("H2");
            final SqlBuilder h2Labels = rawProjection(h2, "SELECT a // comment\n AS h2Label FROM t UNION SELECT 1 FROM u");
            try {
                assertEquals(Set.of("h2Label"), resultLabels(h2Labels));
            } finally {
                h2Labels.releaseResources();
            }

            // MySQL backtick identifier with backslash and non-ANSI double-quoted label kept quoted.
            final Dsl mysql = dialect("MySQL");
            final SqlBuilder mysqlLabels = rawProjection(mysql, "SELECT `a\\b` AS `tickLabel`, id AS \"litLabel\" FROM t UNION SELECT 1, 2 FROM u");
            try {
                assertEquals(Set.of("tickLabel", "\"litLabel\""), resultLabels(mysqlLabels));
            } finally {
                mysqlLabels.releaseResources();
            }

            // Shortened buffer below selectKeywordEnd returns empty label set.
            final SqlBuilder shortened = rawProjection(PSC, "SEL");
            try {
                assertEquals(Set.of(), resultLabels(shortened));
            } finally {
                shortened.releaseResources();
            }
        }

        @Test
        void testProjectionEndBoundaryGuardAndDialectMaskingEdgeCases() throws ReflectiveOperationException {
            // Mutate every position of the " FROM " boundary to cover every guard in firstOperandProjectionEnd.
            final int[] offsets = { -1, 0, 1, 2, 3, 4 };
            for (final int offset : offsets) {
                final SqlBuilder builder = Dsl.PSB.select(Map.of("coalesce(id, 0)", "result"))
                        .from("t")
                        .where("payload = '" + "x".repeat(64) + "'")
                        .union("SELECT id FROM u");
                try {
                    final int fromStart = builder._sb.indexOf(" FROM t") + 1;
                    builder._sb.setCharAt(fromStart + offset, 'X');
                    assertEquals(builder._sb.length(), projectionEnd(builder), "offset=" + offset);
                } finally {
                    builder.releaseResources();
                }
            }

            // MySQL non-ANSI backslash without backtick, MySQL ANSI backslash without quotes, and SQLite backslash without lone CR.
            final Dsl mysql = dialect("MySQL");
            final Dsl mysqlAnsi = Dsl.forDialect(PSC.sqlDialect()
                    .toBuilder()
                    .productInfo(SqlDialect.ProductInfo.of("MySQL"))
                    .identifierQuote(SqlDialect.IdentifierQuote.DOUBLE_QUOTE)
                    .build());
            for (final Map.Entry<Dsl, String> tc : List.of(Map.entry(mysql, "SELECT 'a\\'b' AS x FROM t UNION SELECT 1 FROM u"),
                    Map.entry(mysqlAnsi, "SELECT 'a\\'b' AS x FROM t UNION SELECT 1 FROM u"),
                    Map.entry(dialect("SQLite"), "SELECT 'C:\\' AS [a], id AS `b` FROM t UNION SELECT 1, 2 FROM u"),
                    Map.entry(dialect("Oracle"), "SELECT id AS `b`, x AS k FROM t UNION SELECT 1, 2 FROM u"),
                    Map.entry(dialect("PostgreSQL"), "SELECT a #> b AS lbl, `a\\b` AS q FROM t UNION SELECT 1, 2 FROM u"),
                    Map.entry(dialect("PostgreSQL"), "SELECT a #"),
                    Map.entry(dialect("SQL Server"), "SELECT a ### b, #tmp.c AS lbl FROM t UNION SELECT 1, 2 FROM u"),
                    Map.entry(dialect("H2"), "SELECT a / b // note\n AS h2 FROM t UNION SELECT 1 FROM u"),
                    Map.entry(mysql, "SELECT a # c\r hidden\n, b -- plain\n AS kept FROM t UNION SELECT 1, 2 FROM u"),
                    Map.entry(mysql, "SELECT `plain` AS p, 'a\\'b' AS q FROM t UNION SELECT 1, 2 FROM u"))) {
                final SqlBuilder b = rawProjection(tc.getKey(), tc.getValue());
                try {
                    resultLabels(b);
                } finally {
                    b.releaseResources();
                }
            }

            // checkIfAlreadyCalled(ORDER_BY) when _hasSetOperation is true and _firstOperand is null.
            final SqlBuilder noFirstOp = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                noFirstOp._op = OperationType.QUERY;
                noFirstOp._hasFromBeenSet = true;
                noFirstOp._hasSetOperation = true;
                noFirstOp._sb.append("SELECT id FROM t UNION SELECT id FROM u");
                noFirstOp.checkIfAlreadyCalled("ORDER BY");
                assertTrue(noFirstOp.isClauseAppended("ORDER BY"));
            } finally {
                noFirstOp.releaseResources();
            }
        }
    }

    @Nested
    class SubqueryRawClauses {
        @Test
        void testRawClauseChecksParenthesesAcrossCommentReadings() {
            final SqlBuilder builder = PSC.select("id").from("t");
            try {
                builder.checkRawClauseSubQuery("SELECT id FROM t WHERE (a = 1 /* one */ AND b = 2 /* two */)");
                assertThrows(IllegalArgumentException.class,
                        () -> builder.checkRawClauseSubQuery("SELECT id FROM t WHERE (a = 1 /* one */ AND b = 2 /* two */"));
            } finally {
                builder.releaseResources();
            }
        }

        @Test
        void testPostgresXorCannotHideRawClauseBindingsOrTheNextPredicate() {
            final Dsl pg = dialect("PostgreSQL");
            final SqlBuilder query = pg.select("id").from("t");
            for (final String marker : List.of("?", ":id", "#{id}")) {
                final SubQuery incomplete = Filters.subQuery("u", List.of("id"), "WHERE flags # 2 = 0 AND id = " + marker);
                assertThrows(IllegalArgumentException.class, () -> query.where(Filters.exists(incomplete)), marker);
            }
            final SubQuery complete = Filters.subQuery("u", List.of("id"), "WHERE flags # 2 = 0 AND tag = ':id'");
            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u WHERE flags # 2 = 0 AND tag = ':id'\n)", List.of(),
                    query.where(Filters.exists(complete)).build());
            assertSql("SELECT id FROM t WHERE flag_bits # 2 = 0 AND user_id = 42", List.of(),
                    pg.select("id").from("t").where("flagBits # 2 = 0 AND userId = 42").build());
            assertSql("SELECT id FROM t WHERE flag_bits#mask_bits = 1", List.of(),
                    pg.select("id").from("t").where(Filters.expr("flagBits#maskBits = 1")).build());
        }

        @Test
        void testSqlServerTempTableCannotMaskUnboundRawClauseParameters() {
            for (final String table : List.of("#tmp", "##tmp")) {
                final SqlBuilder parent = dialect("SQL Server").select("id").from("t");
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    final SubQuery incomplete = Filters.subQuery(table, List.of("id"), "WHERE " + table + ".id = " + marker);
                    assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(incomplete)), marker);
                }
                final String clause = "WHERE " + table + ".name = ':id'";
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM " + table + " " + clause + ")", List.of(),
                        parent.where(Filters.exists(Filters.subQuery(table, List.of("id"), clause))).build());
            }
        }

        @Test
        void testAmbiguousDefaultRawClausesAreCheckedAcrossReadings() {
            for (final String clause : List.of("WHERE note = 'it\\'s' AND id = ?", "WHERE note = 'it\\'s') OR (1 = 1", "WHERE (a = 1 -- c\r)",
                    "WHERE x = 1 /* outer /* inner */ -- */ ) OR (y = 2")) {
                assertThrows(IllegalArgumentException.class, () -> rawClause(PSC, clause), clause);
            }
            for (final String literal : List.of("q'[a'; SELECT 2 -- ]'", "q'[a'; SELECT 2")) {
                assertThrows(IllegalArgumentException.class,
                        () -> PSC.select("id").from("t").where(Filters.exists(Filters.subQuery("SELECT " + literal))).build());
            }
            assertThrows(IllegalArgumentException.class, () -> PSC.update("t").set("a = q'[x' -- note").where(Filters.eq("id", 1)).build());
        }

        @Test
        void testRawSubqueryMarkersAfterAStandardStringCannotHideBehindABackslash() {
            for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "SQLite")) {
                final SqlBuilder parent = dialect(product).select("id").from("t");
                final String prefix = "WHERE path = 'C:\\' AND id = ";
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    final SubQuery child = Filters.subQuery("u", List.of("id"), prefix + marker);
                    assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(child)), product + " " + marker);
                }
                final SubQuery child = Filters.subQuery("u", List.of("id"), prefix + "'?'");
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u " + prefix + "'?')", List.of(), parent.where(Filters.exists(child)).build());
            }

            final String tail = "WHERE note = 'it\\'s ?'";
            final SubQuery child = Filters.subQuery("u", List.of("id"), tail);
            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u " + tail + ")", List.of(),
                    dialect("MySQL").select("id").from("t").where(Filters.exists(child)).build());
        }

        @Test
        void testRawSubqueryMarkersFollowTheTargetCommentRules() {
            for (final String product : List.of("MySQL", "MariaDB")) {
                final SqlBuilder parent = dialect(NSC, product).select("id").from("t");
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    final SubQuery child = Filters.subQuery("u", List.of("id"), "WHERE amount = credit--1 AND id = " + marker);
                    assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(child)), product + " " + marker);
                }
                assertSql("SELECT id FROM t WHERE id = :id", List.of(7), parent.where(Filters.eq("id", 7)).build());
            }

            for (final String product : List.of("MySQL", "MariaDB", "H2", "SQLite")) {
                final String comment = switch (product) {
                    case "H2" -> "// :hidden ? )";
                    case "SQLite" -> "-- note\r :hidden ? )";
                    default -> "# note\r :hidden ? )";
                };
                final String tail = "WHERE note = '--2 AND x=?' " + comment + "\nAND active = 1";
                final SubQuery child = Filters.subQuery("u", List.of("id"), tail);
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u " + tail + ")", List.of(),
                        dialect(product).select("id").from("t").where(Filters.exists(child)).build());
            }
        }

        @Test
        void testRawClausesRetainOnlyLiteralMarkers() {
            for (final String marker : List.of("?", ":id", "#{id}")) {
                for (final String product : List.of("MySQL", "MariaDB")) {
                    assertThrows(IllegalArgumentException.class, () -> rawClause(dialect(product), "WHERE $$total = " + marker + " AND $$tax > 0"));
                }
                assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("H2"), "WHERE $a$ = " + marker + " AND $a$ > 0"));
                assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("Oracle"), "WHERE x=1 /* /* */ AND id = " + marker + " /* */"));
                assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("PostgreSQL"), "WHERE a = q'!x' AND id = " + marker + " AND b = '!'"));
                assertTrue(rawClause(dialect("PostgreSQL"), "WHERE a = $$" + marker + "$$").contains("$$" + marker + "$$"));
            }
        }

        @Test
        void testArrayMarkersInRawSubqueriesMustHaveBindings() {
            for (final String product : List.of("PostgreSQL", "H2")) {
                final Dsl dsl = dialect(product);
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = ARRAY [1, " + marker + "]"));
                    assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = ARRAY [']'] AND id = " + marker + " AND b = ']'"));
                    assertTrue(rawClause(dsl, "WHERE a = ARRAY ['" + marker + "']").contains("'" + marker + "'"));
                }
            }
        }

        @Test
        void testRawClauseChecksPlainEscapeStringsAndQualifiedSqlServerTempTables() {
            for (final Dsl dsl : List.of(PSC, dialect("SQL Server"), dialect("SQLite"))) {
                assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = E'\\' AND id = ?"));
            }
            assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("SQL Server"), "WHERE dbo.#tmp.a = ?"));
        }
    }

    @Nested
    class SetOperationOperands {
        @Test
        void testDefaultOperandDollarQuotesAfterTriviaAndInCtes() {
            for (final String literal : List.of("$$)$$", "$tag$)$tag$")) {
                for (final String operand : List.of("SELECT " + literal, "/* hint */ SELECT " + literal, "-- note\nSELECT " + literal,
                        "/* hint */ SELECT " + literal + " FROM t", "(WITH c AS (SELECT " + literal + ") SELECT * FROM c)",
                        "(SELECT " + literal + " FROM t)")) {
                    final SqlBuilder builder = PSC.select("id").from("a");
                    assertThrows(IllegalArgumentException.class, () -> builder.union(operand + ")"), operand);
                    assertSql("SELECT id FROM a UNION " + operand, List.of(), builder.union(operand).build());
                }
            }
            for (final String operand : List.of("/* hint */ SELECT $$($$", "(WITH c AS (SELECT 1) SELECT $tag$($tag$ FROM c)")) {
                assertSql("SELECT id FROM a UNION " + operand, List.of(), PSC.select("id").from("a").union(operand).build());
            }
            // A reusable operand must also pass the shared read-query check. Without dollar quoting
            // this opening parenthesis prevents that check from locating the main verb after the CTE.
            final String ambiguous = "WITH c AS (SELECT $tag$($tag$) SELECT * FROM c";
            assertFalse(SqlParser.isSyntacticallyReadQuery(ambiguous));
            final SqlBuilder builder = PSC.select("id").from("a");
            assertThrows(IllegalArgumentException.class, () -> builder.union(ambiguous));
            assertThrows(IllegalArgumentException.class, () -> builder.union("(" + ambiguous + ")"));
            assertSql("SELECT id FROM a", List.of(), builder.build());
        }

        @Test
        void testSetOperandRecognizesOnlyCompleteParenthesizedSelectsWithoutFrom() {
            for (final String query : List.of("SELECT 1", "(SELECT 1)", "/* lead */ ( -- comment\n SELECT f(')') /* ) */ ) -- tail", "(SELECT ##stage)")) {
                assertDoesNotThrow(() -> PSC.select("id").from("t").union(query), query);
            }
            for (final String fragment : List.of("prefix SELECT 1", "(SELECT 1", "((SELECT 1)", "(SELECT 1) + 2", "(SELECT 1) /* open")) {
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("t").union(fragment), fragment);
            }
        }

        @Test
        void testSetOperandsSkipCommentsAndNestedParenthesesInTheirOwnDialect() {
            final String operand = "(SELECT abs(1) /* ) */ + 2 -- )\n)";
            assertSql("SELECT id FROM t UNION " + operand, List.of(), PSC.select("id").from("t").union(operand).build());
            final String temp = "(SELECT ##stage\n)";
            assertSql("SELECT id FROM t UNION " + temp, List.of(), PSC.select("id").from("t").union(temp).build());
            final String xor = "(SELECT 5 # 2)";
            assertSql("SELECT id FROM t UNION " + xor + "\n", List.of(), dialect("PostgreSQL").select("id").from("t").union(xor).build());

            final SqlBuilder builder = PSC.select("id").from("t");
            for (final String query : List.of("(SELECT 1 /* open)", "(/* open SELECT 1)", "(SELECT 1) /* open", "(SELECT 1 + (2)")) {
                assertThrows(IllegalArgumentException.class, () -> builder.union(query), query);
            }
            assertSql("SELECT id FROM t UNION SELECT 2", List.of(), builder.union("SELECT 2").build());
        }

        @Test
        void testSetOperandsAllowLeadingCommentsAndFromlessSelects() {
            for (final String operand : List.of("/* hint */ SELECT 1", "-- a note\nSELECT 2", "/* SELECT ( */ -- )\nselect abs(-3)")) {
                assertSql("SELECT id FROM a UNION ALL " + operand, List.of(), PSC.select("id").from("a").unionAll(operand).build());
            }
            final String cte = "(WITH unused AS (SELECT 1) SELECT 2)";
            assertSql("SELECT id FROM a UNION " + cte, List.of(), PSC.select("id").from("a").union(cte).build());
            assertSql("SELECT id FROM a UNION (-- c\n(WITH unused AS (SELECT 1) SELECT 2))", List.of(),
                    PSC.select("id").from("a").union("(-- c\n(WITH unused AS (SELECT 1) SELECT 2))").build());
            // A bare WITH cannot follow a set operator in any mainstream dialect: it is accepted only inside parentheses.
            for (final String bare : List.of("WITH x AS (SELECT 1 AS id) SELECT id FROM x", "-- c\nWITH x AS (SELECT 1) SELECT 2",
                    "/* c */ with x AS (SELECT 1) SELECT 2")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("a").union(bare), bare);
                assertTrue(e.getMessage().contains("a WITH clause only inside parentheses"), e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("a").intersect(bare), bare);
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("a").append(Criteria.builder().union(Filters.subQuery(bare)).build()),
                        bare);
            }
            // The same text stays valid as an IN operand, which is not a set-operation slot.
            assertSql("SELECT id FROM a WHERE id IN (WITH x AS (SELECT 1 AS id) SELECT id FROM x)", List.of(),
                    PSC.select("id").from("a").where(Filters.in("id", Filters.subQuery("WITH x AS (SELECT 1 AS id) SELECT id FROM x"))).build());
            final String mysqlComment = "# explanation\nSELECT 2";
            assertSql("SELECT id FROM a UNION " + mysqlComment, List.of(), dialect("MySQL").select("id").from("a").union(mysqlComment).build());
            final SqlBuilder pg = dialect("PostgreSQL").select("id").from("a");
            assertThrows(IllegalArgumentException.class, () -> pg.union(mysqlComment));
            assertSql("SELECT id FROM a UNION SELECT $$)$$", List.of(), pg.union("SELECT $$)$$").build());
        }

        @Test
        void testDefaultSelectOperandsDistinguishSubscriptsFromBracketIdentifiers() {
            final String array = "ARRAY[']', ')']";
            final String query = "SELECT " + array + " FROM t";
            for (final Dsl dsl : List.of(PSC, NSC, MSC)) {
                for (final String operand : List.of(query, "SELECT arr[']'] FROM t WHERE (id = 1)", "SELECT ARRAY[[']', ')']] FROM t",
                        "SELECT arr[1][']'] FROM t WHERE (id = 1)", "SELECT [a)b] FROM t", "SELECT t.[a]]b)] FROM t", "SELECT ARRAY [']', ')'] FROM t",
                        "SELECT (ARRAY[1])[']'] FROM t WHERE (id = 1)", "SELECT ARRAY[';', ')'] FROM t", "SELECT arr[1] /* c */ [']'] FROM t WHERE (id = 1)",
                        "SELECT SUM(id)[a)b] FROM t")) {
                    assertSql("SELECT id FROM a UNION " + operand, List.of(), dsl.select("id").from("a").union(operand).build());
                }
                assertEquals(query, dsl.select(array).from("t").toSubQuery().rawSql());
                assertSql("SELECT id FROM (" + query + ") d", List.of(), dsl.select("id").from(dsl.select(array).from("t"), "d").build());
                assertSql("SELECT id FROM a UNION " + query, List.of(), dsl.select("id").from("a").append(Filters.union(new SubQuery(query))).build());
            }
            final SqlBuilder builder = PSC.select("id").from("a");
            for (final String invalid : List.of("SELECT arr[(1] FROM t", "SELECT arr[1)] FROM t", query + ")", query + "; SELECT 1",
                    "SELECT arr[']'] FROM t WHERE (id = 1); SELECT 'bad'")) {
                assertThrows(IllegalArgumentException.class, () -> builder.union(invalid), invalid);
            }
            assertSql("SELECT id FROM a UNION " + query, List.of(), builder.union(query).build());

            final SqlBuilder outer = PSC.select("id").from("a");
            final String clause = "WHERE arr[']'] IS NOT NULL AND (id = 1)";
            assertThrows(IllegalArgumentException.class, () -> outer.where(Filters.exists(Filters.subQuery("t", List.of("id"), clause.replace("1", "?")))));
            assertSql("SELECT id FROM a WHERE EXISTS (SELECT id FROM t " + clause + ")", List.of(),
                    outer.where(Filters.exists(Filters.subQuery("t", List.of("id"), clause))).build());
        }

        @Test
        void testSetOperandsCheckParenthesesEvenWhenTheyContainFrom() {
            final SqlBuilder query = PSC.select("id").from("a").where(Filters.eq("status", 1));
            for (final String operand : List.of("(SELECT id FROM items", "SELECT id FROM items)", "SELECT round(id FROM items", "(SELECT id FROM items) + 2",
                    "/* note */ (SELECT id FROM items) 'suffix'", "SELECT id FROM items) UNION (SELECT 2")) {
                assertThrows(IllegalArgumentException.class, () -> query.union(operand), operand);
                assertThrows(IllegalArgumentException.class, () -> query.append(Filters.union(new SubQuery(operand))), operand);
            }
            final String valid = "((SELECT count(*) FROM items WHERE name = ')') UNION ALL SELECT 1 /* ) */)";
            assertSql("SELECT id FROM a WHERE status = ? UNION " + valid + " ORDER BY id", List.of(1), query.union(valid).orderBy("id").build());

            final String compound = "(SELECT id FROM items) INTERSECT (SELECT id FROM orders)";
            assertSql("SELECT id FROM a UNION " + compound, List.of(), PSC.select("id").from("a").union(compound).build());
            final String ordered = "(SELECT id FROM items) ORDER BY id";
            assertSql("SELECT id FROM a UNION " + ordered, List.of(), PSC.select("id").from("a").union(ordered).build());
        }

        @Test
        void testIsInlineQueryForDialectAndUnionDialectCases() throws Exception {
            final Dsl pg = dialect("PostgreSQL");
            final Dsl mysql = dialect("MySQL");
            final Dsl h2 = dialect("H2");

            // PostgreSQL '#' is an operator, never a comment: reject live '#' before or after a parenthesized SELECT.
            assertFalse(invokeIsInlineQueryForDialect(pg, "(SELECT 1) # 2"));
            assertThrows(IllegalArgumentException.class, () -> pg.select("1").from("t").union("(SELECT 1) # 2"));
            assertFalse(invokeIsInlineQueryForDialect(pg, "(# 1\nSELECT 1)"));
            assertThrows(IllegalArgumentException.class, () -> pg.select("1").from("t").union("(# 1\nSELECT 1)"));

            // PostgreSQL nests block comments, whereas MySQL does not.
            assertTrue(invokeIsInlineQueryForDialect(pg, "(/* outer /* inner */ don't */ SELECT 1)"));
            assertFalse(invokeIsInlineQueryForDialect(mysql, "(/* outer /* inner */ don't */ SELECT 1)"));

            // DEFAULT fails closed when any complete reading sees trailing live tokens, while an unterminated reading does not veto.
            assertFalse(invokeIsInlineQueryForDialect(PSC, "(SELECT 1) -- c\r + 2"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("1").from("t").union("(SELECT 1) -- c\r + 2"));
            assertFalse(invokeIsInlineQueryForDialect(PSC, "(SELECT 'a\\') + 2 -- ')"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("1").from("t").union("(SELECT 'a\\') + 2 -- ')"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "(SELECT 'C:\\')"));
            assertEquals("SELECT 1 FROM t UNION (SELECT 'C:\\')", PSC.select("1").from("t").union("(SELECT 'C:\\')").build().query());

            // H2 '//' line comments before SELECT are accepted by isInlineQueryForDialect on H2 and rejected on PostgreSQL.
            assertTrue(invokeIsInlineQueryForDialect(h2, "(// select\nSELECT 1)"));
            assertTrue(invokeIsInlineQueryForDialect(h2, "(// don't\nSELECT 1)"));
            assertFalse(invokeIsInlineQueryForDialect(pg, "(// select\nSELECT 1)"));
            assertFalse(invokeIsInlineQueryForDialect(pg, "(// don't\nSELECT 1)"));
        }

        @Test
        void testStatementTerminatorAfterHashRejectedOutsideMysqlAndSetOpRejectsClosingOpenMarker() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"), dialect("Oracle"), dialect("SQL Server"))) {
                final SqlBuilder builder = dsl.select("id").from("t");
                assertThrows(IllegalArgumentException.class, () -> builder.union("SELECT emp# FROM u; DELETE FROM u"));
                builder.releaseResources();
            }

            final SqlBuilder open = PSC.select("id").from("t #{open");
            assertThrows(IllegalArgumentException.class, () -> open.union("SELECT 1} FROM u"));
            open.releaseResources();
        }

        @Test
        void testInlineQuerySupportsClickHouseWithExceptMinusFunctionAndQueryGroupFollowers() throws Exception {
            final Dsl clickHouse = dialect("ClickHouse");
            assertTrue(invokeIsInlineQueryForDialect(clickHouse, "WITH cte AS (SELECT 1) SELECT * FROM cte"));
            assertTrue(invokeIsInlineQueryForDialect(clickHouse, "SELECT (a, b) EXCEPT (b) FROM t"));
            assertTrue(invokeIsInlineQueryForDialect(clickHouse, "SELECT * EXCEPT (b) FROM t"));

            for (final String query : List.of("SELECT minus(a, b) FROM t", "SELECT DISTINCT minus(a, b) FROM t", "SELECT ALL minus(a, b) FROM t",
                    "SELECT 1 FROM t WHERE minus(a, b) > 0", "SELECT 1 FROM t GROUP BY minus(a, b) HAVING minus(a, b) > 0",
                    "SELECT CASE WHEN minus(a, b) > 0 THEN minus(a, b) ELSE minus(b, a) END FROM t",
                    "SELECT 1 FROM t WHERE a = 1 AND minus(a, b) > 0 OR minus(b, a) > 0", "SELECT 1 FROM t JOIN u ON minus(t.a, u.b) = 0",
                    "SELECT 1 FROM minus(a, b) JOIN minus(c, d) ON 1 = 1")) {
                assertTrue(invokeIsInlineQueryForDialect(PSC, query), query);
            }

            for (final String query : List.of("(SELECT 1 FROM t) UNION DISTINCT (SELECT 2 FROM u)", "(SELECT 1 FROM t) INTERSECT (SELECT 2 FROM u)",
                    "(SELECT 1 FROM t) EXCEPT (SELECT 2 FROM u)", "(SELECT 1 FROM t) MINUS (SELECT 2 FROM u)", "(SELECT 1 FROM t) UNION ((SELECT 2 FROM u))",
                    "(SELECT 1 FROM t) UNION (VALUES (2))", "(SELECT 1 FROM t) LIMIT 5", "(SELECT 1 FROM t) OFFSET 1",
                    "(SELECT 1 FROM t) FETCH FIRST 1 ROWS ONLY", "(SELECT 1 FROM t) FOR UPDATE")) {
                assertTrue(invokeIsInlineQueryForDialect(PSC, query), query);
            }
        }

        @Test
        void testSetOperationIsolationCoversAllCriteriaAndClauseOperators() {
            final SubQuery criteriaLimitOnly = Filters.subQuery("u", List.of("id"), Criteria.builder().limit(5).build());
            final SubQuery criteriaSetOpOnly = Filters.subQuery("u", List.of("id"), Criteria.builder().union(Filters.subQuery("SELECT id FROM v")).build());
            final SubQuery criteriaWhereOnly = Filters.subQuery("u", List.of("id"), Criteria.builder().where(Filters.eq("active", 1)).build());
            final SubQuery orderByClause = Filters.subQuery("u", List.of("id"), Filters.orderBy("id"));
            final SubQuery limitClause = Filters.subQuery("u", List.of("id"), Filters.limit(5));
            final SubQuery unionClause = Filters.subQuery("u", List.of("id"), Filters.union(Filters.subQuery("SELECT id FROM v")));
            final SubQuery whereClause = Filters.subQuery("u", List.of("id"), Filters.where(Filters.eq("active", 1)));

            for (final SubQuery rejected : List.of(criteriaLimitOnly, criteriaSetOpOnly, orderByClause, limitClause, unionClause)) {
                final SqlBuilder builder = PSC.select("id").from("t");
                try {
                    assertThrows(IllegalArgumentException.class, () -> builder.append(Filters.union(rejected)));
                } finally {
                    builder.releaseResources();
                }
            }

            assertSql("SELECT id FROM t UNION SELECT id FROM u WHERE active = ?", List.of(1),
                    PSC.select("id").from("t").append(Filters.union(criteriaWhereOnly)).build());
            assertSql("SELECT id FROM t UNION SELECT id FROM u WHERE active = ?", List.of(1),
                    PSC.select("id").from("t").append(Filters.union(whereClause)).build());
        }

        @Test
        void testInlineQueryDialectPrefixCustomTokenAndExceptBranches() throws Exception {
            assertTrue(invokeIsInlineQueryForDialect(PSC, "select 1 from t"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "-- lead\nSELECT 1 FROM t"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "/* lead */ SELECT 1 FROM t"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "# lead\nSELECT 1 FROM t"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "SELECT a$b FROM t"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "(SELECT 1 FROM t) UNION ALL (TABLE u)"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "(SELECT 1 FROM t) UNION (WITH x AS (SELECT 1) SELECT * FROM x)"));
            assertFalse(invokeIsInlineQueryForDialect(PSC, "SELECT (a, b) EXCEPT (b) FROM t"));
            assertFalse(invokeIsInlineQueryForDialect(PSC, "SELECT a EXCEPT (b) FROM t"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "(SELECT 1 FROM t) UNION "));

            // Custom '#' token inside a SubQuerySnapshot passes evaluateSelectOperand with non-null tokens index.
            final Dsl hashTokenDsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append('#').append(name)).build());
            final SubQuery hashSub = hashTokenDsl.select("id").from("u").where(Filters.eq("id", 2)).toSubQuery();
            assertSql("SELECT id FROM t WHERE id = #id UNION SELECT id FROM u WHERE id = #id_2\n", List.of(1, 2),
                    hashTokenDsl.select("id").from("t").where(Filters.eq("id", 1)).append(Filters.union(hashSub)).build());
        }
    }

    @Nested
    class StructuredSubqueries {
        @Test
        void testRejectedSubqueryClausesLeaveParentStateIntact() {
            final SqlBuilder builder = NSC.select("id").from("t");
            for (final String clause : List.of("WHERE id = ?", "ORDER BY id; SELECT 1", "WHERE id = :id", "WHERE id = #{id}", "WHERE id = 1) OR (id = 2",
                    "WHERE (id = 1", "WHERE id = 1)")) {
                final SubQuery child = Filters.subQuery("u", List.of("id"), clause);
                assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.exists(child)));
            }
            final SubQuery ordered = Filters.subQuery("u", List.of("id"), "WHERE active = 1 ORDER BY id LIMIT 2");
            assertThrows(IllegalArgumentException.class, () -> builder.append(Criteria.builder().union(ordered).build()));
            assertSql("SELECT id FROM t WHERE id = :id", List.of(3), builder.where(Filters.eq("id", 3)).build());
        }

        @Test
        void testSubqueryValidationDoesNotRetainUserCallbacks() {
            final Dsl custom = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name)).build());
            final SubQuerySnapshot snapshot = (SubQuerySnapshot) custom.select("id").from("u").toSubQuery();
            assertNull(snapshot.validatedDialect);
            assertSql("SELECT id FROM t WHERE id IN (SELECT id FROM u)", List.of(), custom.select("id").from("t").where(Filters.in("id", snapshot)).build());
            assertNull(snapshot.validatedDialect);
        }

        @Test
        void testStructuredSubqueriesKeepClausesAndJoinBindingsInTheirOwnScope() {
            for (final String clause : List.of("ORDER BY id DESC", "WHERE note = 'a;b'", "WHERE active = 1 ORDER BY id LIMIT 2",
                    "WHERE (note = ')' OR note = '(') /* ) */", "WHERE note = $$)$$", "WHERE note = 'x' -- )\nORDER BY id")) {
                final SubQuery child = Filters.subQuery("u", List.of("id"), clause);
                assertSql("SELECT id FROM t WHERE id IN (SELECT id FROM u " + clause + ")", List.of(),
                        PSC.select("id").from("t").where(Filters.in("id", child)).build());
            }

            final SubQuery joined = Filters.subQuery("u", List.of("u.id"), Filters.innerJoin("v", Filters.on(Filters.eq("id", 2))));
            assertSql("SELECT id FROM t WHERE (id = :id) AND (EXISTS (SELECT u.id AS \"u.id\" FROM u INNER JOIN v ON (id = :id_2)))", List.of(1, 2),
                    NSC.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.exists(joined))).build());
        }
    }

    @Nested
    class BuilderOwnershipAndLifecycle {
        @Test
        void testAConsumedChildCannotChangeItsPublishedPlaceholderNames() {
            final SqlBuilder child = NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SubQuerySnapshot snapshot = child.buildSubQuery();
            final SqlBuilder parent = NSC.select("id").from("u").where(Filters.eq("name", "a"));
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
            final Dsl dsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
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
            assertEquals(NSC.update(Account.class).build(), result);
            assertThrows(IllegalStateException.class, builder::build);
        }

        @Test
        void testANestedTerminalCallCannotRecycleTheBufferOfAnActiveMutation() {
            final SqlBuilder builder = NSC.select("id").from("t");
            assertThrows(IllegalStateException.class, () -> builder.mutateAtomically(() -> {
                builder.where(Filters.eq("id", 7));
                builder.toSubQuery();
            }));
            assertEquals("SELECT id FROM t WHERE id = :id", builder.where(Filters.eq("id", 9)).build().query());
        }

        @Test
        void testSubclassMetadataIsDetachedWhenASnapshotIsPublished() {
            final SqlBuilder child = new SqlBuilder(NSC.sqlDialect()) {
            };
            child._op = OperationType.QUERY;
            child._propOrColumnNames = List.of("id");
            final SubQuerySnapshot snapshot = child.from("u").where(Filters.eq("id", 2)).buildSubQuery();
            final int originalHash = snapshot.hashCode();
            child._namedParameterNameOccurrences.clear();
            child._generatedNamedParameterNames.clear();
            child._renderedNamedParameterTokens.put("id", "@id");
            assertEquals(originalHash, snapshot.hashCode());
            final SP sp = NSC.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.exists(snapshot))).build();
            assertEquals("SELECT id FROM t WHERE (id = :id) AND (EXISTS (SELECT id FROM u WHERE id = :id_2))", sp.query());
            assertEquals(List.of(1, 2), sp.parameters());
        }

        @Test
        void testNamedHandlerCannotConsumeBuilderDuringWhere() {
            final AtomicReference<SqlBuilder> current = new AtomicReference<>();
            final Dsl dsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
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
    class NamedParameterCompositionAndCollisions {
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
                final Dsl dsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> {
                    if ("valid".equals(name)) {
                        sql.append(' ').append(':').append(name).append(' ');
                    } else {
                        sql.append(padding);
                    }
                }).build());
                final SqlBuilder parent = dsl.select("id").from("t");
                assertThrows(IllegalStateException.class, () -> parent.where(Filters.eq("id", 1)));
                assertThrows(IllegalStateException.class, () -> parent.where(Filters.exists(new SubQuery("SELECT id FROM u WHERE id = ?", List.of(2)))));
                final SubQuery child = NSC.select("id").from("u").where(Filters.eq("id", 3)).toSubQuery();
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

        @SuppressWarnings("deprecation")
        @Test
        void testComposedQueriesRenameOnlyLiveBindingsPastDollarQuotedText() {
            for (final Dsl base : List.of(NSC, MSC)) {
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
            for (final Dsl dsl : List.of(NSC, MSC)) {
                final SP direct = composedWithOverlappingNames(dsl, false);
                final SP retried = composedWithOverlappingNames(dsl, true);
                assertEquals(direct.query(), retried.query());
                assertEquals(List.of(0, 1, 2, 3), retried.parameters());
                assertEquals(4, ParsedSql.parse(retried.query()).namedParameters().stream().distinct().count());
            }
        }

        @Test
        void testHashOperatorsDoNotHideChildParameterRenames() {
            for (final Dsl base : List.of(NSC, MSC)) {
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
            final SqlBuilder child = NSC.select("id").from("a").where(Filters.eq("id", 2)).append("AND (" + paths + ")");
            final SP result = NSC.select("id").from("b").where(Filters.eq("id", 1)).union(child).build();
            assertEquals("SELECT id FROM b WHERE id = :id UNION SELECT id FROM a WHERE id = :id_2 AND (" + paths + ")", result.query());
            assertEquals(List.of(1, 2), result.parameters());
        }

        @Test
        void testDisjointUnionChildPublishesNamesForLaterOperands() {
            final SP result = NSC.select("id")
                    .from("a")
                    .where(Filters.eq("region", "US"))
                    .unionAll(NSC.select("id").from("b").where(Filters.eq("status", 1)))
                    .unionAll(NSC.select("id").from("c").where(Filters.eq("status", 2)))
                    .build();
            assertSql("SELECT id FROM a WHERE region = :region UNION ALL SELECT id FROM b WHERE status = :status"
                    + " UNION ALL SELECT id FROM c WHERE status = :status_2", List.of("US", 1, 2), result);
        }

        @Test
        void testSelfSeedingAndCollidingCustomTokens() {
            final SqlBuilder query = NSC.select("*").from("u").where(Filters.eq("id", 1));
            assertThrows(IllegalArgumentException.class, () -> query.seedNamedParameterOccurrences(query));
            assertEquals("SELECT * FROM u WHERE id = :id", query.build().query());

            final Dsl custom = Dsl.forDialect(
                    NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name.endsWith("_2") ? name : "shared")).build());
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
            final SqlBuilder named = NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder child = NSC.select("id").from("u");
            final SqlBuilder parent = PSC.select("id").from("v");
            try {
                named.seedNamedParameterOccurrences(child);
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> parent.union(child));
                assertTrue(failure.getMessage().contains("same SQL policy"), failure.getMessage());
                assertSql("SELECT id FROM v UNION SELECT id FROM u", List.of(), parent.union("SELECT id FROM u").build());
            } finally {
                named.releaseResources();
                child.releaseResources();
                parent.releaseResources();
            }
        }

        @Test
        void testSeedingCopiesInheritedNamesAndCustomTokens() {
            final SqlBuilder outer = NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder middle = NSC.select("id").from("u");
            final Dsl custom = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name)).build());
            final SqlBuilder inner = custom.select("id").from("v");
            final SqlBuilder positional = PSC.select("id").from("w");
            try {
                outer.seedStructuredNamedParameterOccurrences(middle);
                middle.where(Filters.eq("id", 2));
                middle.seedNamedParameterOccurrences(inner);
                inner.where(Filters.eq("id", 3));
                inner.seedNamedParameterOccurrences(positional);
                assertEquals(Map.of("id_3", "@id_3"), positional._renderedNamedParameterTokens);
                assertSql("SELECT id FROM w WHERE id = ?", List.of(4), positional.where(Filters.eq("id", 4)).build());
                assertSql("SELECT id FROM v WHERE id = @id_3", List.of(3), inner.build());
                assertSql("SELECT id FROM u WHERE id = :id_2", List.of(2), middle.build());
                assertSql("SELECT id FROM t WHERE id = :id", List.of(1), outer.build());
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
                final Dsl dsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().sqlPolicy(policy).build());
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
            final SqlBuilder outer = NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder middle = NSC.select("id").from("u");
            final SqlBuilder child = new SqlBuilder(NSC.sqlDialect()) {
            };
            try {
                outer.seedStructuredNamedParameterOccurrences(middle);
                child._op = OperationType.QUERY;
                child._propOrColumnNames = List.of("id");
                child.from("v").where(Filters.eq("id", 2));
                assertSql("SELECT id FROM u UNION SELECT id FROM v WHERE id = :id_2", List.of(2), middle.union(child).build());
                assertSql("SELECT id FROM t WHERE id = :id", List.of(1), outer.build());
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
                    final SP result = dsl.select("id")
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
            final SqlBuilder named = NSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder json = NSC.select("JSON_OBJECT('key' : value)").from("u").where(Filters.eq("id", 2));
            assertSql("SELECT id FROM t WHERE id = :id UNION SELECT JSON_OBJECT('key' : value) FROM u WHERE id = :id_2", List.of(1, 2),
                    named.union(json).build());

            final SqlBuilder myBatis = MSC.select("id").from("t").where(Filters.eq("id", 1));
            final SqlBuilder incomplete = MSC.select("x = #{open").from("s").where(Filters.eq("id", 2));
            assertSql("SELECT id FROM t WHERE id = #{id} UNION SELECT x = #{open FROM s WHERE id = #{id_2}", List.of(1, 2), myBatis.union(incomplete).build());
        }

        @Test
        void testCustomNamedHandlerSeedsChildParameterNames() {
            final Dsl custom = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append(':').append(name)).build());
            final String sql = custom.select("id")
                    .from("account")
                    .where(Filters.and(Filters.eq("id", 1), Filters.exists(new SubQuery("account", List.of("id"), Filters.eq("id", 2)))))
                    .build()
                    .query();

            assertTrue(sql.contains("EXISTS"), sql);
            assertTrue(sql.contains(":id") && sql.contains(":id_2"), sql);
        }

        @Test
        void testNamedRewriteSkipsAColonGluedToAnIdentifier() {
            final String sql = NSC.select("id")
                    .from("account")
                    .where(Filters.eq("id", 1))
                    .union(NSC.select("foo:bar").from("archive").where(Filters.eq("id", 2)))
                    .build()
                    .query();
            assertTrue(sql.contains("foo:bar"), sql);
            assertTrue(sql.contains(":id") && sql.contains(":id_2"), sql);
        }

        @Test
        void testNamedUnionLeavesCastColonsAndRenamesTheCollidingParameter() {
            final SqlBuilder left = NSC.select("id::text").from("account").where(Filters.eq("id", 1));
            final SqlBuilder right = NSC.select("id::text").from("archive").where(Filters.eq("id", 2));
            final String sql = left.union(right).build().query();

            assertTrue(sql.contains("::text"), sql);
            assertTrue(sql.contains(":id") && sql.contains(":id_2"), sql);
            assertTrue(sql.contains("UNION"), sql);
        }

        @Test
        void testChildParameterRenameHandlesPlainEscapeStringsMysqlNoBackslashEscapesLoneCrAndCollision() {
            // SQL Server reads E'\' as identifier E + literal '\', so :id after it is live and gets renamed.
            final Dsl sqlServer = dialect(NSC, "SQL Server");
            final SqlBuilder ssChild = sqlServer.select("id").from("u").where(Filters.and(Filters.expr("a = E'\\'"), Filters.eq("id", 2)));
            assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM u WHERE (a = E'\\') AND (id = :id_2)", List.of(1, 2),
                    sqlServer.select("id").from("t").where(Filters.eq("id", 1)).union(ssChild).build());

            // Explicit MySQL falls back to NO_BACKSLASH_ESCAPES when default MySQL leaves a quote open.
            final Dsl mysql = dialect(NSC, "MySQL");
            final SqlBuilder myChild = mysql.select("'C:\\' AS path", "id").from("u").where(Filters.eq("id", 2));
            assertSql("SELECT id FROM t WHERE id = :id UNION SELECT 'C:\\' AS path, id FROM u WHERE id = :id_2", List.of(1, 2),
                    mysql.select("id").from("t").where(Filters.eq("id", 1)).union(myChild).build());

            // DEFAULT fails closed on E'\' and lone '\r' comment ambiguity.
            final SqlBuilder defaultEscapeChild = NSC.select("id").from("u").where(Filters.and(Filters.expr("a = E'\\'"), Filters.eq("id", 2)));
            assertThrows(IllegalArgumentException.class, () -> NSC.select("id").from("t").where(Filters.eq("id", 1)).union(defaultEscapeChild));
            defaultEscapeChild.releaseResources();

            final SqlBuilder defaultLoneCrChild = NSC.select("id").from("u").where(Filters.eq("id", 2)).append("AND (1 = 1 -- note\r OR id = :id\n)");
            assertThrows(IllegalArgumentException.class, () -> NSC.select("id").from("t").where(Filters.eq("id", 1)).union(defaultLoneCrChild));
            defaultLoneCrChild.releaseResources();
        }

        @Test
        void testChildParameterRenameFollowsMysqlStringUnderDoubleQuoteIdentifiers() {
            // The identifier quote only says how this builder quotes names. The server can still read "it\"s" as a string, and
            // under ANSI_QUOTES alone the name after it would look quoted: :id then stood for both 1 and 2.
            final Dsl mysql = Dsl.forDialect(dialect(NSC, "MySQL").sqlDialect().toBuilder().identifierQuote(SqlDialect.IdentifierQuote.DOUBLE_QUOTE).build());
            for (final String text : List.of("\"it\\\"s\"", "\"{\\\"k\\\":1}\"", "'it\\'s'", "\"a\\\\\"")) {
                final SqlBuilder union = mysql.select("id").from("u").where(Filters.and(Filters.expr("a = " + text), Filters.eq("id", 2)));
                assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM u WHERE (a = " + text + ") AND (id = :id_2)", List.of(1, 2),
                        mysql.select("id").from("t").where(Filters.eq("id", 1)).union(union).build());

                final SubQuery in = mysql.select("id").from("u").where(Filters.and(Filters.expr("a = " + text), Filters.eq("id", 2))).toSubQuery();
                assertSql("SELECT id FROM t WHERE (id = :id) AND (id IN (SELECT id FROM u WHERE (a = " + text + ") AND (id = :id_2)))", List.of(1, 2),
                        mysql.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.in("id", in))).build());
            }

            // 'C:\' needs NO_BACKSLASH_ESCAPES and "it\"s" needs backslash escapes, so no SQL mode reads both: reject the
            // rename rather than leave :id to both values. Without a collision there is nothing to rename.
            for (final Dsl dsl : List.of(mysql, dialect(NSC, "MySQL"))) {
                final String unreadable = "'C:\\' AND b = \"it\\\"s\"";
                final SqlBuilder child = dsl.select("id").from("u").where(Filters.eq("id", 2)).append("AND a = " + unreadable);
                assertThrows(IllegalArgumentException.class, () -> dsl.select("id").from("t").where(Filters.eq("id", 1)).union(child));
                child.releaseResources();
                assertSql("SELECT id FROM t WHERE k = :k UNION SELECT id FROM u WHERE id = :id AND a = " + unreadable, List.of(1, 2),
                        dsl.select("id")
                                .from("t")
                                .where(Filters.eq("k", 1))
                                .union(dsl.select("id").from("u").where(Filters.eq("id", 2)).append("AND a = " + unreadable))
                                .build());
            }
        }

        @Test
        void testChildParameterRenameOnDefaultAcceptsEscapeStringOnlyItsOwnDialectCanRead() {
            // A dialect without E'...' strings leaves a quote open after E'it\'s', so it has no competing reading.
            for (final String text : List.of("E'it\\'s'", "ARRAY[E'it\\'s']", "E'it\\'s \\'x'", "E'a\\'b\\'c\\'d'")) {
                final SqlBuilder union = NSC.select("id").from("u").where(Filters.and(Filters.expr("a = " + text), Filters.eq("id", 2)));
                assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM u WHERE (a = " + text + ") AND (id = :id_2)", List.of(1, 2),
                        NSC.select("id").from("t").where(Filters.eq("id", 1)).union(union).build());

                final SubQuery in = NSC.select("id").from("u").where(Filters.and(Filters.expr("a = " + text), Filters.eq("id", 2))).toSubQuery();
                assertSql("SELECT id FROM t WHERE (id = :id) AND (id IN (SELECT id FROM u WHERE (a = " + text + ") AND (id = :id_2)))", List.of(1, 2),
                        NSC.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.in("id", in))).build());
            }

            // SQL Server ends that literal at E'a\', so its :id is live there and the rename would miss it.
            final SqlBuilder ambiguous = NSC.select("id").from("u").where(Filters.eq("id", 2)).append("AND a = E'a\\' AND id = :id AND b = \\'c'");
            assertThrows(IllegalArgumentException.class, () -> NSC.select("id").from("t").where(Filters.eq("id", 1)).union(ambiguous));
            ambiguous.releaseResources();
        }

        @Test
        void testRenamedParameterWithUnchangedTokenIsVisitedOnce() {
            // Both handlers are one-to-one. The child's a becomes the parent's a_2 with exactly the
            // same token. The later literal a_2 base must skip that slot when its turn comes.
            final List<String> calls = new ArrayList<>();
            final Dsl parentDsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> {
                calls.add(name);
                sb.append('@').append(name);
            }).build());
            final Dsl childDsl = Dsl.forDialect(
                    NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append("a".equals(name) ? "@a_2" : "@child_" + name)).build());
            final SqlBuilder parent = parentDsl.select("id").from("t").where(Filters.eq("a", 1));
            final SqlBuilder child = childDsl.select("id").from("u").where(Filters.and(Filters.eq("a", 2), Filters.eq("a", 3), Filters.eq("a_2", 4)));
            calls.clear();
            assertSql("SELECT id FROM t WHERE a = @a UNION SELECT id FROM u WHERE (a = @a_2) AND (a = @a_3) AND (a_2 = @a_2_2)", List.of(1, 2, 3, 4),
                    parent.union(child).build());
            assertEquals(List.of("a_3", "a_2", "a_2_2"), calls);
        }

        @Test
        void testChildWithGeneratedNamesButEmptyOccurrencesReturnsUnchangedSql() {
            final SqlBuilder child = new SqlBuilder(NSC.sqlDialect()) {
            };
            child._op = OperationType.QUERY;
            child._propOrColumnNames = List.of("id");
            child.from("u");
            child._generatedNamedParameterNames = new HashSet<>(Set.of("orphan"));
            final SubQuery sub = child.toSubQuery();

            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u)", List.of(), NSC.select("id").from("t").where(Filters.exists(sub)).build());
        }

        @Test
        void testParameterizedChildWithRecordedOccurrencesReturnsUnchangedSql() {
            final SqlBuilder child = new SqlBuilder(PSC.sqlDialect()) {
            };
            child._op = OperationType.QUERY;
            child._propOrColumnNames = List.of("id");
            child.from("u");
            assertEquals("id", child.nextNamedParameterName("id"));
            final SubQuery sub = child.toSubQuery();

            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u)", List.of(), PSC.select("id").from("t").where(Filters.exists(sub)).build());
        }

        @Test
        void testCustomNamedParameterHandlerChainedRenameReturningToOriginalTokenSkipsRewrite() {
            final Dsl parentDsl = Dsl
                    .forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append("x_2_2".equals(name) ? ":x" : "@" + name)).build());
            final SqlBuilder parent = new SqlBuilder(parentDsl.sqlDialect()) {
            };
            parent._op = OperationType.QUERY;
            parent._propOrColumnNames = List.of("id");
            parent.from("t").where(Filters.eq("x", 10));
            parent._namedParameterNameOccurrences.put("x_2", 1);

            final SqlBuilder child = NSC.select("id").from("u").where(Filters.and(Filters.eq("x", 1), Filters.eq("x", 2), Filters.eq("x_2", 3)));
            assertSql("SELECT id FROM t WHERE x = @x UNION SELECT id FROM u WHERE (x = :x) AND (x = @x_3) AND (x_2 = @x_2_3)", List.of(10, 1, 2, 3),
                    parent.union(child).build());
        }

        @Test
        void testSubscriptOffsetAdvancesPastSkippedLineCommentSubscriptDuringRename() {
            final SqlBuilder child = NSC.select("id").from("u").where(Filters.eq("id", 2)).append("-- c\r AND arr[1] = 1\n AND arr[2] = 2");
            final SqlBuilder parent = NSC.select("id").from("t").where(Filters.eq("id", 1));
            assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM u WHERE id = :id_2 -- c\r AND arr[1] = 1\n AND arr[2] = 2", List.of(1, 2),
                    parent.union(child).build());
        }

        @Test
        void testCustomTokenIndexHandlesBroadFirstCharacterSetAndSharedPrefixes() {
            final List<String> names = List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "i_sub");
            final Dsl customChildDsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append(name + "_tok")).build());
            final Dsl customParentDsl = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append("@" + name)).build());

            final List<Condition> parentConds = new ArrayList<>();
            final List<Condition> childConds = new ArrayList<>();
            for (int idx = 0; idx < names.size(); idx++) {
                parentConds.add(Filters.eq(names.get(idx), idx));
                childConds.add(Filters.eq(names.get(idx), idx + 100));
            }
            final SqlBuilder child = customChildDsl.select("id").from("u").where(Filters.and(childConds));
            final SP result = customParentDsl.select("id").from("t").where(Filters.and(parentConds)).union(child).build();
            assertEquals(20, result.parameters().size());
            assertTrue(result.query().contains("@i_2") && result.query().contains("@i_sub_2"), result.query());
        }

        @Test
        void testIbatisAndNamedChildPlaceholderRewriteEdgeCases() {
            // IBATIS_SQL child with '##{id}', ':', '#', '#{id#x}', '#{a\nb}', '#{a\rb}', '#{p#{id}', and trailing '#{' during collision rename.
            final SqlBuilder ibatisChild = new SqlBuilder(MSC.sqlDialect()) {
            };
            ibatisChild._op = OperationType.QUERY;
            ibatisChild._propOrColumnNames = List.of("id");
            ibatisChild.from("u").where(Filters.eq("id", 2));
            ibatisChild._sb.append(" AND a::int = 1 AND b = ##{id} AND c = #{id#x} AND d = #{a\nb} AND e = #{a\rb} AND f = #{p#{id}");
            final SP ibatisResult = MSC.select("id").from("t").where(Filters.eq("id", 1)).union(ibatisChild).build();
            assertEquals(List.of(1, 2), ibatisResult.parameters());
            assertTrue(ibatisResult.query().contains("id = #{id_2}") && ibatisResult.query().contains("##{id_2}"), ibatisResult.query());

            final SqlBuilder trailingUnclosed = MSC.select("id").from("u").where(Filters.eq("id", 2)).append("AND x = #{");
            final SP trailingResult = MSC.select("id").from("t").where(Filters.eq("id", 1)).union(trailingUnclosed).build();
            assertTrue(trailingResult.query().contains("id = #{id_2}"), trailingResult.query());

            // PostgreSQL legacy hash-comment fallback when child SQL ends in a PostgreSQL quote.
            final Dsl pgNamed = dialect(NSC, "PostgreSQL");
            final SqlBuilder pgLegacy = pgNamed.select("id").from("u").where(Filters.eq("id", 2)).append("AND t #it's\n AND k = 1");
            assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM u WHERE id = :id_2 AND t #it's\n AND k = 1", List.of(1, 2),
                    pgNamed.select("id").from("t").where(Filters.eq("id", 1)).union(pgLegacy).build());

            // Custom-only rename (byName is empty) where child SQL also contains a ':' character and triggers multi-reading DEFAULT scan.
            final Dsl customAt = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append('@').append(name)).build());
            final SqlBuilder customChild = customAt.select("id").from("u").where(Filters.eq("id", 2)).append("AND a = 'C:\\' AND b::int = 1");
            assertSql("SELECT id FROM t WHERE id = @id UNION SELECT id FROM u WHERE id = @id_2 AND a = 'C:\\' AND b::int = 1", List.of(1, 2),
                    customAt.select("id").from("t").where(Filters.eq("id", 1)).union(customChild).build());
        }

        @Test
        void testSeedStructuredAndDirectNamedParameterStateEdgeCases() {
            // Parent with only _generatedNamedParameterNames (empty occurrences) and parent with only _renderedNamedParameterTokens.
            final SqlBuilder namesOnly = new SqlBuilder(NSC.sqlDialect()) {
            };
            final SqlBuilder tokensOnly = new SqlBuilder(NSC.sqlDialect()) {
            };
            final SqlBuilder target = new SqlBuilder(NSC.sqlDialect()) {
            };
            final SqlBuilder seededChild = new SqlBuilder(NSC.sqlDialect()) {
            };
            final SqlBuilder customParent = new SqlBuilder(
                    NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append('@').append(name)).build()) {
            };
            try {
                namesOnly._generatedNamedParameterNames = new HashSet<>(Set.of("onlyName"));
                namesOnly.seedNamedParameterOccurrences(target);
                assertTrue(target._generatedNamedParameterNames.contains("onlyName"));

                tokensOnly._renderedNamedParameterTokens = new LinkedHashMap<>(Map.of("tok", "@tok"));
                tokensOnly.seedNamedParameterOccurrences(target);
                assertEquals("@tok", target._renderedNamedParameterTokens.get("tok"));

                // seedStructuredNamedParameterOccurrences falls back when child already has state or parent has custom handler.
                seededChild._generatedNamedParameterNames = new HashSet<>(Set.of("pre"));
                namesOnly.seedStructuredNamedParameterOccurrences(seededChild);
                assertTrue(seededChild._generatedNamedParameterNames.contains("onlyName"));

                customParent.nextNamedParameterName("p");
                customParent.seedStructuredNamedParameterOccurrences(target);
                assertEquals(1, target._namedParameterNameOccurrences.get("p"));
            } finally {
                namesOnly.releaseResources();
                tokensOnly.releaseResources();
                target.releaseResources();
                seededChild.releaseResources();
                customParent.releaseResources();
            }
        }
    }

    @Nested
    class BindingBoundaries {
        @Test
        void testBooleanRenderingPreservesSubclassDispatchAndSingleOperandJunctions() {
            class RecordingBuilder extends SqlBuilder {
                final List<Condition> visited = new ArrayList<>();

                RecordingBuilder() {
                    super(PSC.sqlDialect());
                }

                @Override
                protected void appendCondition(final Condition condition) {
                    visited.add(condition);
                    super.appendCondition(condition);
                }
            }
            final var leaf = Filters.eq("id", 1);
            final var nested = Filters.not(leaf);
            final var junction = new And(nested);
            final var outer = Filters.not(junction);
            final var builder = new RecordingBuilder();
            try {
                builder.appendCondition(outer);
                assertEquals(List.of(outer, junction, nested, leaf), builder.visited);
                assertEquals("NOT (NOT (id = ?))", builder._sb.toString());
            } finally {
                builder.releaseResources();
            }
            assertEquals("SELECT * FROM t WHERE id = ?", PSC.select("*").from("t").where(new And(new And(leaf))).build().query());
        }

        @Test
        void testMyBatisTupleNamesAndBindingsStayInRowOrder() {
            final List<Integer> values = List.of(1, 2);
            final In pairs = new In(List.of("x", "y"), Collections.nCopies(6, values));
            assertSql("SELECT x FROM t WHERE (x, y) IN ((#{x1}, #{y1}), (#{x2}, #{y2}), (#{x3}, #{y3}), (#{x4}, #{y4}), " + "(#{x5}, #{y5}), (#{x6}, #{y6}))",
                    List.of(1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2), MSC.select("x").from("t").where(pairs).build());
        }

        @Test
        void testPositionalTupleCountOverflowFailsBeforeAppending() throws Exception {
            // Exercise the size check directly so constructing the condition need not materialize a billion rows.
            final var append = SqlBuilder.class.getDeclaredMethod("appendPositionalTuples", List.class, int.class);
            append.setAccessible(true);
            final SqlBuilder builder = PSC.select("x").from("t");
            final var rows = Collections.nCopies(1 << 30, List.of(1, 2));
            final var failure = assertThrows(InvocationTargetException.class, () -> append.invoke(builder, rows, 2));
            assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            assertEquals("Too many placeholders for a row-value IN clause: 2147483648", failure.getCause().getMessage());
            assertSql("SELECT x FROM t WHERE x = ?", List.of(1), builder.where(Filters.eq("x", 1)).build());
        }

        @Test
        void testMultiColumnInBindsOrdinaryTuplesInOrderAcrossPolicies() {
            final List<List<Integer>> rows = new ArrayList<>();
            final List<Integer> expected = new ArrayList<>();
            expected.add(7);
            for (int i = 0; i < 40; i++) {
                final List<Integer> row = List.of(i, 100 - i);
                rows.add(row);
                expected.addAll(row);
            }
            final List<String> keys = List.of("userId", "itemId");
            final String tuples = "(?, ?), ".repeat(rows.size() - 1) + "(?, ?)";
            for (final boolean negate : List.of(false, true)) {
                final Condition membership = negate ? Filters.notIn(keys, rows) : Filters.in(keys, rows);
                final String operator = negate ? "NOT IN" : "IN";
                final SqlBuilder query = PSC.select("id").from("orders").where(Filters.and(Filters.eq("region", 7), membership));
                assertSql("SELECT id FROM orders WHERE (region = ?) AND ((user_id, item_id) " + operator + " (" + tuples + "))", expected, query.build());
                final SqlBuilder child = PSC.select("id").from("orders").where(membership);
                final SqlBuilder parent = NSC.select("id");
                assertThrows(IllegalArgumentException.class, () -> parent.from(child, "c"));
                assertSql("SELECT id FROM orders WHERE (user_id, item_id) " + operator + " (" + tuples + ")", expected.subList(1, expected.size()),
                        child.build());
                assertSql("SELECT id FROM people", List.of(), parent.from("people").build());
            }
        }

        @Test
        void testMultiColumnInPreservesExpressionsAndCustomRowAccess() {
            final Condition mixed = Filters.in(List.of("userId", "itemId"), List.of(List.of(1, Filters.expr("otherId")), List.of(Filters.QME, 4)));
            assertSql("SELECT id FROM orders WHERE (user_id, item_id) IN ((?, other_id), (?, ?))", List.of(1, 4),
                    PSC.select("id").from("orders").where(mixed).build());

            final Collection<Integer> row = new AbstractCollection<>() {
                private int sizeReads;

                @Override
                public int size() {
                    assertEquals(1, ++sizeReads, "A custom row's size must be captured once");
                    return 2;
                }

                @Override
                public Iterator<Integer> iterator() {
                    return List.of(10, 11).iterator();
                }
            };
            final In custom = new In(List.of("a", "b"), List.of(List.of(1, 2))) {
                @Override
                public ImmutableList<?> values() {
                    return ImmutableList.wrap(List.of(row));
                }
            };
            assertSql("SELECT id FROM t WHERE (a, b) IN ((?, ?))", List.of(10, 11), PSC.select("id").from("t").where(custom).build());
        }

        @Test
        void testMultiColumnInRejectsMismatchedCustomRowWithoutRetainingEarlierParameters() {
            final In invalid = new In(List.of("a", "b"), List.of(List.of(1, 2))) {
                @Override
                public ImmutableList<?> values() {
                    return ImmutableList.wrap(List.of(List.of(1, 2), List.of(3)));
                }
            };
            final SqlBuilder builder = PSC.select("id").from("t");
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> builder.where(invalid));
            assertEquals("Each IN value row must have 2 elements, but found 1", error.getMessage());
            assertSql("SELECT id FROM t WHERE a = ?", List.of(4), builder.where(Filters.eq("a", 4)).build());
        }

        @Test
        void testMultiColumnMyBatisBindingsFollowRowOrder() {
            final Condition rows = Filters.in(List.of("userId", "itemId"), List.of(List.of(1, 2), List.of(3, 4)));
            assertSql("SELECT id FROM t WHERE (user_id, item_id) IN ((#{userId1}, #{itemId1}), (#{userId2}, #{itemId2}))", List.of(1, 2, 3, 4),
                    MSC.select("id").from("t").where(rows).build());
        }

        @Test
        void testAppendBoundSubqueryCannotCloseOuterMyBatisMarker() {
            final SqlBuilder parent = MSC.select("'#{open' AS label").from("t");
            try {
                // There is no closing brace in the source. Rewriting '?' as a named binding would introduce one.
                final SubQuery child = new SubQuery("SELECT id FROM u WHERE active = ?", List.of(true));
                final var failure = assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(child)));
                assertEquals("A raw subquery must not contain '}' while the preceding SQL leaves a MyBatis #{...} marker open", failure.getMessage());
            } finally {
                parent.releaseResources();
            }
        }

        @Test
        void testNullComparisonsDoNotConsumeBindings() {
            for (final Operator operator : List.of(Operator.NOT_EQUAL, Operator.NOT_EQUAL_ANSI, Operator.IS_NOT)) {
                assertSql("SELECT id FROM orders WHERE user_id IS NOT NULL", List.of(),
                        PSC.select("id").from("orders").where(new Binary("userId", operator, null)).build());
            }
        }

        @Test
        void testPositionalRunsPreserveOrderAcrossChunkAndExpressionBoundaries() {
            final List<Object> values = new ArrayList<>(Collections.nCopies(1000, 1));
            values.add(Filters.expr("NULL"));
            values.addAll(Collections.nCopies(1001, 2));
            final SP result = PSC.select("id").from("orders").where(Filters.in("id", values)).build();
            assertEquals("SELECT id FROM orders WHERE id IN (" + "?, ".repeat(1000) + "NULL" + ", ?".repeat(1001) + ")", result.query());
            values.remove(1000);
            assertEquals(values, result.parameters());
        }

        @Test
        void testRawSubQueryPlaceholderRewritingCoversSpacingNegativeLiteralsAndOpenMyBatisMarker() {
            assertSql("SELECT id FROM t WHERE EXISTS (  SELECT id FROM u WHERE a=:param AND b=:param_2 AND c=:param_3)", List.of(1, 2, 3),
                    NSC.select("id").from("t").where(Filters.exists(new SubQuery("  SELECT id FROM u WHERE a=? AND b=?AND c=?", List.of(1, 2, 3)))).build());
            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u WHERE x$ :param=1 AND arr[1: :param_2] = 2)", List.of(1, 2),
                    NSC.select("id").from("t").where(Filters.exists(new SubQuery("SELECT id FROM u WHERE x$?=1 AND arr[1:?] = 2", List.of(1, 2)))).build());
            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u WHERE a = - -5)", List.of(),
                    Dsl.SCSB.select("id").from("t").where(Filters.exists(new SubQuery("SELECT id FROM u WHERE a = -?", List.of(-5)))).build());

            // MySQL RAW_SQL literal doubles backslashes in strings while leaving numbers and booleans unquoted.
            assertSql("SELECT id FROM t WHERE (p = 'C:\\\\dir') AND (n = 42) AND (b = true)", List.of(),
                    dialect(Dsl.SCSB, "MySQL").select("id")
                            .from("t")
                            .where(Filters.and(Filters.eq("p", "C:\\dir"), Filters.eq("n", 42), Filters.eq("b", true)))
                            .build());

            // RAW_SQL value containing '}' cannot close an unclosed '#{' inside the subquery or in the parent SQL.
            final SqlBuilder subOpen = Dsl.SCSB.select("id").from("t");
            try {
                assertThrows(IllegalArgumentException.class,
                        () -> subOpen.where(Filters.exists(new SubQuery("SELECT '#{open' FROM u WHERE a = ?", List.of("}")))));
            } finally {
                subOpen.releaseResources();
            }
            final SqlBuilder parentOpen = Dsl.SCSB.select("'#{open' AS label").from("t");
            try {
                assertThrows(IllegalArgumentException.class,
                        () -> parentOpen.where(Filters.exists(new SubQuery("SELECT id FROM u WHERE a = ?", List.of("}")))));
            } finally {
                parentOpen.releaseResources();
            }
        }

        @Test
        void testJournalConversionGrowsReplacedAliasMapsAcrossNestedCheckpoints() throws ReflectiveOperationException {
            final Method mutateAtomically = AbstractQueryBuilder.class.getDeclaredMethod("mutateAtomically", boolean.class, Runnable.class);
            mutateAtomically.setAccessible(true);

            final SqlBuilder builder = PSC.select("id").from(Account.class, "a");
            final SqlBuilder donor = PSC.select("id").from("u");
            try {
                builder.nextNamedParameterName("seed");
                final Map<String, Map<String, QueryUtil.ColumnInfo>> originalAliases = builder._aliasPropColumnNameMap;
                final Map<String, Map<String, QueryUtil.ColumnInfo>> map1 = new LinkedHashMap<>(originalAliases);
                final Map<String, Map<String, QueryUtil.ColumnInfo>> map2 = new LinkedHashMap<>(originalAliases);
                final Map<String, Map<String, QueryUtil.ColumnInfo>> map3 = new LinkedHashMap<>(originalAliases);
                final Map<String, Map<String, QueryUtil.ColumnInfo>> map4 = new LinkedHashMap<>(originalAliases);

                final Runnable level4 = () -> {
                    builder._aliasPropColumnNameMap = map4;
                    builder.adoptNamedParameterOccurrences(donor);
                    throw new IllegalStateException("rollback");
                };
                final Runnable level3 = () -> {
                    builder._aliasPropColumnNameMap = map3;
                    invokeMutate(mutateAtomically, builder, level4);
                };
                final Runnable level2Duplicate = () -> {
                    builder._aliasPropColumnNameMap = map1;
                    invokeMutate(mutateAtomically, builder, level3);
                };
                final Runnable level1 = () -> {
                    builder._aliasPropColumnNameMap = map2;
                    invokeMutate(mutateAtomically, builder, level2Duplicate);
                };
                final Runnable level0 = () -> {
                    builder._aliasPropColumnNameMap = map1;
                    invokeMutate(mutateAtomically, builder, level1);
                };

                assertThrows(IllegalStateException.class, () -> invokeMutate(mutateAtomically, builder, level0));
                assertEquals(originalAliases, builder._aliasPropColumnNameMap);
                assertSql("SELECT a.id AS \"id\" FROM account a", List.of(), builder.build());
            } finally {
                donor.releaseResources();
            }
        }

        private void invokeMutate(final Method mutateAtomically, final SqlBuilder builder, final Runnable action) {
            try {
                mutateAtomically.invoke(builder, false, action);
            } catch (final InvocationTargetException e) {
                if (e.getCause() instanceof final RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new AssertionError(e.getCause());
            } catch (final ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static Dsl dialect(final String product) {
        return dialect(PSC, product);
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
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

    private static SP composedWithOverlappingNames(final Dsl dsl, final boolean retry) {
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

    private static String rawClause(final Dsl dsl, final String clause) {
        return dsl.select("id").from("t").where(Filters.exists(Filters.subQuery("u", List.of("id"), clause))).build().query();
    }

    private static boolean invokeIsInlineQueryForDialect(final Dsl dsl, final String query) throws Exception {
        final Method method = AbstractQueryBuilder.class.getDeclaredMethod("isInlineQueryForDialect", String.class);
        method.setAccessible(true);
        final SqlBuilder builder = dsl.select("1");
        try {
            return (Boolean) method.invoke(builder, query);
        } finally {
            builder.releaseResources();
        }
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
