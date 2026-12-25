package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class ClauseTest extends TestBase {

    @Test
    void testConstructor() {
        Condition condition = Filters.eq("test", "value");
        TestClause clause = new TestClause(Operator.WHERE, condition);
        assertNotNull(clause);
        assertNotNull(clause.operator());
        assertNotNull(clause.condition());
    }

    @Test
    void testConstructorNullOperatorThrowsIllegalArgumentException() {
        // A null operator is an IllegalArgumentException (previously threw NullPointerException).
        assertThrows(IllegalArgumentException.class, () -> new TestClause(null, Filters.eq("test", "value")));
    }

    @Test
    void testConstructorRejectsClauseLikeConnectorAndEmptyExpressions() {
        assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("WHERE a = 1")));
        assertThrows(IllegalArgumentException.class, () -> new Having(Filters.expr("HAVING COUNT(*) > 1")));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(Filters.expr("GROUP BY name")));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(Filters.expr("ORDER BY name")));
        assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("ON a.id = b.id")));
        assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("")));
        assertThrows(IllegalArgumentException.class, () -> new Where(new And()));
    }

    @Test
    void testConstructorRejectsJoinOperatorsAndInvalidSetOperands() {
        final Condition predicate = Filters.eq("id", 1);

        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.JOIN, predicate));
        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.LEFT_JOIN, predicate));
        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.UNION, predicate));
        assertDoesNotThrow(() -> new TestClause(Operator.UNION, Filters.subQuery("SELECT id FROM archived_users")));
    }

    @Test
    void testConstructorRejectsNestedClauses() {
        assertThrows(IllegalArgumentException.class, () -> new Where(new OrderBy("name")));
        assertThrows(IllegalArgumentException.class, () -> new Having(new Where(Filters.eq("a", 1))));
    }

    @Test
    void testConstructorRejectsNonClauseOperator() {
        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.EQUAL, Filters.eq("id", 1)));
    }

    @Test
    void testConstructorRejectsOtherWrappedNonPredicateComponents() {
        final SubQuery subQuery = new SubQuery("SELECT id FROM users");

        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.WHERE, new TestComposableWrapper(new OrderBy("name"))));
        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.WHERE, new TestComposableWrapper(new Any(subQuery))));
        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.WHERE, new TestComposableWrapper(new SqlExpression(" "))));
        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.WHERE, new Equal()));
        assertDoesNotThrow(() -> new TestClause(Operator.WHERE, new TestComposableWrapper(new Equal("id", 1))));
    }

    @Test
    void testConstructorRejectsWrappedOnConnector() {
        final Condition wrappedOn = new TestComposableWrapper(new On("orders.customer_id", "customers.id"));

        assertThrows(IllegalArgumentException.class, () -> new TestClause(Operator.WHERE, wrappedOn));
    }

    @Test
    void testValidateCurrentOperandWithTrustedFlagFalseAndDeserializedClause() {
        // Package-private Clause(op, cond, false) honors trusted=false and rejects invalid operands.
        assertThrows(IllegalArgumentException.class, () -> new Clause(Operator.WHERE, Filters.where(Filters.eq("a", 1)), false) {
        });
        assertThrows(IllegalArgumentException.class, () -> new Clause(Operator.WHERE, SqlExpression.of("/* open"), false) {
        });
        final Condition stableCond = Filters.eq("a", 1);
        final Clause untrustedValid = new Clause(Operator.WHERE, stableCond, false) {
        };
        assertSame(stableCond, untrustedValid.validateCurrentOperand(Operator.WHERE, stableCond));

        // Package-private Clause(op, cond, true) trusts pre-validated operands.
        final Clause trustedClause = new Clause(Operator.WHERE, stableCond, true) {
        };
        assertSame(stableCond, trustedClause.validateCurrentOperand(Operator.WHERE, stableCond));

        // Exercising every guard of validateCurrentOperand's fast path.
        assertThrows(IllegalArgumentException.class, () -> trustedClause.validateCurrentOperand(null, stableCond));
        assertThrows(IllegalArgumentException.class, () -> trustedClause.validateCurrentOperand(Operator.WHERE, null));
        assertSame(stableCond, trustedClause.validateCurrentOperand(Operator.HAVING, stableCond));
        final Condition otherCond = Filters.eq("b", 2);
        assertSame(otherCond, trustedClause.validateCurrentOperand(Operator.WHERE, otherCond));
        final SqlExpression unstableExpr = new SqlExpression("a = 1") {
        };
        final Clause unstableClause = new Clause(Operator.WHERE, unstableExpr, true) {
        };
        assertSame(unstableExpr, unstableClause.validateCurrentOperand(Operator.WHERE, unstableExpr));

        // Deserialized/uninitialized Clause (operator == null) still validates its operand on validateCurrentOperand.
        final Clause uninit = new Clause() {
        };
        assertThrows(IllegalArgumentException.class, () -> uninit.validateCurrentOperand(Operator.WHERE, SqlExpression.of("ORDER BY x")));
        assertEquals(Filters.eq("a", 1), uninit.validateCurrentOperand(Operator.WHERE, Filters.eq("a", 1)));
    }

    @Test
    void testOperator() {
        TestClause clause = new TestClause(Operator.GROUP_BY, Filters.eq("test", "value"));
        assertEquals(Operator.GROUP_BY, clause.operator());
    }

    @Test
    void testCondition() {
        Condition condition = Filters.eq("status", "active");
        TestClause clause = new TestClause(Operator.WHERE, condition);

        Condition retrieved = clause.condition();

        assertEquals(condition, retrieved);
    }

    @Test
    void testParameters() {
        Condition condition = Filters.between("age", 18, 65);
        TestClause clause = new TestClause(Operator.WHERE, condition);

        List<Object> params = clause.parameters();

        assertNotNull(params);
        assertEquals(2, params.size());
        assertEquals(18, params.get(0));
        assertEquals(65, params.get(1));
    }

    @Test
    void testParametersWithComplexCondition() {
        Condition complex = Filters.and(Filters.eq("status", "active"), Filters.gt("age", 18), Filters.isNotNull("email"));
        TestClause clause = new TestClause(Operator.WHERE, complex);

        List<Object> params = clause.parameters();
        assertEquals(2, params.size());
    }

    @Test
    void testInheritedMethodsFromCell() {
        GreaterThan gt = Filters.gt("price", 100);
        TestClause clause = new TestClause(Operator.WHERE, gt);

        // Test condition
        Condition retrieved = clause.condition();
        assertEquals(gt, retrieved);

        // Test parameters
        var params = clause.parameters();
        assertEquals(1, params.size());
        assertEquals(100, params.get(0));
    }

    @Test
    void testToSqlWithSnakeCaseNamingPolicy() {
        Condition condition = Filters.eq("userName", "John");
        TestClause clause = new TestClause(Operator.WHERE, condition);

        String result = clause.toSql(NamingPolicy.SNAKE_CASE);

        assertNotNull(result);
        assertTrue(result.contains("WHERE"));
    }

    @Test
    void testToString() {
        Equal eq = Filters.eq("status", "active");
        TestClause clause = new TestClause(Operator.WHERE, eq);

        String result = clause.toString();
        assertTrue(result.contains("WHERE"));
        assertTrue(result.contains("status = 'active'"));
    }

    @Test
    void testToStringWithHavingClause() {
        Condition condition = Filters.eq("status", "active");
        TestClause clause = new TestClause(Operator.HAVING, condition);

        String result = clause.toString();

        assertNotNull(result);
        assertTrue(result.contains("HAVING"));
    }

    @Test
    void testHashCode() {
        Condition condition = Filters.eq("test", "value");
        TestClause clause1 = new TestClause(Operator.WHERE, condition);
        TestClause clause2 = new TestClause(Operator.WHERE, Filters.eq("test", "value"));

        assertEquals(clause1.hashCode(), clause2.hashCode());
    }

    @Test
    void testEqualsSameInstance() {
        TestClause clause = new TestClause(Operator.WHERE, Filters.eq("a", 1));
        assertEquals(clause, clause);
    }

    @Test
    void testEqualsEqualClauses() {
        TestClause clause1 = new TestClause(Operator.WHERE, Filters.eq("status", "active"));
        TestClause clause2 = new TestClause(Operator.WHERE, Filters.eq("status", "active"));

        assertEquals(clause1, clause2);
    }

    @Test
    void testEqualsDifferentCondition() {
        TestClause clause1 = new TestClause(Operator.WHERE, Filters.eq("a", 1));
        TestClause clause2 = new TestClause(Operator.WHERE, Filters.eq("b", 2));

        assertNotEquals(clause1, clause2);
    }

    @Test
    void testEqualsDifferentOperator() {
        TestClause clause1 = new TestClause(Operator.WHERE, Filters.eq("a", 1));
        TestClause clause2 = new TestClause(Operator.HAVING, Filters.eq("a", 1));

        assertNotEquals(clause1, clause2);
    }

    @Test
    void testEqualsDifferentType() {
        TestClause clause = new TestClause(Operator.WHERE, Filters.eq("a", 1));
        assertNotEquals(clause, "not a clause");
    }

    @Test
    void testEqualsNull() {
        TestClause clause = new TestClause(Operator.WHERE, Filters.eq("a", 1));
        assertNotEquals(clause, null);
    }

    private static class TestClause extends Clause {
        public TestClause(Operator operator, Condition condition) {
            super(operator, condition);
        }
    }

    private static final class TestComposableWrapper extends ComposableCell {
        TestComposableWrapper(final Condition condition) {
            super(Operator.NOT, condition);
        }
    }
}
