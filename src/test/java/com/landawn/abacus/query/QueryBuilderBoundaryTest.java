package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.OperationType;

class QueryBuilderBoundaryTest {
    @Test
    void testAliasedWildcardsAndDuplicateAliasesRejectBeforeConsumingChild() {
        for (final SqlBuilder parent : List.of(PSC.select("* AS result"), PSC.select("p.* AS result"), PSC.select(Map.of("p.*", "result")),
                PSC.select(Map.of("COUNT(*) AS n", "total")))) {
            final SqlBuilder child = PSC.select("id").from("people").where(Filters.eq("status", 1));
            try {
                assertThrows(IllegalArgumentException.class, () -> parent.from(child, "p"));
                assertEquals(0, parent._sb.length());
                QueryTestSupport.assertSql("SELECT id FROM people WHERE status = ?", List.of(1), child.build());
            } finally {
                parent.releaseResources();
                child.releaseResources();
            }
        }
        QueryTestSupport.assertSql("SELECT p.*, COUNT(*) AS total FROM people p", List.of(), PSC.select("p.*", "COUNT(*) AS total").from("people p").build());
        QueryTestSupport.assertSql("SELECT CAST(id AS varchar) AS \"label\" FROM people", List.of(),
                PSC.select(Map.of("CAST(id AS varchar)", "label")).from("people").build());
    }

    @Test
    void testCompoundOrderByPrefersAResultLabelOverAnEntityExpansion() {
        // The subclass path decides whether to expand a sub-entity before calling the single-column sort hook.
        final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
        };
        builder._op = OperationType.QUERY;
        builder._propOrColumnNames = List.of("id AS devices");
        QueryTestSupport.assertSql("SELECT acc.id AS devices FROM account acc UNION SELECT 1 ORDER BY devices DESC", List.of(),
                builder.from(Account.class).union("SELECT 1").orderBy("devices", SortDirection.DESC).build());
    }

    @Test
    void testCriteriaUsesTheValidatedPaginationThroughoutRendering() {
        final Limit page = new Limit("LIMIT 9999999999 OFFSET 3") {
            private int expressionReads;
            private int offsetReads;

            @Override
            public String expression() {
                return ++expressionReads == 1 ? super.expression() : null;
            }

            @Override
            public String offsetLiteral() {
                return ++offsetReads == 1 ? super.offsetLiteral() : null;
            }
        };
        final Criteria criteria = Criteria.builder().where(Filters.eq("id", 7)).orderBy("name").limit(page).build();

        QueryTestSupport.assertSql("SELECT id FROM t WHERE id = ? ORDER BY name LIMIT 9999999999 OFFSET 3", List.of(7),
                PSC.select("id").from("t").append(criteria).build());
    }

    @Test
    void testCrossJoinChecksForConnectorsAcrossMultipleComments() {
        final SqlBuilder builder = PSC.select("id").from("t");
        assertThrows(IllegalArgumentException.class, () -> builder.crossJoin("u /* one */ ON u.id = t.id /* two */"));
        QueryTestSupport.assertSql("SELECT id FROM t CROSS JOIN u /* one */ other /* two */", List.of(),
                builder.crossJoin("u /* one */ other /* two */").build());
    }

    @Test
    void testDialectSpecificHashCommentsKeepColumnBoundaries() {
        final Dsl mysql = dialect("MySQL");
        QueryTestSupport.assertSql("SELECT id FROM t WHERE first_name #tail\n= 1 #more\n", List.of(),
                mysql.select("id").from("t").where("firstName /* note */#tail\n= 1 /* note */#more").build());
        QueryTestSupport.assertSql("SELECT id FROM t WHERE first_name", List.of(), mysql.select("id").from("t").where("firstName #").build());
        QueryTestSupport.assertSql("SELECT id FROM t WHERE id # 2 = 1", List.of(),
                dialect("PostgreSQL").select("id").from("t").where("id # 2 = 1 /* comment */").build());
    }

    @Test
    void testEntityAliasRequiresACompleteIndexHint() {
        final SqlBuilder builder = PSC.select("id");
        for (final String hint : List.of("USE HASH (idx)", "FORCE INDEX FOR GROUP (idx)", "IGNORE KEY FOR FILTER (idx)", "USE INDEX", "WITH NOLOCK")) {
            assertThrows(IllegalArgumentException.class, () -> builder.from(Account.class, "a " + hint), hint);
        }
        QueryTestSupport.assertSql("SELECT a.id AS \"id\" FROM account a USE INDEX FOR ORDER BY (idx)", List.of(),
                builder.from(Account.class, "a USE INDEX FOR ORDER BY (idx)").build());
    }

    @Test
    void testFragmentValidationIdentifiesTheOffendingMapKey() {
        final IllegalArgumentException nonString = assertThrows(IllegalArgumentException.class,
                () -> AbstractQueryBuilder.checkSqlFragmentKeysNotBlank(Map.of(42, "value"), "columns"));
        assertEquals("columns keys must be non-blank strings, but found: 42", nonString.getMessage());
        final IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                () -> AbstractQueryBuilder.checkSqlFragmentKeysNotBlank(Map.of(" ", "value"), "columns"));
        assertEquals("Key in columns must not be null, empty, or blank", blank.getMessage());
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
    void testJoinAfterCommaRequiresItsOwnConnector() {
        final String source = "orders o ON o.id = t.id, users u";
        QueryTestSupport.assertSql("SELECT id FROM t JOIN " + source, List.of(), PSC.select("id").from("t").join(source).build());
        final String joined = "orders o ON o.id = t.id POSITIONAL JOIN items i ON i.id = o.id";
        QueryTestSupport.assertSql("SELECT id FROM t JOIN " + joined, List.of(), PSC.select("id").from("t").join(joined).build());
        final SqlBuilder incomplete = PSC.select("id").from("t").join(source + " JOIN items i");
        assertThrows(IllegalStateException.class, incomplete::build);
    }

    @Test
    void testLimitAndOffsetCannotReplaceAnEarlierLimit() {
        final SqlBuilder builder = PSC.select("id").from("t").limit(2);
        assertEquals("'LIMIT' has already been set and cannot be set again", assertThrows(IllegalStateException.class, () -> builder.limit(3, 4)).getMessage());
        QueryTestSupport.assertSql("SELECT id FROM t LIMIT 2", List.of(), builder.build());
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
            QueryTestSupport.assertSql("SELECT id FROM orders WHERE (region = ?) AND ((user_id, item_id) " + operator + " (" + tuples + "))", expected,
                    query.build());
            final SqlBuilder child = PSC.select("id").from("orders").where(membership);
            final SqlBuilder parent = Dsl.NSC.select("id");
            assertThrows(IllegalArgumentException.class, () -> parent.from(child, "c"));
            QueryTestSupport.assertSql("SELECT id FROM orders WHERE (user_id, item_id) " + operator + " (" + tuples + ")", expected.subList(1, expected.size()),
                    child.build());
            QueryTestSupport.assertSql("SELECT id FROM people", List.of(), parent.from("people").build());
        }
    }

    @Test
    void testMultiColumnInPreservesExpressionsAndCustomRowAccess() {
        final Condition mixed = Filters.in(List.of("userId", "itemId"), List.of(List.of(1, Filters.expr("otherId")), List.of(Filters.QME, 4)));
        QueryTestSupport.assertSql("SELECT id FROM orders WHERE (user_id, item_id) IN ((?, other_id), (?, ?))", List.of(1, 4),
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
        QueryTestSupport.assertSql("SELECT id FROM t WHERE (a, b) IN ((?, ?))", List.of(10, 11), PSC.select("id").from("t").where(custom).build());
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
        QueryTestSupport.assertSql("SELECT id FROM t WHERE a = ?", List.of(4), builder.where(Filters.eq("a", 4)).build());
    }

    @Test
    void testMultiColumnMyBatisBindingsFollowRowOrder() {
        final Condition rows = Filters.in(List.of("userId", "itemId"), List.of(List.of(1, 2), List.of(3, 4)));
        QueryTestSupport.assertSql("SELECT id FROM t WHERE (user_id, item_id) IN ((#{userId1}, #{itemId1}), (#{userId2}, #{itemId2}))", List.of(1, 2, 3, 4),
                Dsl.MSC.select("id").from("t").where(rows).build());
    }

    @Test
    void testNullComparisonsDoNotConsumeBindings() {
        for (final Operator operator : List.of(Operator.NOT_EQUAL, Operator.NOT_EQUAL_ANSI, Operator.IS_NOT)) {
            QueryTestSupport.assertSql("SELECT id FROM orders WHERE user_id IS NOT NULL", List.of(),
                    PSC.select("id").from("orders").where(new Binary("userId", operator, null)).build());
        }
    }

    @Test
    void testRawClauseChecksParenthesesAcrossCommentReadings() {
        final SqlBuilder builder = PSC.select("id").from("t");
        try {
            builder.checkRawClauseSubQuery("SELECT id FROM t WHERE (a = 1 /* one */ AND b = 2 /* two */)");
            assertThrows(IllegalArgumentException.class, () -> builder.checkRawClauseSubQuery("SELECT id FROM t WHERE (a = 1 /* one */ AND b = 2 /* two */"));
        } finally {
            builder.releaseResources();
        }
    }

    @Test
    void testSetOperandsSkipCommentsAndNestedParenthesesInTheirOwnDialect() {
        final String operand = "(SELECT abs(1) /* ) */ + 2 -- )\n)";
        QueryTestSupport.assertSql("SELECT id FROM t UNION " + operand, List.of(), PSC.select("id").from("t").union(operand).build());
        final String temp = "(SELECT ##stage\n)";
        QueryTestSupport.assertSql("SELECT id FROM t UNION " + temp, List.of(), PSC.select("id").from("t").union(temp).build());
        final String xor = "(SELECT 5 # 2)";
        QueryTestSupport.assertSql("SELECT id FROM t UNION " + xor + "\n", List.of(), dialect("PostgreSQL").select("id").from("t").union(xor).build());

        final SqlBuilder builder = PSC.select("id").from("t");
        for (final String query : List.of("(SELECT 1 /* open)", "(/* open SELECT 1)", "(SELECT 1) /* open", "(SELECT 1 + (2)")) {
            assertThrows(IllegalArgumentException.class, () -> builder.union(query), query);
        }
        QueryTestSupport.assertSql("SELECT id FROM t UNION SELECT 2", List.of(), builder.union("SELECT 2").build());
    }

    @Test
    void testSingleSetColumnSharesCollectionRenderingAndKeepsSubclassHook() {
        for (final Dsl dsl : List.of(PSC, Dsl.NSC, Dsl.MSC)) {
            final List<String> columns = List.of("userId", "\"a=b\"", "amount = amount + 1");
            final var expected = dsl.update("orders").set(columns).where(Filters.eq("id", 4)).build();
            final SqlBuilder builder = dsl.update("orders").set(columns.get(0));
            assertThrows(IllegalArgumentException.class, () -> builder.set("bad--name"));
            QueryTestSupport.assertSql(expected.query(), expected.parameters(),
                    builder.set((Object) columns.get(1)).set(columns.get(2)).where(Filters.eq("id", 4)).build());
        }

        final SqlBuilder custom = new SqlBuilder(PSC.sqlDialect()) {
            @Override
            public SqlBuilder set(final Collection<String> columns) {
                assertEquals(List.of("displayName"), columns);
                return super.set(List.of("overrideName"));
            }
        };
        custom._op = OperationType.UPDATE;
        custom._tableName = "people";
        QueryTestSupport.assertSql("UPDATE people SET override_name = ?", List.of(), custom.set("displayName").build());
    }

    @Test
    void testStagedDeleteRevalidatesTheTargetWhenRendered() {
        // A subclass can supply the target directly, bypassing the DSL's factory checks.
        final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
        };
        builder._op = OperationType.DELETE;
        builder._tableName = "/* missing table */";
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, builder::build);
        assertEquals("tableName must contain more than comments: /* missing table */", failure.getMessage());
    }

    @Test
    void testUsingParenthesizedListIsWrappedOnlyOnceAcrossOverloads() {
        final String columns = " (id, firstName, \"region, (old)\") ";
        for (final SqlBuilder builder : List.of(PSC.select("*").from(Account.class, "a").join("people p").using(columns),
                PSC.select("*").from(Account.class, "a").join("people p").using(new String[] { columns }),
                PSC.select("*").from(Account.class, "a").join("people p").using(List.of(columns)))) {
            QueryTestSupport.assertSql("SELECT * FROM account a JOIN people p USING (id, first_name, \"region, (old)\") WHERE a.id = ?", List.of(42),
                    builder.where(Filters.eq("id", 42)).build());
        }
    }

    @Test
    void testUsingRechecksColumnsRenderedBySubclassBeforeCommitting() {
        final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
            @Override
            protected void appendColumnName(final String name) {
                switch (name) {
                    case "legacyId" -> _sb.append("legacy_id /* old */");
                    case "deleted" -> _sb.append("");
                    case "broken" -> _sb.append("a,,b");
                    default -> super.appendColumnName(name);
                }
            }
        };
        builder._op = OperationType.QUERY;
        builder._propOrColumnNames = List.of("id");
        builder.from("orders").join("items");
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> builder.using("id", "legacyId"));
        assertTrue(failure.getMessage().contains("SQL comment token"), failure.getMessage());
        for (final String column : List.of("deleted", "broken")) {
            assertThrows(IllegalArgumentException.class, () -> builder.using("id", column));
            assertThrows(IllegalArgumentException.class, () -> builder.on(Filters.using("id", column)));
        }
        QueryTestSupport.assertSql("SELECT id FROM orders JOIN items USING (id, user_id)", List.of(), builder.using("id", "userId").build());
    }

    @Test
    void testUsingRejectsMissingColumnsAndUnmatchedGroupsBeforeRetry() {
        final SqlBuilder builder = PSC.select("id").from("orders").join("items");
        for (final String malformed : List.of(",id", "id,", "id,,userId", "id,\u0001,userId", "(id,  ,userId)", "(id", "id)", "(id), (userId)")) {
            assertThrows(IllegalArgumentException.class, () -> builder.using(malformed), malformed);
            assertThrows(IllegalArgumentException.class, () -> builder.using(List.of(malformed)), malformed);
            assertThrows(IllegalArgumentException.class, () -> builder.using("region", malformed), malformed);
        }
        QueryTestSupport.assertSql("SELECT id FROM orders JOIN items USING (id, \"a,,b\", [x)])", List.of(), builder.using("id", "\"a,,b\"", "[x)]").build());
    }

    @Test
    void testUsingRequiresParenthesesFromCustomConditionsAndHonorsDialectQuotes() {
        final Using bare = new Using("id") {
            @Override
            public Condition condition() {
                return Filters.expr("id");
            }
        };
        final Dsl sqlite = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("SQLite")).build());
        final SqlBuilder builder = sqlite.select("*").from("orders").join("items");
        assertThrows(IllegalArgumentException.class, () -> builder.on(bare));
        // SQL Server permits ]] in a bracketed name. SQLite closes the name at the first ].
        assertThrows(IllegalArgumentException.class, () -> builder.using("id, [x]]'quoted]"));
        QueryTestSupport.assertSql("SELECT * FROM orders JOIN items USING (id, [a,b])", List.of(), builder.using("id, [a,b]").build());
    }

    @Test
    void testUsingValidationLeavesTheJoinAvailableAfterFailure() {
        final SqlBuilder builder = PSC.select("id").from("orders").join("items");
        assertThrows(IllegalArgumentException.class, () -> builder.using("( ( )  )"));
        assertThrows(IllegalArgumentException.class, () -> builder.using("id", " "));
        QueryTestSupport.assertSql("SELECT id FROM orders JOIN items USING (id, user_id)", List.of(), builder.using("id", "userId").build());
    }

    @Test
    void testSetAssignmentSeparatesSubscriptsFromRightHandArrays() {
        final SqlBuilder builder = PSC.update("t");
        for (final String marker : List.of(":\uD800", "?\uDC00")) {
            assertThrows(IllegalArgumentException.class, () -> builder.set("items = [" + marker + "]"));
        }
        QueryTestSupport.assertSql("UPDATE t SET items = ARRAY[1,2,3], payload['='][event_count = 1] = ?, note = '[a=b]'", List.of(),
                builder.set(List.of("items = ARRAY[1,2,3]", "payload['='][eventCount = 1]", "note = '[a=b]'")).build());
        QueryTestSupport.assertSql("UPDATE t SET payload['='][event_count = 1] = value WHERE id = ?", List.of(7),
                PSC.update("t").set("payload['='][eventCount = 1] = value").where(Filters.eq("id", 7)).build());
    }

    @Test
    void duplicateMappedSetColumnsRollBackBeforeRetry() {
        final SqlBuilder builder = PSC.update("profile", AbstractQueryBuilderTest.DivergentColumnProfile.class);
        assertThrows(IllegalArgumentException.class, () -> builder.set(List.of("fullName", "f_name")));
        assertEquals("UPDATE profile SET f_name = ?, id = id + 1", builder.set(List.of("fullName", "id = id + 1")).build().query());
    }

    @Test
    void booleanRenderingPreservesSubclassDispatchAndSingleOperandJunctions() {
        class RecordingBuilder extends SqlBuilder {
            final List<Condition> visited = new java.util.ArrayList<>();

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
    void selfSeedingAndCollidingCustomTokens() {
        final SqlBuilder query = Dsl.NSC.select("*").from("u").where(Filters.eq("id", 1));
        assertThrows(IllegalArgumentException.class, () -> query.seedNamedParameterOccurrences(query));
        assertEquals("SELECT * FROM u WHERE id = :id", query.build().query());

        final Dsl custom = Dsl.forDialect(
                Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name.endsWith("_2") ? name : "shared")).build());
        final var predicate = Filters.and(Filters.eq("a", 1), Filters.eq("b", 2));
        final String sql = custom.select("*").from("t").where(predicate).union(custom.select("*").from("u").where(predicate)).build().query();
        assertTrue(sql.endsWith("WHERE (a = @a_2) AND (b = @a_2)"), sql);
    }

    @Test
    void tableMappingsAreCheckedForImplicitAndExplicitQualifiers() {
        assertThrows(IllegalArgumentException.class, () -> PSC.select("child.id").from(Parent.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("p.child.id").from(Parent.class, "p"));
        assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(InvalidChild.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.update(InvalidChild.class, java.util.Set.of()));
        assertThrows(IllegalArgumentException.class, () -> PSC.selectCountFrom(InvalidChild.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").innerJoin(PaddedTable.class, "p"));
        final SqlBuilder into = PSC.select("id", "a.devices.name").into(Account.class);
        try {
            assertThrows(IllegalArgumentException.class, () -> into.from("t a"));
        } finally {
            into.releaseResources();
        }
    }

    @Table(name = " addresses ")
    public static class PaddedTable {
        public int id;
    }

    @Table(name = "/* old */", alias = "c")
    public static class InvalidChild {
        public int id;
    }

    @Table(name = "parents")
    public static class Parent {
        public int id;
        public InvalidChild child;
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static String rawClause(final Dsl dsl, final String clause) {
        return dsl.select("id").from("t").where(Filters.exists(Filters.subQuery("u", List.of("id"), clause))).build().query();
    }

    @Test
    void rawClausesRetainOnlyLiteralMarkers() {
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
    void ambiguousDefaultRawClausesAreCheckedAcrossReadings() {
        for (final String clause : List.of("WHERE note = 'it\\'s' AND id = ?", "WHERE note = 'it\\'s') OR (1 = 1", "WHERE (a = 1 -- c\r)",
                "WHERE x = 1 /* outer /* inner */ -- */ ) OR (y = 2")) {
            assertThrows(IllegalArgumentException.class, () -> rawClause(PSC, clause), clause);
        }
        for (final String literal : List.of("q'[a'; SELECT 2 -- ]'", "q'[a'; SELECT 2")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("t").where(Filters.exists(Filters.subQuery("SELECT " + literal))).build());
        }
        assertThrows(IllegalArgumentException.class, () -> PSC.update("t").set("a = q'[x' -- note").where(Filters.eq("id", 1)).build());
    }

    @Test
    void quotedBlockOpenersAreDataInExplicitDialects() {
        final Dsl pg = dialect("PostgreSQL");
        final Dsl ms = dialect("SQL Server");
        assertEquals("SELECT id FROM t WHERE path = $$/api/*$$", pg.select("id").from("t").where("path = $$/api/*$$").build().query());
        assertEquals("SELECT MAX([cost/*]) AS maxCost FROM t", ms.select("MAX([cost/*]) AS maxCost").from("t").build().query());
        for (final String name : List.of("[a/*b]", " [a/*b] ")) {
            assertTrue(ms.select("*").from("t").orderBy(name).build().query().contains("[a/*b]"));
            // Standalone condition constructors lack a dialect and reject ambiguous bracket text.
            assertTrue(ms.select("*").from("t").where(name + " = 1").build().query().contains("[a/*b]"));
            assertTrue(ms.update("t").set(name, 1).build().query().contains("[a/*b]"));
        }
        assertThrows(IllegalArgumentException.class, () -> pg.select("*").from("t").where("a = $$/*$$ /* open"));
        assertThrows(IllegalArgumentException.class, () -> ms.select("*").from("t").orderBy("[a/*b] /* open"));
    }

    @Test
    void mysqlHashCommentsPreserveLineBoundariesAndColumnMappings() {
        final Dsl my = dialect("MySQL");
        for (final String comment : List.of("# old", "## old")) {
            assertEquals("SELECT DISTINCT id FROM t", my.select("id").distinctOn(comment).from("t").build().query());
            assertEquals("SELECT DISTINCT ON (a " + comment + "\n) id FROM t", my.select("id").distinctOn("a " + comment).from("t").build().query());
        }
        assertEquals("SELECT * FROM t WHERE first_name=1 # note\nAND last_name=3 ## next\r\n AND middle_name=4",
                my.select("*").from("t").where("firstName=1 # note\nAND lastName=3 ## next\r\n AND middleName=4").build().query());
        assertTrue(my.select("*")
                .from("profile", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                .where("id = 1 # note\nAND fullName = 'Ann'")
                .build()
                .query()
                .endsWith("AND f_name = 'Ann'"));
        assertEquals("SELECT * FROM t WHERE a = ? # note\nAND b = ?", my.select("*").from("t").where("a = ? /* c */# note\nAND b = ?").build().query());
        final String sql = my.select("*").from("t").where("active = 1 # old\rcontinued").orderBy("id").build().query();
        assertTrue(sql.contains("# old\rcontinued\n") && sql.endsWith("ORDER BY id"), sql);
        assertTrue(
                my.select("*").from("t").where("-- Keep comments\nactive = 1 # old\r/* open").orderBy("id").build().query().contains("/* open\n ORDER BY id"));
    }

    @Test
    void nestedPredicatesUseDialectComments() {
        for (final String product : List.of("MySQL", "H2")) {
            final Dsl dsl = dialect(product);
            final String prefix = ("H2".equals(product) ? "//" : "##") + " note\n";
            final var invalid = Filters.expr(prefix + "WHERE a = 1");
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").where(Filters.and(invalid, Filters.eq("b", 2))));
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").having(Filters.not(invalid)));
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").innerJoin("u").on(Filters.not(invalid)));
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").innerJoin("u").on(Filters.on(invalid)));
            for (final Criteria criteria : List.of(Criteria.builder().where(invalid).build(), Criteria.builder().having(invalid).build(),
                    Criteria.builder().join("u", Filters.not(invalid)).build())) {
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(criteria));
            }
            assertTrue(dsl.select("*").from("t").where(Filters.not(Filters.expr(prefix + "a = 1"))).build().query().contains("a = 1"));
        }
    }

    @Test
    void largeFetchInDmlUsesTheSameSyntaxAsIntSizedLimits() {
        for (final Dsl dsl : List.of(PSC, dialect("H2"))) {
            for (final String prefix : List.of("", "OFFSET 0 ROWS ")) {
                final Limit limit = new Limit(prefix + "FETCH FIRST 2147483648 ROWS ONLY");
                assertEquals("DELETE FROM t LIMIT 2147483648", dsl.deleteFrom("t").append(limit).build().query());
                assertEquals("UPDATE t SET id = ? LIMIT 2147483648", dsl.update("t").set("id", 1).append(limit).build().query());
            }
        }
        final SqlBuilder query = dialect("PostgreSQL").select("id").from("t").append(new Limit("FETCH FIRST 2147483648 ROWS ONLY"));
        assertThrows(IllegalStateException.class, () -> query.offset(5));
        assertTrue(query.build().query().endsWith("FETCH FIRST 2147483648 ROWS ONLY"));
    }

    @Test
    void defaultTableAndAliasValidationAccountsForComments() {
        final String nested = "/* outer /* inner */ still hidden */";
        assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(nested));
        for (final String alias : List.of(nested, "-- note\r u", "## note", "AS ##comment", "\"a\\\"\" AS")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(PSC.select("id").from("t"), alias), alias);
        }
        for (final String fragment : List.of("u $$#$$ ON u.id = t.id", "u $$ -- $$ ON u.id = t.id")) {
            assertThrows(IllegalStateException.class, () -> PSC.select("*").from("t").innerJoin(fragment).where("t.id = 1").build());
        }
        for (final String comment : List.of("-- old\n", "/* old */")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.update(comment));
            assertThrows(IllegalArgumentException.class, () -> PSC.update(comment, Account.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(comment));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(comment, Account.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectCountFrom(comment));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from(List.of(comment))).getMessage().contains("tableNames[0]"));
        }
    }

    @Test
    void compoundOrderingUsesTheExactEmittedLabel() {
        final Dsl pg = dialect("PostgreSQL");
        for (final String name : List.of("a\\", "a\\\\", "a\\\\\\")) {
            final String order = pg.select(Map.of("1", name)).from("t").union("SELECT 1 FROM u").orderBy(name).build().query();
            assertTrue(order.endsWith("ORDER BY \"" + name + "\""), order);
        }
        for (final String column : List.of("\"a\\\\\" AS x", "\"a\\\"\"b\" AS x")) {
            final String order = pg.select(column, "firstName").from("t").union("SELECT 1, first_name FROM u").orderBy("firstName").build().query();
            assertTrue(order.endsWith("ORDER BY \"firstName\""), order);
        }
    }

    @Test
    void arrayMarkersInRawSubqueriesMustHaveBindings() {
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
    void commentsCannotConsumeFollowingClauses() {
        assertEquals("SELECT * FROM t WHERE first_name # other_col ORDER BY id",
                dialect("PostgreSQL").select("*").from("t").where("firstName # otherCol -- note").orderBy("id").build().query());
        assertTrue(PSC.select("*").from("t").orderBy(" [a/*b] ").build().query().contains("[a/*b]"));
        assertTrue(PSC.update("t").set(" [a/*b] ", 1).build().query().contains("[a/*b]"));
        assertThrows(IllegalArgumentException.class, () -> dialect("PostgreSQL").select("COUNT(*) AS [a b]").into("t").from("s"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").orderBy("q'[a' -- evil"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").crossJoin("b q'[x' ON 1=1"));
        for (final String expr : List.of("q'[x' -- note ]'", "Q'[x' # note ]'")) {
            final String sql = PSC.update("t").set("a = " + expr).where(Filters.eq("id", 1)).build().query();
            assertTrue(sql.endsWith("\n WHERE id = ?"), sql);
        }
        // Under ProjectionBrackets, (arr)['a]'] is recognized as a subscript so the trailing -- comment is rejected in SET
        // (matching arr['a]'] -- [ -- and PostgreSQL) and separated by a newline in WHERE where comments are allowed.
        assertThrows(IllegalArgumentException.class, () -> PSC.update("t").set("a = (arr)['a]'] -- [ --"));
        for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
            assertTrue(dsl.select("*").from("t").where("(arr)['a]'] = '[' -- c").orderBy("id").build().query().endsWith("\n ORDER BY id"));
            assertTrue(dsl.select("*").from("t").where("a = (arr)['a]'] -- [ --").orderBy("id").build().query().endsWith("\n ORDER BY id"));
        }
        assertTrue(PSC.select("*").from("t").orderBy("q'[x' -- note ]'").limit(5).build().query().endsWith("\n LIMIT 5"));
        for (final String table : List.of("-- note\r u", "# note\r u")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(table));
            assertThrows(IllegalArgumentException.class, () -> PSC.update(table));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(table));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").innerJoin(table));
        }
        final SqlBuilder join = PSC.select("*").from("t").innerJoin("u /* /* */ ON u.id = t.id */");
        assertThrows(IllegalStateException.class, () -> join.where("t.id = 1"));
        assertTrue(join.on("u.id = t.id").build().query().endsWith("*/ ON u.id = t.id"));
    }

    @Test
    void standardProjectionStringsExposeOnlyTheCorrectDestinations() {
        assertTrue(PSC.select("DISTINCT ON ('C:\\' || 'x') id").into("target").from("t").build().query().startsWith("INSERT INTO target (id)"));
        assertTrue(PSC.select("t.arr['C:\\' || 'x']").into("target").from("t").build().query().startsWith("INSERT INTO target (arr['C:\\' || 'x'])"));
        assertTrue(PSC.select("'C:\\' AS p, E'a\\'b' AS q").into("target").from("t").build().query().startsWith("INSERT INTO target (p, q)"));
    }

    @Test
    void renderedSortKeysSurviveAsKeysOrFailBeforeBuild() {
        for (final String product : List.of("MySQL", "Oracle", "H2", "SQLite", "DB2")) {
            final Dsl dsl = dialect(product);
            final SqlBuilder builder = dsl.select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> builder.append(new OrderBy("#tmp ## x", SortDirection.DESC)), product);
            assertThrows(IllegalArgumentException.class, () -> builder.append(new GroupBy("#tmp ## x", SortDirection.DESC)), product);
            assertEquals("SELECT * FROM t ORDER BY id", builder.orderBy("id").build().query());
        }
        assertThrows(IllegalArgumentException.class, () -> dialect("MySQL").select("*").from("t").append(new OrderBy("##tmp ## x", SortDirection.DESC)));
        assertTrue(PSC.select("*").from("t").append(new OrderBy("COALESCE(col, '#none')", "desc")).build().query().endsWith(", desc"));
        final Map<String, SortDirection> keys = new java.util.LinkedHashMap<>();
        keys.put("COALESCE(col, '#none')", SortDirection.ASC);
        keys.put("desc", SortDirection.ASC);
        assertTrue(PSC.select("*").from("t").append(new OrderBy(keys)).build().query().endsWith(", desc ASC"));
    }

    @Test
    void mysqlCommentBoundariesRetainTypeNamesAndCommentPolicy() {
        final Dsl my = dialect("MySQL");
        final String expr = "-- Keep comments\n/* c1 */ a = 1 # note\n/* c2 */ AND firstName = 2";
        assertTrue(my.select("*").from("t").where(expr).build().query().endsWith("/* c1 */ a = 1 # note\n/* c2 */ AND first_name = 2"));
        for (final String part : List.of("CAST(x # note\nAS myCustomType)", "x :: # note\nmyCustomType", "x COLLATE # note\nmyCollation")) {
            final String sql = my.select("*").from("t").where(part + " = otherName").build().query();
            assertTrue(sql.contains(part.contains("COLLATE") ? "myCollation" : "myCustomType"), sql);
            assertTrue(sql.endsWith(" = other_name"), sql);
        }
    }

    @Test
    void aliasesAndCastsDoNotChangeTheMeaningOfProjectionItems() {
        final Dsl pg = dialect("PostgreSQL");
        assertTrue(pg.select("[1, 2] AS nums").into("t").from("s").build().query().startsWith("INSERT INTO t (nums)"));
        assertTrue(PSC.select("[:x, 1] AS outputAlias").into("archive").from("t").build().query().startsWith("INSERT INTO archive (output_alias)"));
        assertTrue(PSC.select("'C:\\' || 'x' AS path, id").into("target").from("t").build().query().startsWith("INSERT INTO target (path, id)"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("'C:\\' || 'x', t.*").into("target"));
        assertTrue(pg.select("\"a\\\" AS x", "firstName")
                .from("t")
                .union("SELECT 1, first_name FROM t2")
                .orderBy("firstName")
                .build()
                .query()
                .endsWith("ORDER BY \"firstName\""));
        assertTrue(pg.select("firstName")
                .from("account global /* outer /* inner */ JOIN */", Account.class)
                .where(Filters.eq("firstName", "Ada"))
                .build()
                .query()
                .endsWith("WHERE global.first_name = ?"));
        assertFalse(PSC.select("firstName").from("tbl[1] [2]", Account.class).build().query().contains("[2].first_name"));
    }

    @Test
    void resultAliasesDoNotSelectTablesAndSiblingPathsHaveAnOwner() {
        final Selection labeled = Selection.builder(Account.class)
                .tableAlias("a")
                .classAlias("acc")
                .includedPropNames(List.of("COUNT(*) AS devices.name"))
                .build();
        assertEquals("SELECT COUNT(*) AS \"acc.devices.name\" FROM account a", PSC.selectFrom(labeled).build().query());
        final Selection account = Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id")).build();
        final Selection person = Selection.builder(Person.class).tableAlias("p").includedPropNames(List.of("a.devices.name")).build();
        assertThrows(IllegalArgumentException.class, () -> PSC.select(List.of(account, person)).into("archive"));
        final Selection first = person.toBuilder().includedPropNames(List.of("DISTINCT a.devices.name AS n")).build();
        assertThrows(IllegalArgumentException.class, () -> PSC.select(List.of(first, account)).into("archive"));
        final Selection both = Selection.builder(Person.class).includedPropNames(List.of("homeAddress.id", "workAddress.id")).build();
        assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(both));
    }

    @Test
    void operatorsAndDirectedKeysSurviveOnlyInTheIntendedDialect() {
        final Dsl pg = dialect("PostgreSQL");
        for (final String literal : List.of("'a'\n'b'", "$$a  b$$", "'C:\\'")) {
            assertEquals("SELECT * FROM t WHERE first_name # other_col = " + literal,
                    pg.select("*").from("t").where("firstName # otherCol = " + literal).build().query());
        }
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").append(new OrderBy("#tmp ## x", SortDirection.DESC)));
        assertEquals("SELECT * FROM t ORDER BY #temp.id DESC",
                dialect("SQL Server").select("*").from("t").append(new OrderBy("#temp.id", SortDirection.DESC)).build().query());
    }

    @Test
    void compoundOrderingUnescapesBackslashesAcrossNonMysqlQuoteStyles() {
        final Dsl pg = dialect("PostgreSQL");
        final Dsl ms = dialect("SQL Server");
        final Dsl pgBacktick = Dsl.forDialect(pg.sqlDialect().toBuilder().identifierQuote(SqlDialect.IdentifierQuote.BACKTICK).build());

        for (final String name : List.of("a\\", "a\\\\")) {
            final String msOrder = ms.select(Map.of("1", name)).from("t").union("SELECT 1 FROM u").orderBy(name).build().query();
            assertTrue(msOrder.endsWith("ORDER BY \"" + name + "\""), msOrder);
            final String btOrder = pgBacktick.select(Map.of("1", name)).from("t").union("SELECT 1 FROM u").orderBy(name).build().query();
            assertTrue(btOrder.endsWith("ORDER BY `" + name + "`"), btOrder);
        }

        // Even when an emitted label uses the other quote character (e.g., `a\` on a double-quote dialect or "a\" on a
        // backtick dialect), firstOperandResultColumns must undo the backslash doubling introduced by projectionForLabelScan.
        final SqlBuilder pgWithBacktickAlias = pg.select(Map.of("1", "a\\")).from("t");
        final SqlBuilder pgBacktickWithDoubleAlias = pgBacktick.select(Map.of("1", "a\\")).from("t");
        try {
            final int qStart = pgWithBacktickAlias._sb.indexOf("\"a\\\"");
            pgWithBacktickAlias._sb.replace(qStart, qStart + 4, "`a\\`");
            pgWithBacktickAlias.union("SELECT 1 FROM u").orderBy("`a\\`");
            assertTrue(pgWithBacktickAlias._propColumnNameMap.containsKey("`a\\`"));
            assertFalse(pgWithBacktickAlias._propColumnNameMap.containsKey("`a\\\\`"));
            assertEquals("`a\\`", pgWithBacktickAlias._propColumnNameMap.get("`a\\`").columnName());
            assertTrue(pgWithBacktickAlias.build().query().endsWith("ORDER BY `a\\`"));

            final int btStart = pgBacktickWithDoubleAlias._sb.indexOf("`a\\`");
            pgBacktickWithDoubleAlias._sb.replace(btStart, btStart + 4, "\"a\\\"");
            pgBacktickWithDoubleAlias.union("SELECT 1 FROM u").orderBy("a\\");
            // PostgreSQL recognizes "..." as an identifier quote even when configured with BACKTICK for generated aliases,
            // so "a\" unquotes to key "a\" while keeping its un-doubled emitted label "\"a\\\"".
            assertTrue(pgBacktickWithDoubleAlias._propColumnNameMap.containsKey("a\\"));
            assertFalse(pgBacktickWithDoubleAlias._propColumnNameMap.containsKey("a\\\\"));
            assertEquals("\"a\\\"", pgBacktickWithDoubleAlias._propColumnNameMap.get("a\\").columnName());
            assertTrue(pgBacktickWithDoubleAlias.build().query().endsWith("ORDER BY \"a\\\""));
        } finally {
            pgWithBacktickAlias.releaseResources();
            pgBacktickWithDoubleAlias.releaseResources();
        }
    }

    @Test
    void retainedCommentsPreserveExpressionContextAndTrailingCommentText() {
        final Dsl my = dialect("MySQL");

        // CAST, ::, COLLATE, and format.type preserve type names across retained hash and block comments.
        for (final String expr : List.of("CAST # note\n(x AS myCustomType)", "-- Keep comments\nCAST /* c */ (x AS myCustomType)",
                "x :: mySchema # note\n. myType", "-- Keep comments\nx :: mySchema /* c */ . myType", "CAST(x AS format # note\n. myType)",
                "-- Keep comments\nCAST(x AS format /* c */ . myType)")) {
            final String sql = my.select("*").from("t").where(expr + " = otherName").build().query();
            assertTrue(sql.contains(expr.contains("myCustomType") ? "myCustomType" : "myType"), sql);
            assertTrue(sql.endsWith(" = other_name"), sql);
        }

        // Qualified columns after retained comments must not be double-qualified with the entity alias.
        final String hashQualified = my.select("*").from(Account.class, "a").where("t. # note\nfirstName = 1").build().query();
        assertTrue(hashQualified.endsWith("WHERE t. # note\nfirst_name = 1"), hashQualified);
        final String blockQualified = my.select("*").from(Account.class, "a").where("-- Keep comments\nt. /* c */ firstName = 1").build().query();
        assertTrue(blockQualified.endsWith("WHERE t. /* c */ first_name = 1"), blockQualified);

        QueryTestSupport.assertSql("SELECT a.id AS \"id\" FROM account a WHERE a /* note */ .first_name = 1", List.of(),
                PSC.select("id").from(Account.class, "a").where("-- Keep comments\na /* note */ .firstName = 1").build());

        // Delimited qualifiers followed by a retained comment still convert the unquoted column part.
        final String hashDelim = my.select("*").from("t").where("\"T\" # note\n.firstName = 1").build().query();
        assertTrue(hashDelim.endsWith("WHERE \"T\" # note\n.first_name = 1"), hashDelim);
        final String blockDelim = my.select("*").from("t").where("-- Keep comments\n\"T\"/* c */.firstName = 1").build().query();
        assertTrue(blockDelim.endsWith("WHERE \"T\"/* c */.first_name = 1"), blockDelim);

        // A function name separated from '(' by a retained MySQL hash comment stays a function name.
        final String hashFn = my.select("*").from("t").where("myFunc # note\n(firstName) = 1").build().query();
        assertTrue(hashFn.endsWith("WHERE myFunc # note\n(first_name) = 1"), hashFn);

        // Explicit @Column mappings still resolve across retained hash and block comments while preserving the comments.
        final String hashMapped = my.select("*")
                .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                .where("a. # note\nfullName = 'Ann'")
                .build()
                .query();
        assertTrue(hashMapped.endsWith("WHERE a. # note\nf_name = 'Ann'"), hashMapped);
        final String spacedHashMapped = my.select("*")
                .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                .where("a # note\n. # note2\nfullName = 'Ann'")
                .build()
                .query();
        assertTrue(spacedHashMapped.endsWith("WHERE a # note\n. # note2\nf_name = 'Ann'"), spacedHashMapped);
        final String blockMapped = my.select("*")
                .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                .where("-- Keep comments\na. /* c */ fullName = 'Ann'")
                .build()
                .query();
        assertTrue(blockMapped.endsWith("WHERE a. /* c */ f_name = 'Ann'"), blockMapped);
        final String castMapped = my.select("*")
                .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                .where("a. # note\nfullName::varchar(32) = 'Ann'")
                .build()
                .query();
        assertTrue(castMapped.endsWith("WHERE a. # note\nf_name::varchar(32) = 'Ann'"), castMapped);

        // Trailing MySQL hash comments with no line break (both after an earlier comment and standalone retained tokens
        // such as ##, #tmp, #{}, ?#) stay verbatim without converting identifiers inside them and get a trailing newline.
        final String trailing = my.select("*").from("t").where("a = 1 # first\nAND firstName = 2 # trailing\u00A0fooBar").orderBy("id").build().query();
        assertTrue(trailing.endsWith("WHERE a = 1 # first\nAND first_name = 2 # trailing\u00A0fooBar\n ORDER BY id"), trailing);
        for (final String comment : List.of("## trailing\u00A0fooBar", "## fooBar", "#tmp fooBar", "#{} fooBar", "?# fooBar")) {
            final String standalone = my.select("*").from("t").where("firstName = 1 " + comment).orderBy("id").build().query();
            assertTrue(standalone.endsWith("WHERE first_name = 1 " + comment + "\n ORDER BY id"), standalone);
        }
    }

    @Test
    void manyRetainedCommentsInQualifiedCastTypeRenderLinearly() {
        final String expr = "-- Keep comments\nx :: mySchema " + "/* c */ ".repeat(16000) + ". myType = firstName";
        final String sql = assertTimeout(Duration.ofSeconds(2), () -> PSC.select("*").from("t").where(expr).build().query());
        assertTrue(sql.endsWith(". myType = first_name"), sql);
    }

    @Test
    void mysqlSortValidationAlignsItemsAcrossHashCommentCommas() {
        final Dsl my = dialect("MySQL");
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("a ## c1, b\n, ## c2\n DESC"))));
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("a # c1, b\n, # c2\n NULLS LAST"))));
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new GroupBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
        assertThrows(IllegalArgumentException.class,
                () -> my.select("*").from("t").append(new OrderBy(Filters.expr("#{a, jdbcType=VARCHAR}#{b, jdbcType=INTEGER}, ## gone\n NULLS LAST"))));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
        assertTrue(my.select("*").from("t").append(new OrderBy(Filters.expr("a ## c1, b\n, desc"))).build().query().endsWith(", desc"));
        assertTrue(my.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, desc"))).build().query().endsWith(", desc"));
        assertTrue(
                my.select("*").from("t").append(new OrderBy(Filters.expr("a = #{x, jdbcType=VARCHAR} ## c1, b\n, desc"))).build().query().endsWith(", desc"));

        // MySQL and MariaDB treat '$' as an identifier character (not dollar-quoting), and brackets/q'...' are not quotes.
        for (final String product : List.of("MySQL", "MariaDB")) {
            final Dsl dsl = dialect(product);
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("$$first, $$second, #gone\n DESC"))),
                    product);
            assertThrows(IllegalArgumentException.class,
                    () -> dsl.select("*").from("t").append(new GroupBy(Filters.expr("$tag$first, $tag$second, #gone\n ASC"))), product);
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("[a, b], #gone\n DESC"))), product);
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("q'[a, b]', #gone\n DESC"))), product);
            assertTrue(dsl.select("*").from("t").append(new OrderBy(Filters.expr("$$first, $$second, desc, b #note"))).build().query().contains(", desc,"));
        }

        // Mixed ${...}#{...} markers stay aligned across both MySQL/MariaDB and generic dialects.
        for (final Dsl dsl : List.of(my, dialect("MariaDB"), PSC)) {
            assertThrows(IllegalArgumentException.class,
                    () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("${prefix}#{x, jdbcType=INTEGER}, #gone\n DESC"))));
            assertThrows(IllegalArgumentException.class,
                    () -> dsl.select("*").from("t").append(new GroupBy(Filters.expr("${prefix}#{x, jdbcType=INTEGER}, #gone\n DESC"))));
            assertTrue(dsl.select("*")
                    .from("t")
                    .append(new OrderBy(Filters.expr("${prefix}#{x, jdbcType=INTEGER}, desc, b #note")))
                    .build()
                    .query()
                    .contains(", desc,"));
        }
    }

    @Table(name = "address", alias = "address")
    public static class Home {
        public int id;
    }

    @Table(name = "address")
    public static class Work {
        public int id;
    }

    @Table(name = "people")
    public static class Person {
        public int id;
        public Home homeAddress;
        public Work workAddress;
    }
}
