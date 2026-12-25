package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

/** The predicate and scalar operand checks shared by condition constructors. */
class PredicateValidationTest extends TestBase {

    @Test
    void testClassificationIgnoresKeywordsInsideNestedComments() {
        assertFalse(AbstractCondition.isClause(Filters.expr("/* a /* b */ WHERE x = 1 */ y = 1")));
        assertTrue(AbstractCondition.isClause(Filters.expr("/* a /* b */ */ WHERE x = 1")));
        assertTrue(AbstractCondition.isClause(Filters.expr("ORDER /* a /* b */ c */ BY id")));
        assertFalse(AbstractCondition.isOnOrUsing(Filters.expr("/* a /* b */ ON x = 1 */ y = 1")));
        assertTrue(AbstractCondition.isOnOrUsing(Filters.expr("/* a /* b */ */ USING (id)")));
        assertTrue(AbstractCondition.containsNonPredicateComponent(Filters.expr("/* a /* b */ x */")));
    }

    @Test
    void testQuantifiersMatchOnlyTheirOwnOperator() {
        final SubQuery select = new SubQuery("SELECT id FROM t");
        final Any mismatched = new Any(select) {
            @Override
            public Operator operator() {
                return Operator.ALL;
            }
        };
        assertTrue(AbstractCondition.isQuantifiedSubQueryOperand(new All(select)));
        assertTrue(AbstractCondition.isQuantifiedSubQueryOperand(new Some(select)));
        assertTrue(AbstractCondition.isQuantifiedSubQueryOperand(new Any(select)));
        assertFalse(AbstractCondition.isQuantifiedSubQueryOperand(mismatched));
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", mismatched));
    }

    @Test
    void testConnectorsInsideAnExistsSubqueryStayInTheirOwnScope() {
        final SubQuery custom = new SubQuery("t", "id", null) {
            @Override
            public Operator operator() {
                return Operator.ON;
            }
        };
        for (final Condition exists : List.of(new Exists(custom), new NotExists(custom))) {
            assertFalse(AbstractCondition.containsNonPredicateComponent(exists));
            assertFalse(AbstractCondition.containsNonPredicateComponent(new And(exists)));
            assertFalse(AbstractCondition.containsNonPredicateComponent(new Not(exists)));
        }
    }

    @Test
    void testPredicateSnapshotCapturesCustomExistenceOperandsAndRejectsCycles() {
        final SubQuery select = new SubQuery("SELECT id FROM t WHERE k = ?", List.of(4));
        final NotExists custom = new NotExists(select) {
        };
        final Condition checked = AbstractCondition.snapshotPredicate(custom, "WHERE", null);
        assertEquals(NotExists.class, checked.getClass());
        assertSame(select, ((NotExists) checked).subQuery());
        assertEquals(List.of(4), checked.parameters());

        final Exists recursive = new Exists(select) {
            @Override
            public Condition condition() {
                return this;
            }
        };
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new Where(recursive));
        assertTrue(failure.getMessage().contains("Cyclic"));
    }

    @Test
    void testSnapshotCapturesCustomCellAndItsCurrentChild() {
        final Cell source = new Cell(Operator.NOT, Filters.eq("userId", 7)) {
            @Override
            public String toSql(final NamingPolicy policy) {
                throw new AssertionError("A snapshot must render the captured operator and operand");
            }
        };
        final Condition snapshot = AbstractCondition.snapshotPredicate(source, "WHERE", null);
        assertEquals(Operator.NOT, snapshot.operator());
        assertEquals("NOT user_id = 7", snapshot.toSql(SNAKE_CASE));
        assertEquals(List.of(7), snapshot.parameters());
    }

    @ParameterizedTest(name = "Pagination or set operation {0}")
    @ValueSource(strings = { "OFFSET + reportSize FETCH FIRST 5 ROWS ONLY", "LIMIT @@ROWCOUNT OFFSET 2", "MINUS (TABLE archive)", "EXCEPT (VALUES (1))",
            "LIMIT + (ABS(1)), 2" })
    void testClausePrefixesCannotBecomeScalarOperands(final String clause) {
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", SqlExpression.of(clause)));
    }

    @Test
    void testDialectPreparationCanRejectSimpleNamesWithoutChangingTheRenderedLiteral() {
        final SqlExpression column = SqlExpression.of("status");
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateScalarExpression(column, "value", text -> "WHERE " + text));
        assertEquals("status", AbstractCondition.validateScalarExpression(column, "value", text -> "quoted." + text));
        assertEquals("status", SqlExpression.converter(null).apply("status"));
        assertFalse(AbstractCondition.isClause((Operator) null));
        assertFalse(AbstractCondition.isOnOrUsing((Condition) null));
        assertFalse(AbstractCondition.isQuantifiedSubQueryOperand(column));
    }

    @Test
    void testQuantifiedAndSetOperatorsCannotBeInterchanged() {
        final SubQuery query = new SubQuery("SELECT id FROM events");
        final IllegalArgumentException invalidQuantifier = assertThrows(IllegalArgumentException.class,
                () -> new AbstractQuantifiedSubQuery(Operator.UNION, query) {
                });
        assertTrue(invalidQuantifier.getMessage().contains("ALL, ANY, or SOME"));
        final IllegalArgumentException invalidSetOperation = assertThrows(IllegalArgumentException.class, () -> new AbstractSetOperation(Operator.ANY, query) {
        });
        assertTrue(invalidSetOperation.getMessage().contains("UNION"));
        assertThrows(IllegalArgumentException.class, () -> new Clause(Operator.UNION, new SubQuery(), false) {
        });
        assertEquals("ALL (SELECT id FROM events)", new All(query).toSql(null));
        assertEquals("null ()", new All().toSql(null));
    }
}
