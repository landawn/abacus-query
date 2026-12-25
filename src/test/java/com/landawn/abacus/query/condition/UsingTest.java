package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class UsingTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testConstructor_SingleColumn() {
            Using using = new Using("department_id");
            assertNotNull(using);
            assertEquals(Operator.USING, using.operator());
        }

        @Test
        void testConstructor_ThrowsOnEmptyArray() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Using(new String[0]);
            });
        }

        @Test
        void testConstructor_ThrowsOnNullArray() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Using((String[]) null);
            });
        }

        @Test
        void testConstructorWithEmptyVarArgs() {
            assertThrows(IllegalArgumentException.class, () -> {
                Filters.using();
            });
        }

        @Test
        void testConstructorWithNullVarArgs() {
            assertThrows(IllegalArgumentException.class, () -> {
                Filters.using((String[]) null);
            });
        }

        @Test
        void testConstructorWithVarArgs() {
            Using using = Filters.using("department_id");

            assertNotNull(using);
            assertEquals(Operator.USING, using.operator());
            assertNotNull(using.condition());
        }

        @Test
        void testConstructor_Collection() {
            Set<String> columns = new HashSet<>(Arrays.asList("tenant_id", "workspace_id"));
            Using using = new Using(columns);
            assertNotNull(using);
            assertEquals(Operator.USING, using.operator());
        }

        @Test
        void testConstructor_MultipleColumns() {
            Using using = new Using("company_id", "branch_id");
            assertNotNull(using);
            assertEquals(Operator.USING, using.operator());
        }

        @Test
        void testConstructor_ThrowsOnEmptyCollection() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Using(Arrays.asList());
            });
        }

        @Test
        void testConstructor_ThrowsOnNullCollection() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Using((List<String>) null);
            });
        }

        @Test
        void testConstructorWithCollection() {
            List<String> columns = Arrays.asList("customer_id", "order_date");
            Using using = Filters.using(columns);

            assertEquals(Operator.USING, using.operator());
            String result = using.toString();
            assertTrue(result.contains("customer_id"));
            assertTrue(result.contains("order_date"));
        }

        @Test
        void testConstructorWithEmptyCollection() {
            List<String> emptyList = new ArrayList<>();

            assertThrows(IllegalArgumentException.class, () -> {
                Filters.using(emptyList);
            });
        }

        @Test
        void testConstructorWithMultipleColumns() {
            Using using = Filters.using("company_id", "department_id");

            assertEquals(Operator.USING, using.operator());
            String result = using.toString();
            assertTrue(result.contains("company_id"));
            assertTrue(result.contains("department_id"));
        }

        @Test
        void testConstructorWithNullCollection() {
            assertThrows(IllegalArgumentException.class, () -> {
                Filters.using((List<String>) null);
            });
        }

        @Test
        void testConstructorWithSet() {
            Set<String> columns = new HashSet<>();
            columns.add("tenant_id");
            columns.add("workspace_id");
            Using using = Filters.using(columns);

            assertEquals(Operator.USING, using.operator());
            assertNotNull(using.condition());
        }
    }

    @Nested
    class ColumnNames {
        @ParameterizedTest(name = "[{index}] SQL {0}")
        @ValueSource(strings = { "#c", "a /* c */", "a -- c" })
        void testUsingSnapshotPathRejectsCommentTokensInLiveCollection(final String bad) {
            assertThrows(IllegalArgumentException.class, () -> new Using(List.of("id", bad)), bad);
            assertThrows(IllegalArgumentException.class, () -> new Using("id", bad), bad);
        }

        @Test
        void testConstructorSnapshotsCollectionBeforeRendering() {
            final AtomicInteger iteratorCount = new AtomicInteger();
            final AbstractCollection<String> liveColumns = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    final String value = iteratorCount.getAndIncrement() == 0 ? "employee_id" : "orders.employee_id";
                    return Collections.singleton(value).iterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            final Using using = new Using(liveColumns);

            assertEquals(Collections.singletonList("employee_id"), using.columnNames());
            assertEquals("USING (employee_id)", using.toString());
            assertEquals(1, iteratorCount.get(), "The input must be snapshotted in one validated pass");

            final AbstractCollection<String> disappearsDuringSnapshot = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> new Using(disappearsDuringSnapshot));
        }

        @Test
        void testGetOperator() {
            Using using = Filters.using("department_id");

            assertEquals(Operator.USING, using.operator());
        }

        @Test
        void testGetCondition() {
            Using using = new Using("employee_id");
            Condition condition = using.condition();
            assertNotNull(condition);
        }

        @Test
        void testParameters() {
            Using using = new Using("customer_id");
            List<Object> params = using.parameters();
            assertNotNull(params);
        }

        @Test
        void testOrderPreservation() {
            // Test that order is preserved with List
            List<String> orderedColumns = Arrays.asList("first", "second", "third");
            Using using = Filters.using(orderedColumns);

            String result = using.toString();
            int firstIndex = result.indexOf("first");
            int secondIndex = result.indexOf("second");
            int thirdIndex = result.indexOf("third");

            // Verify order is maintained
            assertTrue(firstIndex < secondIndex);
            assertTrue(secondIndex < thirdIndex);
        }

        @Test
        void testMultiColumnMarkerBracketAndWhitespacePaddingRendering() {
            final Using markerBracket = new Using("[:a--b]", "tenantId");
            assertEquals("USING ([:a--b], tenant_id)", markerBracket.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING ([:a--b], tenantId)", markerBracket.toSql(NamingPolicy.NO_CHANGE));

            // Leading whitespace on a subsequent column must not produce a double space after the comma.
            final Using leadingSpace = new Using("userId", " tenantId");
            assertEquals("USING (user_id, tenant_id)", leadingSpace.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (userId, tenantId)", leadingSpace.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("USING (userId, tenantId)", leadingSpace.toSql(null));
        }
    }

    @Nested
    class Rendering {
        @Test
        void testCompositeKeyJoin() {
            Using using = new Using("company_id", "department_id", "team_id");
            assertNotNull(using);
            assertEquals(Operator.USING, using.operator());
        }

        @Test
        void testSingleEmployeeKey() {
            // Simple single column join
            Using using = Filters.using("employee_id");

            // Would be used like: JOIN departments USING (employee_id)
            assertEquals(Operator.USING, using.operator());
        }

        @Test
        void testBranchAndDepartmentKeys() {
            // Multiple column join
            Using using = Filters.using("branch_id", "department_id");

            // Would be used like: JOIN other_table USING (branch_id, department_id)
            String result = using.toString();
            assertTrue(result.contains("branch_id"));
            assertTrue(result.contains("department_id"));
        }

        @Test
        void testDynamicallyCollectedColumnNames() {
            // Using with collection for dynamic column lists
            Set<String> commonColumns = new HashSet<>();
            commonColumns.add("tenant_id");
            commonColumns.add("workspace_id");
            commonColumns.add("project_id");

            Using using = Filters.using(commonColumns);

            // All columns should be present in the condition
            String result = using.toString();
            assertTrue(result.contains("tenant_id"));
            assertTrue(result.contains("workspace_id"));
            assertTrue(result.contains("project_id"));
        }

        @Test
        void testSqlKeywordsUninitializedInstanceAndCustomSubclassRendering() {
            // SQL keywords and truth literals keep their spelling under SNAKE_CASE while ordinary columns still convert.
            assertEquals("USING (CURRENT_DATE)", new Using("CURRENT_DATE").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (ORDER, SELECT)", new Using("ORDER", "SELECT").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (SELECT)", new Using(" SELECT ").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (TrUe, user_id)", new Using("TrUe", "userId").toSql(NamingPolicy.SNAKE_CASE));

            // Uninitialized default-constructed Using (Kryo/serialization path).
            final Using uninitialized = new Using();
            assertNull(uninitialized.operator());
            assertNull(uninitialized.condition());
            assertTrue(uninitialized.columnNames().isEmpty());
            assertTrue(uninitialized.parameters().isEmpty());
            assertEquals("null", uninitialized.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("null", uninitialized.toSql(NamingPolicy.SNAKE_CASE));

            // Custom subclass bypasses Using's exact-class fast path and delegates to Cell.toSql(namingPolicy).
            final Using plainSubclass = new Using("userId", "tenantId") {
            };
            assertEquals("USING (user_id, tenant_id)", plainSubclass.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (userId, tenantId)", plainSubclass.toSql(NamingPolicy.NO_CHANGE));

            final Using overridingSubclass = new Using("userId") {
                @Override
                public Condition condition() {
                    return Filters.expr("(customCol)");
                }
            };
            assertEquals("USING (custom_col)", overridingSubclass.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testDelimitedNameIsNotConverted() {
            assertEquals("USING ([?]]xY], x_y)", new Using("[?]]xY]", "xY").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToString_SingleColumnUsesParentheses() {
            Using using = new Using("employee_id");
            String result = using.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(result.contains("USING (employee_id)"));
        }

        // Using drops surrounding whitespace, so columnNames(), toString(), equals and the query builders agree.
        @Test
        void testBuilderRendersUsingColumnsWithoutPadding() {
            final com.landawn.abacus.query.Dsl psc = com.landawn.abacus.query.Dsl.PSC;
            for (final List<String> columns : List.of(List.of("  a  ", "b"), List.of("a\t", "b"), List.of("\"x\" ", " [y]"), List.of("a", " b "),
                    List.of("  a  "))) {
                final String expected = psc.select("*").from("x").join("y").using(columns).build().query();
                assertEquals(expected, psc.select("*").from("x").join("y").on(new Using(columns)).build().query(), columns.toString());
                assertEquals(expected, com.landawn.abacus.query.Dsl.NSC.select("*").from("x").join("y").on(new Using(columns)).build().query(),
                        columns.toString());
                assertEquals(expected, psc.select("*").from("x").append(Criteria.builder().join("y", new Using(columns)).build()).build().query(),
                        columns.toString());
            }

            assertEquals("SELECT * FROM x JOIN y USING (a, b)",
                    com.landawn.abacus.query.Dsl.PSC.select("*").from("x").join("y").on(new Using("  a  ", "b")).build().query());
            assertEquals(List.of("a", "b"), new Using("  a  ", "b").columnNames());
            assertEquals("USING (a, b)", new Using("  a  ", "b").toString());
            assertEquals(new Using("a", "b"), new Using(List.of("\ta", "b ")));
            assertEquals(new Using("a", "b").hashCode(), new Using(List.of("\ta", "b ")).hashCode());
        }

        @Test
        void testToSqlHandlesDeserializedEmptyColumnList() throws ReflectiveOperationException {
            final Using emptyUsing = new Using();
            final java.lang.reflect.Field colsField = Using.class.getDeclaredField("columnNames");
            colsField.setAccessible(true);
            colsField.set(emptyUsing, List.of());
            assertEquals("null", emptyUsing.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToSqlHandlesDeserializedNonEmptyColumnListSafely() throws ReflectiveOperationException {
            // A deserialized Using (validatedColumns == false) must not cast a null/non-SqlExpression condition
            // or dereference unchecked columnNames entries; it delegates safely to Cell.toSql.
            final Using deserialized = new Using();
            final java.lang.reflect.Field colsField = Using.class.getDeclaredField("columnNames");
            colsField.setAccessible(true);
            colsField.set(deserialized, Arrays.asList((String) null));
            assertFalse(deserialized.hasValidatedColumns());
            assertEquals("null", deserialized.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("null", deserialized.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToSqlPreservesDelimitedNamesAndSupplementaryTempNames() {
            assertEquals("USING (`orderId`, [userId])", new Using("`orderId`", "[userId]").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("USING (##tmp\uD835\uDC00)", new Using("##tmp\uD835\uDC00").toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testValidatedSnapshotHandlesDeserializedInvalidMismatchedAndCustomForms() throws ReflectiveOperationException {
            final java.lang.reflect.Field opField = AbstractCondition.class.getDeclaredField("operator");
            opField.setAccessible(true);
            final java.lang.reflect.Field condField = Cell.class.getDeclaredField("condition");
            condField.setAccessible(true);
            final java.lang.reflect.Field colsField = Using.class.getDeclaredField("columnNames");
            colsField.setAccessible(true);

            // Subclass is never treated as a validated exact Using snapshot.
            final Using subclass = new Using("id") {
            };
            assertNull(subclass.validatedSnapshot());

            // Validated exact Using returns itself immediately.
            final Using exact = new Using("id");
            assertSame(exact, exact.validatedSnapshot());

            // Empty columnNames -> null.
            final Using emptyCols = new Using();
            opField.set(emptyCols, Operator.USING);
            colsField.set(emptyCols, List.of());
            condField.set(emptyCols, SqlExpression.of("(id)"));
            assertNull(emptyCols.validatedSnapshot());

            // Non-SqlExpression condition -> null.
            final Using nonExpr = new Using();
            opField.set(nonExpr, Operator.USING);
            colsField.set(nonExpr, List.of("id"));
            condField.set(nonExpr, Filters.eq("id", 1));
            assertNull(nonExpr.validatedSnapshot());

            // SqlExpression subclass condition -> null.
            final Using subExpr = new Using();
            opField.set(subExpr, Operator.USING);
            colsField.set(subExpr, List.of("id"));
            condField.set(subExpr, new SqlExpression("(id)") {
            });
            assertNull(subExpr.validatedSnapshot());

            // SqlExpression with non-EMPTY operator -> null.
            final Using wrongOpExpr = new Using();
            opField.set(wrongOpExpr, Operator.USING);
            colsField.set(wrongOpExpr, List.of("id"));
            final SqlExpression badOpExpr = new SqlExpression("(id)");
            opField.set(badOpExpr, Operator.EQUAL);
            condField.set(wrongOpExpr, badOpExpr);
            assertNull(wrongOpExpr.validatedSnapshot());

            // Expression mismatch against prepared columns -> null.
            final Using mismatched = new Using();
            opField.set(mismatched, Operator.USING);
            colsField.set(mismatched, List.of("id"));
            condField.set(mismatched, SqlExpression.of("(other_id)"));
            assertNull(mismatched.validatedSnapshot());

            // Invalid column name inside deserialized columnNames triggers IllegalArgumentException -> null.
            final Using invalidCol = new Using();
            opField.set(invalidCol, Operator.USING);
            colsField.set(invalidCol, List.of("a.b"));
            condField.set(invalidCol, SqlExpression.of("(a.b)"));
            assertNull(invalidCol.validatedSnapshot());

            // Non-String element inside deserialized raw columnNames triggers ClassCastException -> null.
            final Using wrongElemType = new Using();
            opField.set(wrongElemType, Operator.USING);
            colsField.set(wrongElemType, List.of(123));
            condField.set(wrongElemType, SqlExpression.of("(123)"));
            assertNull(wrongElemType.validatedSnapshot());

            // Consistent deserialized Using produces a new validated snapshot.
            final Using validDeserialized = new Using();
            opField.set(validDeserialized, Operator.USING);
            colsField.set(validDeserialized, List.of("id"));
            condField.set(validDeserialized, SqlExpression.of("(id)"));
            final Using snapshot = validDeserialized.validatedSnapshot();
            assertNotNull(snapshot);
            assertTrue(snapshot.hasValidatedColumns());
            assertEquals(List.of("id"), snapshot.columnNames());
        }
    }

    @Nested
    class ColumnValidation {
        @Test
        void testConstructorRejectsBlankColumnNames() {
            assertThrows(IllegalArgumentException.class, () -> Filters.using("   "));
            assertThrows(IllegalArgumentException.class, () -> Filters.using(Arrays.asList("id", "   ")));
        }

        // An NBSP- or control-only column name was accepted and rendered "USING ( )".
        @Test
        void testConstructorRejectsNonAsciiBlankColumnNames() {
            final String nbsp = String.valueOf((char) 0xA0);
            final String control = String.valueOf((char) 0x01);

            assertEquals("columnName in columnNames must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> new Using(nbsp)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> new Using("id", control));
            assertThrows(IllegalArgumentException.class, () -> new Using(Arrays.asList("id", nbsp + " ")));

            // One column and several columns are both parenthesized.
            assertEquals("USING (id)", new Using("id").toString());
            assertEquals("USING (a, b, c, d)", new Using("a", "b", "c", "d").toString());
        }

        @Test
        void testConstructorRejectsMultiColumnOrParenthesizedNames() {
            // A name like "a, b" would render as USING (a, b) while columnNames() reported the
            // single element ["a, b"], desyncing the structured accessor from the generated SQL.
            assertThrows(IllegalArgumentException.class, () -> new Using("a, b"));
            assertThrows(IllegalArgumentException.class, () -> new Using("a,b"));
            assertThrows(IllegalArgumentException.class, () -> new Using("(id)"));
            assertThrows(IllegalArgumentException.class, () -> new Using("id)"));
            assertThrows(IllegalArgumentException.class, () -> new Using(Arrays.asList("id", "a, b")));
            assertThrows(IllegalArgumentException.class, () -> Filters.using("a, b"));

            // Plain unqualified names are still accepted, and the structured accessor matches the SQL.
            Using using = new Using("company_id", "branch_id");
            assertEquals(Arrays.asList("company_id", "branch_id"), using.columnNames());
            assertEquals("USING (company_id, branch_id)", using.toString());
        }

        @Test
        void testConstructorRejectsQualifiedColumnName() {
            // The condition's strict dot check also rejects quoted dots; callers need the offending name
            // and the builder guidance to distinguish that case from an actually qualified column.
            for (final String columnName : List.of("orders.customer_id", "\"quoted.dot\"", "`quoted.dot`", "[quoted.dot]")) {
                final IllegalArgumentException varargsFailure = assertThrows(IllegalArgumentException.class, () -> Filters.using(columnName));
                final IllegalArgumentException collectionFailure = assertThrows(IllegalArgumentException.class,
                        () -> Filters.using(Arrays.asList("id", columnName)));

                for (final IllegalArgumentException failure : List.of(varargsFailure, collectionFailure)) {
                    final String message = failure.getMessage();
                    assertTrue(message.contains(columnName), message);
                    assertTrue(message.contains("quoted identifier that contains a dot"), message);
                    assertTrue(message.contains("query builder's using(...)"), message);
                    assertTrue(message.contains("rendered column name"), message);
                }
            }
        }

        @Test
        void testUsingRejectsCommentTokenThatSwallowsClosingParen() {
            // SqlExpression rendering strips comments; before the fix these rendered "USING (emp" / "USING (a " / "USING (id, a"
            assertThrows(IllegalArgumentException.class, () -> new Using("emp#no"));
            assertThrows(IllegalArgumentException.class, () -> new Using("a -- b"));
            assertThrows(IllegalArgumentException.class, () -> new Using(Arrays.asList("id", "a/*b")));

            // quoted identifiers keep their characters and still render a closed column list
            assertEquals("USING (\"a--b\")", new Using("\"a--b\"").toString());
            assertEquals("USING (`x#y`)", new Using("`x#y`").toString());
        }

        // Regression: a closed block comment did not swallow the closing parenthesis, so it was accepted and then silently stripped
        // at render time: "/* x */" rendered USING (), "id", "/* x */" rendered USING (id, ) and "a/* x */" rendered USING (a).
        @Test
        void testUsingRejectsCompleteBlockCommentInColumnName() {
            for (final String[] columnNames : new String[][] { { "/* x */" }, { "id", "/* x */" }, { "a/* x */" }, { "a/**/b" } }) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Using(columnNames));
                assertTrue(e.getMessage().startsWith("SQL comment token is not allowed in USING column names"), e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> new Using(Arrays.asList(columnNames)));
                assertThrows(IllegalArgumentException.class, () -> Filters.using(columnNames));
            }

            // Still accepted: comment openers inside quoted identifiers, and names padded with whitespace.
            assertEquals("USING (\"a/* x */\")", new Using("\"a/* x */\"").toString());
            assertEquals("USING ([a--b], id)", new Using("[a--b]", "id").toString());
            assertEquals("USING (##tmp)", new Using("##tmp").toString());
            // Inner whitespace makes two tokens, not one column name.
            assertThrows(IllegalArgumentException.class, () -> new Using("a\tb"));
        }

        // An unquoted entry that is several tokens or holds a non-identifier character rendered verbatim inside USING (...)
        // while columnNames() reported a single name.
        @Test
        void testUsingRejectsMultiTokenAndNonIdentifierColumnNames() {
            for (final String bad : List.of("a b", "a OR 1", "a;b", "a AS b", "*", "?", ":id", "x UNION SELECT 1", "a b", "a=b")) {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Using(bad), bad);
                assertEquals("USING column names must each be a single column name: " + bad, e.getMessage());
                e = assertThrows(IllegalArgumentException.class, () -> new Using(List.of("id", bad)), bad);
                assertEquals("USING column names must each be a single column name: " + bad, e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> Filters.using("id", bad), bad);
            }

            // Single identifiers and quoted names stay valid.
            assertEquals("USING (v$session, ##tmp, \"a b\", [x y], café, @p)", new Using("v$session", "##tmp", "\"a b\"", "[x y]", "café", "@p").toString());
            // An escaped "]]" followed by a quote delimiter is still the more specific ambiguity error.
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new Using("[a]]'b]")).getMessage().startsWith("Ambiguous quoted USING column name"));
        }

        @Test
        void testMultiColumnUsingRejectsDelimiterSwallowingItemsAndPreservesSingleColumnFastPath() {
            for (final String hazardous : java.util.List.of("[a]] -- b]", "a[b']", "q'[a's", "$$a", "##$$a")) {
                assertThrows(IllegalArgumentException.class, () -> new Using(hazardous, "tenantId"), hazardous);
            }

            final Using single = new Using("userId");
            assertEquals("USING (user_id)", single.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (userId)", single.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testSingleNameRuleKeepsIdentifierCharactersAndRejectsLiteralsAndOperators() {
            // Identifier characters stay legal inside one column name, including a '$' or digit after the first character.
            assertEquals("USING ($, $tag_name, col$1, a1)", new Using("$", "$tag_name", "col$1", "a1").toString());
            assertEquals("USING (v$session, ##tmp, @id, 名前, _1)", new Using("v$session", "##tmp", "@id", "名前", "_1").toString());
            // Quoted identifiers may hold any of the rejected characters.
            assertEquals("USING (\"a-b\", `1`, [$1])", new Using("\"a-b\"", "`1`", "[$1]").toString());

            // Multi-token items, stray operators (any hyphen included), numbers, positional markers and string literals are rejected.
            for (final String name : List.of("a b", "a AS b", "a;b", "*", "?", "x UNION SELECT 1", "-a", "a-", "a -b", "a- b", "a--b", "a+b", "a-b",
                    "$tag-name", "1", "1e5", "$1", "##$1", "@$2", "'foo'", "'a''b'")) {
                assertThrows(IllegalArgumentException.class, () -> new Using(name), name);
                assertThrows(IllegalArgumentException.class, () -> new Using(List.of("id", name)), name);
            }
        }

        @Test
        void testCreateUsingCondition_Array() {
            assertEquals("(customer_id, order_date)", new Using("customer_id", "order_date").condition().toString());
        }

        @Test
        void testCreateUsingCondition_Collection() {
            assertEquals("(company_id, branch_id)", new Using(Arrays.asList("company_id", "branch_id")).condition().toString());
        }

        @Test
        void testCreateUsingCondition_ThrowsOnEmptyElementInArray() {
            assertThrows(IllegalArgumentException.class, () -> new Using("id", ""));
        }

        @Test
        void testCreateUsingCondition_ThrowsOnNullElementInCollection() {
            assertThrows(IllegalArgumentException.class, () -> new Using(Arrays.asList("id", null)));
        }

        @Test
        void testCreateUsingCondition_ThrowsOnQualifiedColumnName() {
            assertThrows(IllegalArgumentException.class, () -> new Using("orders.customer_id"));
        }

        @Test
        void testCreateUsingConditionWithCollection() {
            List<String> columns = Arrays.asList("id", "name");
            Using condition = Filters.using(columns);

            assertNotNull(condition);
        }

        @Test
        void testCreateUsingConditionWithVarArgs() {
            Using condition = Filters.using("col1", "col2", "col3");

            assertNotNull(condition);
        }

        @Test
        void testPostgresUsingColumnIdentifiers() {
            final var pg = dsl("PostgreSQL");
            for (final String bad : List.of("@id", "a@b", "$col", "$1", "\"\"", "U&\"\"", "[id]", "`id`", "1st_col")) {
                assertThrows(IllegalArgumentException.class, () -> pg.select("*").from("a").join("b").using(bad), bad);
                assertThrows(IllegalArgumentException.class, () -> pg.select("*").from("a").join("b").using("(id," + bad + ")"), bad);
            }
            for (final String name : List.of("\uD801\uDC00$1", "a\uD801\uDC00$1", "col$1", "_id", "\"@id\"", "\"$col\"", "\"a@b\"")) {
                final String expected = "SELECT * FROM a JOIN b USING (" + name + ")";
                assertEquals(expected, pg.select("*").from("a").join("b").using(name).build().query());
                assertEquals(expected, pg.select("*").from("a").join("b").on(new Using(name)).build().query());
            }
            assertThrows(IllegalArgumentException.class, () -> pg.select("*").from("a").join("b").on(new Using("@id")));
        }

        @ParameterizedTest(name = "[{index}] product {0}")
        @ValueSource(strings = { "MySQL", "MariaDB" })
        void testMySqlUsingDigitLedColumnNames(final String product) {
            final var mysql = dsl(product);
            for (final String name : List.of("1a", "1st_col", "2024_total")) {
                final String expected = "SELECT * FROM a JOIN b USING (" + name + ")";
                assertEquals(expected, mysql.select("*").from("a").join("b").using(name).build().query());
                assertEquals(expected, mysql.select("*").from("a").join("b").on(new Using(name)).build().query());
            }
            assertEquals("SELECT * FROM a JOIN b USING (1st_col, 2024_total)",
                    mysql.select("*").from("a").join("b").using("1st_col", "2024_total").build().query());
            for (final String bad : List.of("1", "1e5", "42", "0xFF", "0b101")) {
                assertThrows(IllegalArgumentException.class, () -> mysql.select("*").from("a").join("b").using(bad), bad);
                assertThrows(IllegalArgumentException.class, () -> new Using(bad), bad);
            }
        }

        // MySQL's 0x prefix is case-sensitive, so 0X1F (like 0B101) is a digit-led column name there, not a hex literal.
        @Test
        void testMySqlUsingUpperCaseHexPrefixIsAColumnName() {
            final var mysql = dsl("MySQL");
            assertEquals("SELECT * FROM a JOIN b USING (0X1F)", mysql.select("*").from("a").join("b").using("0X1F").build().query());
            assertEquals("SELECT * FROM a JOIN b USING (0X1F)", mysql.select("*").from("a").join("b").on(new Using("0X1F")).build().query());
            assertThrows(IllegalArgumentException.class, () -> mysql.select("*").from("a").join("b").using("0x1F"));
        }

        @Test
        void testUsingChecksEachColumnBeforeRendering() {
            final String nested = "/* outer /* inner */ */";
            assertThrows(IllegalArgumentException.class, () -> Filters.using(nested));
            assertThrows(IllegalArgumentException.class, () -> new Using("id", nested));
            assertThrows(IllegalArgumentException.class, () -> new Using(List.of("id " + nested)));
            assertThrows(IllegalArgumentException.class, () -> new Using("## note"));
            assertEquals("USING (##stage)", new Using("##stage").toString());
            assertThrows(IllegalArgumentException.class, () -> new Using("\"a\\\"", "id -- comment"));
        }

        @Test
        void testUsingRejectsColumnsWithAmbiguousCommentBoundaries() {
            for (final String name : List.of("E'a\\'' -- x '", "q'!a'b!' -- x '", "arr[']'] -- x '", "\"a\\\"\" -- x \"", "'a\\'' -- x '", "$$a'$$ -- x '",
                    "id ##note", "##\0", "##\u200bnote")) {
                assertThrows(IllegalArgumentException.class, () -> new Using(name, "id"), name);
            }
        }
    }

    @Nested
    class DelimitedNames {
        @Test
        void testDelimitedColumnValidationRejectsExposedQuoteAndTrailingTokensWithExactMessages() {
            // SQLite closes [...] at the first ']' without escaping ']]', exposing a quote/bracket delimiter after ']]'.
            for (final String ambiguous : List.of("[a]] 'b]", "[a]] \"b]", "[a]] `b]", "[a]] [b]")) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Using(ambiguous), ambiguous);
                assertEquals("Ambiguous quoted USING column name: " + ambiguous, ex.getMessage());
            }

            // Trailing non-comment tokens after a delimited identifier containing '--' must report delimiter scope, not comment token.
            final IllegalArgumentException trailingEx = assertThrows(IllegalArgumentException.class, () -> new Using("\"a--b\" x"));
            assertEquals("Quotes or brackets must delimit the entire USING column name: \"a--b\" x", trailingEx.getMessage());

            // Contrast: a comment token outside the closing quote still reports the SQL comment token error.
            final IllegalArgumentException commentEx = assertThrows(IllegalArgumentException.class, () -> new Using("\"a\" -- b"));
            assertEquals("SQL comment token is not allowed in USING column names: \"a\" -- b", commentEx.getMessage());
        }

        @Test
        void testColumnValidationRejectsDollarDelimitersAfterEscapedBrackets() {
            assertThrows(IllegalArgumentException.class, () -> new Using("[a]]$$b]"));
            assertThrows(IllegalArgumentException.class, () -> new Using("[a]] $tag$b]"));
            assertEquals("USING ([a]]$b])", new Using("[a]]$b]").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("USING ([a$$b])", new Using("[a$$b]").toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testBuilderUsingQualifierCheckFollowsTheDialectBracketConvention() {
            // PostgreSQL reads '[' as an array subscript, so the dot in "arr[t.id]" is a qualifier outside any quoted name.
            final com.landawn.abacus.query.Dsl pg = dsl("PostgreSQL");
            assertThrows(IllegalArgumentException.class, () -> pg.select("a").from("t1").join("t2").using("(arr[t.id])").build());
            assertEquals("SELECT a FROM t1 JOIN t2 USING (id)", pg.select("a").from("t1").join("t2").using("(id)").build().query());

            // SQL Server and SQLite read [...] as a quoted identifier, whose dot is part of the name.
            for (final String product : List.of("Microsoft SQL Server", "SQLite")) {
                assertEquals("SELECT a FROM t1 JOIN t2 USING ([a.b])", dsl(product).select("a").from("t1").join("t2").using("([a.b])").build().query(),
                        product);
            }
        }

        @Test
        void testDollarTagValidationAcrossDollarQuotedAndPlainDollarNames() {
            for (final String dollarQuoted : List.of("$tag$a", "$tag_1$a", "$$a", "##$$a", "$1$tag$a", "1$tag$a", "1$$a", "a $$b", "a\u00A0$$b", "a\u3000$$b",
                    "\u0301$us$id", "a\u200B$$b")) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Using(dollarQuoted), dollarQuoted);
                assertEquals("Dollar-quote delimiter is not allowed in USING column names: " + dollarQuoted, ex.getMessage());
            }

            // Valid dollar-containing identifiers include a single '$', an embedded '$tag$' or Unicode combining marks.
            for (final String validDollarName : List.of("v$session", "customer$us$id", "col1$us$id", "a$b$c", "caf\u00E9$us$id", "cafe\u0301$us$id",
                    "cafe\u0301$$id", "a\u0300b$tag$c")) {
                final Using col = new Using(validDollarName);
                assertEquals("USING (" + validDollarName + ")", col.toSql(NamingPolicy.NO_CHANGE), validDollarName);
                assertEquals("USING (" + validDollarName + ")", col.toSql(NamingPolicy.SNAKE_CASE), validDollarName);
            }

            // A leading "$<digit>" is a PostgreSQL positional parameter marker, not a column name.
            final IllegalArgumentException positional = assertThrows(IllegalArgumentException.class, () -> new Using("$1$a"));
            assertEquals("Positional parameter marker is not allowed in USING column names: $1$a", positional.getMessage());
            // '$' followed by non-digit ASCII below '0' ('+') or above '9' (':') is not a positional marker (rejected by single-name check instead).
            assertThrows(IllegalArgumentException.class, () -> new Using("$+"));
            assertThrows(IllegalArgumentException.class, () -> new Using("$:"));
            // Hash tokens that are not "##<id>" (single "#temp", embedded "abc#def", short "##").
            assertThrows(IllegalArgumentException.class, () -> new Using("#temp"));
            assertThrows(IllegalArgumentException.class, () -> new Using("abc#def"));
            // Trailing non-comment text vs trailing comment token after a quoted name.
            final IllegalArgumentException trailingAfterQuotedComment = assertThrows(IllegalArgumentException.class, () -> new Using("\"a--b\" extra"));
            assertTrue(trailingAfterQuotedComment.getMessage().startsWith("Quotes or brackets must delimit the entire USING column name:"));
            final IllegalArgumentException commentAfterQuoted = assertThrows(IllegalArgumentException.class, () -> new Using("\"a\" -- b"));
            assertEquals("SQL comment token is not allowed in USING column names: \"a\" -- b", commentAfterQuoted.getMessage());
        }

        // A standalone condition has no dialect. The builder validates SQLite-only names at render time.
        @Test
        void testUsingKeepsEmptyQuotedColumnNameForSqlite() {
            for (final String name : List.of("\"\"", "[]", "``", " \"\" ", "\t[]")) {
                assertEquals(List.of(name.strip()), new Using(name).columnNames());
                assertEquals(List.of("a", name.strip()), new Using(List.of("a", name)).columnNames());
            }

            // A delimited name holding only an escaped delimiter is not empty.
            assertEquals("USING (\"\"\"\", [x])", new Using("\"\"\"\"", "[x]").toString());
        }

        @Test
        void testCheckBalancedQuotesRecognizesEscapedClosingDelimiters() {
            assertDoesNotThrow(() -> Using.checkBalancedQuotes("[account]]id], tenant"));
            assertDoesNotThrow(() -> Using.checkBalancedQuotes("\"a\"\"b\", `c``d`, 'e''f'"));

            for (final String column : List.of("[account", "account]", "[account]]", "\"a\"\"", "`b", "'c")) {
                assertThrows(IllegalArgumentException.class, () -> Using.checkBalancedQuotes(column), column);
            }
            assertThrows(IllegalArgumentException.class, () -> Using.checkBalancedQuotes(null));
        }

        @Test
        void testQuotesCannotSpanUsingColumns() {
            for (final String opener : List.of("\"", "`", "'", "[")) {
                final String closer = "[".equals(opener) ? "]" : opener;
                final String left = opener + "left";
                final String right = "right" + closer;

                assertThrows(IllegalArgumentException.class, () -> new Using(left));
                assertThrows(IllegalArgumentException.class, () -> new Using(left, right));
                assertThrows(IllegalArgumentException.class, () -> new Using(List.of(left, right)));
                assertThrows(IllegalArgumentException.class, () -> new Using(left + closer + closer));

                final String escaped = left + closer + closer + right;
                if ("'".equals(opener)) {
                    // A single-quoted item is a string literal, never a column name.
                    assertThrows(IllegalArgumentException.class, () -> new Using(escaped, "id"));
                } else {
                    assertEquals("USING (" + escaped + ", id)", new Using(escaped, "id").toString());
                }
            }

            assertThrows(IllegalArgumentException.class, () -> new Using("id]"));
            assertEquals("USING ([it's], \"a[b\")", new Using("[it's]", "\"a[b\"").toString());
        }

        @Test
        void testUsingDistinguishesDollarTagsFromIdentifierCharacters() {
            for (final String name : List.of("$A$foo$A$", "$_x$foo$_x$", "$é$foo$é$", "$1", "##", "#")) {
                assertThrows(IllegalArgumentException.class, () -> new Using(name), name);
            }
            final Using using = new Using("col$1", "$", "$_name", "$name");
            assertEquals(List.of("col$1", "$", "$_name", "$name"), using.columnNames());
            assertEquals(using.columnNames(), new Using(using.columnNames()).columnNames());
            assertEquals("USING (col$1, $, $_name, $name)", using.toString());
        }

        @Test
        void testUsingDistinguishesDollarQuoteOpenersFromDollarNames() {
            assertEquals("USING ($, $tag_name, $tag@name)", new Using("$", "$tag_name", "$tag@name").toString());
            assertThrows(IllegalArgumentException.class, () -> new Using("$tag$name", "id"));
            // A hyphen is an operator, never part of an unquoted name.
            assertThrows(IllegalArgumentException.class, () -> new Using("$tag-name"));
        }

        @ParameterizedTest(name = "[{index}] name {0}")
        @ValueSource(strings = { "[cost/*]", "\"--\"", "`#`", "\"a\"\"/*\"" })
        void testUsingKeepsCommentOpenersInsideDelimitedNames(final String name) {
            assertEquals("USING (" + name + ")", new Using(name).toString());
        }

        @Test
        void testUsingPreservesDelimitedNamesAndTrimsOnlyOuterWhitespace() {
            final Using using = new Using("\t \r\n\f\u00a0accountId\u2002\t ", "\"path\\\\\"", "[item--code]");
            assertEquals(List.of("accountId", "\"path\\\\\"", "[item--code]"), using.columnNames());
            assertEquals("USING (account_id, \"path\\\\\", [item--code])", using.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("USING (accountId, \"path\\\\\", [item--code])", using.toSql(null));
            for (final String text : List.of("a\tb", "a\rb", "a\nb", "a\fb", "[a--b]c")) {
                assertThrows(IllegalArgumentException.class, () -> new Using(text), text);
            }
        }

        @Test
        void testUsingRejectsAmbiguousEscapesAndExposedComments() {
            for (final String ambiguous : List.of("\"a\\\"", "'a\\'", "`a\\`", "[a]]--b]", "[a]]/*b*/]", "[a]]#b]", "[a]]//b]", "\0\"a--b\"\0",
                    "\u0001\"a--b\"\u0001", "\u007F\"a--b\"\u007F", "\0##stage", "\u0001##stage\u007F", "\u000B\"a--b\"", "\u001C\"a--b\"", "\0id\0",
                    "\u0001\"id\"\u0001", "\u007F[id]\u007F", "id\u000B", "\u001Cid", "\u0085id")) {
                assertThrows(IllegalArgumentException.class, () -> new Using(ambiguous, "id"), ambiguous);
            }
        }

        @Test
        void testUsingPreservesEscapedBracketsAndRemovesOnlyOuterPadding() {
            assertEquals("USING (\"a\\\\\", id)", new Using("\"a\\\\\"", "id").toString());
            assertEquals("USING ([account]]id], id)", new Using("[account]]id]", "id").toString());
            assertEquals("USING (id)", new Using("\u00A0id\u00A0").toString());
            final Using paddedQuoted = new Using("\u00A0\"a--b\"\u00A0");
            assertEquals(List.of("\"a--b\""), paddedQuoted.columnNames());
            assertEquals("USING (\"a--b\")", paddedQuoted.toString());
            final Using paddedGlobal = new Using("\u00A0##stage\u00A0");
            assertEquals(List.of("##stage"), paddedGlobal.columnNames());
            assertEquals("USING (##stage)", paddedGlobal.toString());
        }

        @Test
        void testUsingValidatesLongRunsOfEscapedBracketsInLinearTime() {
            // Many escaped brackets after an earlier comment opener must validate in linear time.
            final String manyEscapedBrackets = "[--" + "]]".repeat(32000) + "]";
            assertTimeout(Duration.ofSeconds(1), () -> assertEquals(List.of(manyEscapedBrackets), new Using(manyEscapedBrackets).columnNames()));
        }
    }

    @Nested
    class Equality {
        @Test
        void testHashCode() {
            Using using1 = new Using("id");
            Using using2 = new Using("id");
            assertEquals(using1.hashCode(), using2.hashCode());
        }

        @Test
        void testEquals() {
            Using using1 = Filters.using("department_id");
            Using using2 = Filters.using("department_id");
            Using using3 = Filters.using("employee_id");
            Using using4 = Filters.using("department_id", "employee_id");

            assertTrue(using1.equals(using1));
            assertTrue(using1.equals(using2));
            assertFalse(using1.equals(using3));
            assertFalse(using1.equals(using4));
            assertFalse(using1.equals(null));
            assertFalse(using1.equals("not a Using"));
        }
    }

    private static com.landawn.abacus.query.Dsl dsl(final String product) {
        return com.landawn.abacus.query.Dsl.forDialect(com.landawn.abacus.query.SqlDialect.builder()
                .namingPolicy(NamingPolicy.NO_CHANGE)
                .sqlPolicy(com.landawn.abacus.query.SqlDialect.SqlPolicy.PARAMETERIZED_SQL)
                .productInfo(com.landawn.abacus.query.SqlDialect.ProductInfo.of(product))
                .build());
    }
}
