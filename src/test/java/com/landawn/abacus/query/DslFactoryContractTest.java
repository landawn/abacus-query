package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import com.landawn.abacus.TestBase;

class DslFactoryContractTest extends TestBase {

    @ParameterizedTest(name = "{0}")
    @EnumSource(Factory.class)
    void testForDialectReusesPredefinedConstants(final Factory factory) {
        assertSame(factory.dsl, Dsl.forDialect(factory.dsl.sqlDialect()), factory.name());
    }

    @ParameterizedTest
    @CsvSource({ "MSB, users,   name,      (name),       #{name}", "MSC, users,   userName,  (user_name),  #{userName}",
            "MAC, ACCOUNT, firstName, (FIRST_NAME), #{firstName}", "MLC, account, firstName, (firstName),  #{firstName}" })
    void testInsertSingleColumnPreservesMyBatisBindingName(final Factory factory, final String table, final String property, final String expectedColumn,
            final String expectedBinding) {
        final String sql = factory.dsl.insert(property).into(table).build().query();
        assertTrue(sql.contains("INSERT INTO " + table));
        assertTrue(sql.contains(expectedColumn));
        assertTrue(sql.contains("VALUES"));
        assertTrue(sql.contains(expectedBinding));
    }

    @ParameterizedTest
    @CsvSource({ "MSB, users,   email,        '(firstName, lastName, email)',          #{email}",
            "MSC, users,   emailAddress, '(first_name, last_name, email_address)', #{emailAddress}",
            "MAC, ACCOUNT, email,        '(FIRST_NAME, LAST_NAME, EMAIL)',         #{email}",
            "MLC, account, emailAddress, '(firstName, lastName, emailAddress)',    #{emailAddress}" })
    void testInsertColumnsUseDialectNamesAndOriginalMyBatisBindings(final Factory factory, final String table, final String thirdProperty,
            final String expectedColumns, final String thirdBinding) {
        final String sql = factory.dsl.insert("firstName", "lastName", thirdProperty).into(table).build().query();
        assertTrue(sql.contains("INSERT INTO " + table));
        assertTrue(sql.contains(expectedColumns));
        assertTrue(sql.contains("VALUES"));
        assertTrue(sql.contains("#{firstName}"));
        assertTrue(sql.contains("#{lastName}"));
        assertTrue(sql.contains(thirdBinding));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Factory.class, names = { "NSB", "NLC" })
    void testInsertReturningPreservesNamedParameters(final Factory factory) {
        assertSql("INSERT INTO users (firstName, lastName) VALUES (:firstName, :lastName) RETURNING id", List.of(),
                factory.dsl.insert("firstName", "lastName").into("users").append(" RETURNING id").build());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Factory.class)
    void testUpdateDeleteAndCountRejectUnterminatedTableCommentsAtCreation(final Factory factory) {
        final String expected = "tableName must not contain an unterminated block comment: t /* x";
        final Dsl dsl = factory.dsl;
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dsl.update("t /* x")).getMessage(), factory.name());
        assertEquals(expected,
                assertThrows(IllegalArgumentException.class, () -> dsl.update("t /* x", com.landawn.abacus.query.entity.Account.class)).getMessage(),
                factory.name());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dsl.deleteFrom("t /* x")).getMessage(), factory.name());
        assertEquals(expected,
                assertThrows(IllegalArgumentException.class, () -> dsl.deleteFrom("t /* x", com.landawn.abacus.query.entity.Account.class)).getMessage(),
                factory.name());
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> dsl.selectCountFrom("t /* x")).getMessage(), factory.name());
    }

    @Test
    void testTableValidationPrecedesSetAndAcceptsClosedOrQuotedComments() {
        final String expected = "tableName must not contain an unterminated block comment: t /* x";
        // The table name is checked before the column list, so it wins over a later comment-bearing SET column.
        assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> PSC.update("t /* x").set("a -- b")).getMessage());
        // Blank names keep their own message; terminated and quoted comments are accepted.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> PSC.update(" ")).getMessage().contains("tableName"));
        assertEquals("UPDATE t /* x */ SET a = ?", PSC.update("t /* x */").set("a").build().query());
        assertEquals("DELETE FROM \"t/*x\"", PSC.deleteFrom("\"t/*x\"").build().query());
        assertEquals("DELETE FROM t", PSC.deleteFrom("t", com.landawn.abacus.query.entity.Account.class).build().query());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Factory.class, names = { "PSB", "PAC", "PLC" })
    void testSelectReturnsIndependentBuilders(final Factory factory) {
        // Each factory call returns a new SqlBuilder instance
        SqlBuilder instance1 = factory.dsl.select("*");
        SqlBuilder instance2 = factory.dsl.select("*");

        assertNotNull(instance1);
        assertNotNull(instance2);
        assertNotSame(instance1, instance2);
        assertSql("SELECT * FROM first_table", List.of(), instance1.from("first_table").build());
        assertSql("SELECT * FROM second_table", List.of(), instance2.from("second_table").build());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Factory.class, names = { "MSB", "MSC" })
    void testSelectPreservesCountExpression(final Factory factory) {
        assertSql("SELECT COUNT(*) FROM users", List.of(), factory.dsl.select("COUNT(*)").from("users").build());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Factory.class, names = { "NAC", "NLC" })
    void testSelectRejectsEmptyExpressionColumnsAndSelections(final Factory factory) {
        assertThrows(IllegalArgumentException.class, () -> {
            factory.dsl.select("");
        });

        assertThrows(IllegalArgumentException.class, () -> {
            factory.dsl.select(new String[0]);
        });

        assertThrows(IllegalArgumentException.class, () -> {
            factory.dsl.select(new ArrayList<Selection>());
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Factory.class, names = { "NAC", "NLC" })
    void testSelectPreservesTableNameCase(final Factory factory) {
        assertSql("SELECT * FROM userAccounts", List.of(), factory.dsl.select("*").from("userAccounts").build());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Factory.class, names = { "NSB", "NSC" })
    void testForUpdateAppendsLockingClause(final Factory factory) {
        final String sql = factory.dsl.select("*").from("users").where(Filters.eq("id", 1)).forUpdate().build().query();
        assertTrue(sql.contains("FOR UPDATE"));
    }

    @ParameterizedTest
    @CsvSource({ "MAC, ACCOUNT, IS_ACTIVE = #{isActive}", "MLC, account, isActive = #{isActive}" })
    void testSelectCountUsesDialectColumnNamesWithMyBatisBindings(final Factory factory, final String table, final String expectedPredicate) {
        final String sql = factory.dsl.selectCountFrom(table).where(Filters.eq("isActive", true)).build().query();
        assertTrue(sql.contains("SELECT count(*)"));
        assertTrue(sql.contains("FROM " + table));
        assertTrue(sql.contains("WHERE"));
        assertTrue(sql.contains(expectedPredicate));
    }

    enum Factory {
        PSB(Dsl.PSB),
        PSC(Dsl.PSC),
        PAC(Dsl.PAC),
        PLC(Dsl.PLC),
        NSB(Dsl.NSB),
        NSC(Dsl.NSC),
        NAC(Dsl.NAC),
        NLC(Dsl.NLC),
        SCSB(Dsl.SCSB),
        ACSB(Dsl.ACSB),
        LCSB(Dsl.LCSB),
        MSB(Dsl.MSB),
        MSC(Dsl.MSC),
        MAC(Dsl.MAC),
        MLC(Dsl.MLC);

        final Dsl dsl;

        Factory(final Dsl dsl) {
            this.dsl = dsl;
        }
    }
}
