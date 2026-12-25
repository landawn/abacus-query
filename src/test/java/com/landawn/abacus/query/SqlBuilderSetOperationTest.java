package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.landawn.abacus.TestBase;

/** The five set operations share the same builder, complete-query and projected-column overloads. */
class SqlBuilderSetOperationTest extends TestBase {
    @ParameterizedTest
    @EnumSource(Operation.class)
    void testBuilderOperandPreservesBindingOrder(final Operation op) {
        final SqlBuilder left = PSC.select("id").from("users").where(Filters.eq("type", "USER"));
        final SqlBuilder right = PSC.select("id").from("admins").where(Filters.eq("type", "ADMIN"));
        assertSql("SELECT id FROM users WHERE type = ? " + op.sql + " SELECT id FROM admins WHERE type = ?", Arrays.asList("USER", "ADMIN"),
                op.builder.apply(left, right).build());
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testNamedOperandRenamesConflictingParametersInBindingOrder(final Operation op) {
        final SqlBuilder left = NSC.select("id").from("users").where(Filters.eq("status", "ACTIVE"));
        final SqlBuilder right = NSC.select("id").from("archived_users").where(Filters.eq("status", "INACTIVE"));
        assertSql("SELECT id FROM users WHERE status = :status " + op.sql + " SELECT id FROM archived_users WHERE status = :status_2",
                List.of("ACTIVE", "INACTIVE"), op.builder.apply(left, right).build());
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testBuilderOperandPreservesColumnsAndRejectsSelfReference(final Operation op) {
        final SqlBuilder left = PSC.select("id", "name").from("users");
        final SqlBuilder right = PSC.select("id", "name").from("customers");
        assertSql("SELECT id, name FROM users " + op.sql + " SELECT id, name FROM customers", List.of(), op.builder.apply(left, right).build());

        final SqlBuilder self = PSC.select("id").from("users");
        try {
            assertThrows(IllegalArgumentException.class, () -> op.builder.apply(self, self));
        } finally {
            self.releaseResources();
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testCompleteQueryOperand(final Operation op) {
        final SqlBuilder left = PSC.select("id").from("users");
        assertSql("SELECT id FROM users " + op.sql + " SELECT id FROM admins", List.of(), op.query.apply(left, "SELECT id FROM admins").build());
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testCompleteQueryOperandWithSeveralColumns(final Operation op) {
        final SqlBuilder left = PSC.select("id", "name").from("users");
        assertSql("SELECT id, name FROM users " + op.sql + " SELECT id, name FROM customers", List.of(),
                op.query.apply(left, "SELECT id, name FROM customers").build());
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testCompleteQueryOverloadRejectsABareColumn(final Operation op) {
        // String operands must be complete queries. A column list would fail later with an unrelated missing-FROM error.
        final SqlBuilder left = PSC.select("id").from("users");
        try {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> op.query.apply(left, "id"));
            assertTrue(failure.getMessage().contains("SELECT sub-query"), failure::getMessage);
        } finally {
            left.releaseResources();
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testColumnCollectionStartsANewSelect(final Operation op) {
        final SqlBuilder left = PSC.select("id").from("users");
        assertSql("SELECT id FROM users " + op.sql + " SELECT id FROM admins", List.of(),
                op.columns.apply(left, Collections.singletonList("id")).from("admins").build());
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void testColumnCollectionKeepsProjectionOrder(final Operation op) {
        final SqlBuilder left = PSC.select("id", "name").from("users");
        assertSql("SELECT id, name FROM users " + op.sql + " SELECT id, name FROM customers", List.of(),
                op.columns.apply(left, Arrays.asList("id", "name")).from("customers").build());
    }

    private enum Operation {
        UNION("UNION", SqlBuilder::union, SqlBuilder::union, SqlBuilder::unionSelect),
        UNION_ALL("UNION ALL", SqlBuilder::unionAll, SqlBuilder::unionAll, SqlBuilder::unionAllSelect),
        INTERSECT("INTERSECT", SqlBuilder::intersect, SqlBuilder::intersect, SqlBuilder::intersectSelect),
        EXCEPT("EXCEPT", SqlBuilder::except, SqlBuilder::except, SqlBuilder::exceptSelect),
        MINUS("MINUS", SqlBuilder::minus, SqlBuilder::minus, SqlBuilder::minusSelect);

        private final String sql;
        private final BiFunction<SqlBuilder, SqlBuilder, SqlBuilder> builder;
        private final BiFunction<SqlBuilder, String, SqlBuilder> query;
        private final BiFunction<SqlBuilder, Collection<String>, SqlBuilder> columns;

        Operation(final String sql, final BiFunction<SqlBuilder, SqlBuilder, SqlBuilder> builder, final BiFunction<SqlBuilder, String, SqlBuilder> query,
                final BiFunction<SqlBuilder, Collection<String>, SqlBuilder> columns) {
            this.sql = sql;
            this.builder = builder;
            this.query = query;
            this.columns = columns;
        }
    }
}
