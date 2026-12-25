package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertRejectedProjection;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.util.NamingPolicy;

class QueryBuilderProjectionDependencyTest {

    @Nested
    class ExpressionTables {
        @Test
        void testH2DollarQuotedTextAndLineComments() {
            assertTables("H2", "// manager.id");
            assertTables("H2", "$$// manager.id$$ || name");
            assertTables("H2", "$$//$$ || manager.id", "employee e", "manager m");
            assertTables("H2", "name // manager.id");
            assertTables("H2", "$ + manager.id // supervisor.id", "employee e", "manager m");
        }

        @Test
        void testPlainEscapeStringsPreserveOnlyUnambiguousPrefix() {
            // The same backslash ends a plain string but escapes an apostrophe in a PostgreSQL E-string.
            assertTables("H2", "E'x\\' + manager.id + 'y'");
            assertTables("H2", "manager.id + E'x\\' + supervisor.id + 'y'", "employee e", "manager m");
            assertTables("H2", "/* E'x\\' + supervisor.id + 'y' */ manager.id + E'x\\' + supervisor.id + 'y'", "employee e", "manager m");
        }

        @Test
        void testLineCommentsPastCarriageReturns() {
            for (final String product : List.of("MySQL", "SQLite")) {
                assertTables(product, "id -- hidden\r + manager.id");
                assertTables(product, "id -- hidden\r + supervisor.id\n + manager.id", "employee e", "manager m");
                assertTables(product, "id /* supervisor.id */ -- hidden\r + supervisor.id\n + manager.id", "employee e", "manager m");
            }
        }

        @Test
        void testIncompleteLiteralsCannotIntroduceDependencies() {
            // Dependency discovery precedes validation of the complete SELECT item.
            assertTables("H2", "$$// manager.id");
            assertTables("MySQL", "'# manager.id");
            assertTables("SQLite", "[manager.id -- \r ");
        }

        @Test
        void testMySqlBindingsAndHashComments() {
            assertTables("MySQL", "#{manager.id} + id");
            assertTables("MySQL", "#{id} + manager.id", "employee e", "manager m");
            assertTables("MySQL", "id # manager.id\r + manager.id");
            assertTables("MySQL", "# supervisor.id\n manager.id # supervisor.id", "employee e", "manager m");
            assertTables("MySQL", "'#' + manager.id # supervisor.id", "employee e", "manager m");
        }
    }

    @Nested
    class MappedSelections {
        @Test
        void testInsertSelectDistinguishesDottedLiteralsAndComposedNamesFromSiblingReferences() {
            final Selection names = Selection.builder(Employee.class)
                    .tableAlias("e")
                    .includedPropNames(List.of("'v.1.0' AS version", "catalog.staff.name"))
                    .build();
            final Selection keys = Selection.builder(Manager.class).tableAlias("m").includedPropNames(List.of("id")).build();
            assertSql(
                    "INSERT INTO archive (version, name, id) SELECT 'v.1.0' AS version, catalog.staff.name AS \"catalog.staff.name\", "
                            + "m.id AS \"id\" FROM employee e, manager m",
                    List.of(), PSC.select(List.of(names, keys)).into("archive").from("employee e, manager m").build());
        }

        @Test
        void testMultiSelectionLabelCanShadowSubEntity() {
            final Selection labels = Selection.builder(Employee.class).tableAlias("e").includedPropNames(List.of("id AS employee", "name AS manager")).build();
            assertSql("SELECT e.id AS employee, e.name AS manager FROM employee e ORDER BY manager DESC", List.of(),
                    PSC.select(labels).from(Employee.class, "e").orderByDesc("manager").build());
        }

        @Test
        void testQualifiedSiblingPathOnMapDoesNotAddSubEntityTable() {
            final Selection fields = Selection.builder(Map.class).tableAlias("p").includedPropNames(List.of("id")).build();
            final Selection names = Selection.builder(Employee.class)
                    .tableAlias("e")
                    .includedPropNames(List.of("p.manager.id AS managerId", "t.manager.id AS teamManager"))
                    .build();
            final Selection team = Selection.builder(Employee.class).tableAlias("t").includedPropNames(List.of("id")).build();
            final AbstractQueryBuilder.ListedSubEntityMemo memo = new AbstractQueryBuilder.ListedSubEntityMemo(List.of(names, fields, team),
                    NamingPolicy.SNAKE_CASE);
            memo.resolveSiblingReferences();
            assertEquals(Map.of(), memo.get(0));
            assertEquals(Map.of("manager", Manager.class), memo.get(2));
        }

        @Test
        void testExpandedSelectionExcludesNonColumnFields() {
            final Set<String>[] names = AbstractQueryBuilder.loadPropNamesByClass(Employee.class);
            assertEquals(Set.of("id", "name", "manager.id", "supervisor.id"), names[0]);
            assertEquals(Set.of("id", "name"), names[1]);
        }

        @Test
        void testMapSelectionsDistinguishPseudoColumnsFromLongIdentifiers() {
            final Selection fields = Selection.builder(Map.class)
                    .tableAlias("p")
                    .includedPropNames(List.of("user", "current_user", "customerReferenceNumber"))
                    .build();
            for (final String product : List.of("DB2", "SQL Server")) {
                assertSql("SELECT user, current_user, p.customer_reference_number AS \"customerReferenceNumber\" FROM people p", List.of(),
                        dialect(product).select(fields).from("people p").build());
            }
        }

        @Test
        void testStrippingTrailingLineEndMustNotExposeAnUnterminatedComment() {
            final Selection selection = Selection.builder(CommentedTable.class).includedPropNames(List.of("id")).build();
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> AbstractQueryBuilder.getFromClause(List.of(selection), NamingPolicy.SNAKE_CASE));
            assertTrue(failure.getMessage().contains("must not end inside a line comment"), failure::getMessage);
            assertRejectedProjection(PSC.select("id"), query -> query.from(CommentedTable.class));
        }

        @Test
        void testSortExpandsSubEntityWhenOtherResultLabelsArePresent() {
            final Selection names = Selection.builder(Employee.class).tableAlias("e").includedPropNames(List.of("id AS employee")).build();
            assertSql("SELECT e.id AS employee FROM employee e ORDER BY m.id DESC", List.of(),
                    PSC.select(names).from(Employee.class, "e").orderByDesc("manager").build());
            assertSql("SELECT e.id AS \"employee\" FROM employee e ORDER BY m.id DESC", List.of(),
                    PSC.select(Map.of("id", "employee")).from(Employee.class, "e").orderByDesc("manager").build());
        }

        @Test
        void testSortRejectsSubEntityInsideCompoundExpressionBeforeRendering() {
            final SqlBuilder query = PSC.select("id").from(Employee.class, "e");
            assertThrows(IllegalArgumentException.class, () -> query.orderBy(List.of("id, manager"), SortDirection.DESC));
            query.groupBy("id, name");
            assertSql("SELECT e.id AS \"id\" FROM employee e GROUP BY e.id, e.name ORDER BY e.\"manager\", -e.id", List.of(),
                    query.orderBy("e.\"manager\"", "-id").build());
        }
    }

    private static void assertTables(final String product, final String expression, final String... expected) {
        final SqlBuilder query = dialect(product).select("id");
        try {
            assertEquals(List.of(expected), query.buildValidatedSubEntityFromTableRefs(Employee.class, "e", List.of(expression)), expression);
        } finally {
            query.releaseResources();
        }
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }

    @Table(name = "employee", nonColumnFields = { "display" })
    public static class Employee {
        public long id;
        public String name;
        public String display;
        public Manager manager;
        public Manager supervisor;
    }

    @Table(name = "manager", alias = "m")
    public static class Manager {
        public long id;
    }

    @Table(name = "employee--source\n\u00a0")
    public static class CommentedTable {
        public long id;
    }
}
