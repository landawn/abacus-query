package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

public class NotTest extends TestBase {

    @Test
    void testConstructor() {
        Equal innerCondition = new Equal("status", "active");
        Not condition = new Not(innerCondition);

        assertEquals(Operator.NOT, condition.operator());
        assertSame(innerCondition, condition.condition());
    }

    @Test
    void testConstructorNullConditionMessageNamesParameter() {
        // the shared operand validator used to report the internal name 'cond'
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Not(null));
        assertTrue(e.getMessage().contains("condition"), e.getMessage());
        assertFalse(e.getMessage().contains("'cond'"), e.getMessage());
    }

    @Test
    void testConstructorRejectsStructuralAndEmptyOperands() {
        Criteria criteria = Criteria.builder().where(Filters.eq("a", 1)).build();

        assertThrows(IllegalArgumentException.class, () -> Filters.not(criteria));
        assertThrows(IllegalArgumentException.class, () -> Filters.not(Filters.expr("")));
        assertThrows(IllegalArgumentException.class, () -> Filters.not(Filters.expr("   ")));
        assertThrows(IllegalArgumentException.class, () -> Filters.not(new And()));
    }

    @ParameterizedTest(name = "[{index}] NOT ({0})")
    @MethodSource("wrappedPredicateCases")
    void testConstructorWithWrappedPredicates(final Condition innerCondition) {
        Not notCondition = Filters.not(innerCondition);

        assertNotNull(notCondition);
        assertEquals(Operator.NOT, notCondition.operator());
        assertEquals(innerCondition, notCondition.condition());
    }

    @Test
    void testConstructorDoubleNegation() {
        Like likeCondition = Filters.like("name", "John%");
        Not notCondition = Filters.not(likeCondition);
        Not doubleNot = Filters.not(notCondition);

        assertEquals(notCondition, doubleNot.condition());
        assertEquals(Operator.NOT, doubleNot.operator());
    }

    @Test
    void testConstructorDeeplyNestedConnectorsRemainInvalidInUncheckedTrees() {
        Condition invalid = new Using("key");
        final Condition sibling = new Equal("id", 1);
        for (int i = 0; i < 10_000; i++) {
            invalid = new Or(List.of(new Not(invalid, true), sibling), true);
        }

        final Condition tree = invalid;
        assertTrue(AbstractCondition.containsNonPredicateComponent(tree));
        assertThrows(IllegalArgumentException.class, () -> new Not(tree));
    }

    @Test
    void testOperator() {
        Not condition = new Not(new Equal("field", "value"));
        assertEquals(Operator.NOT, condition.operator());
    }

    @Test
    void testCondition() {
        Equal innerCondition = new Equal("age", 25);
        Not condition = new Not(innerCondition);

        Equal retrieved = (Equal) condition.condition();
        assertSame(innerCondition, retrieved);
    }

    @Test
    void testConditionComplexCondition() {
        And innerAnd = new And(new Equal("a", 1), new Equal("b", 2));
        Not condition = new Not(innerAnd);

        And retrieved = (And) condition.condition();
        assertSame(innerAnd, retrieved);
    }

    @Test
    void testParameters() {
        Equal innerCondition = new Equal("name", "John");
        Not condition = new Not(innerCondition);

        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("John", params.get(0));
    }

    @Test
    void testParametersComplexCondition() {
        Between between = new Between("age", 18, 65);
        Not condition = new Not(between);

        List<Object> params = condition.parameters();
        assertEquals(2, params.size());
        assertEquals(18, (int) params.get(0));
        assertEquals(65, (int) params.get(1));
    }

    @Test
    void testParametersNullValueCondition() {
        Not condition = new Not(new Equal("field", null));
        List<Object> params = condition.parameters();

        assertEquals(0, params.size());
    }

    @Test
    void testParametersNestedCondition() {
        And innerAnd = new And(new Equal("status", "active"), new GreaterThan("age", 18));
        Not condition = new Not(innerAnd);

        List<Object> params = condition.parameters();
        assertEquals(2, params.size());
    }

    @Test
    void testParametersComplexNestedConditions() {
        Not notAndCondition = Filters.not(Filters.and(Filters.eq("status", "active"), Filters.gt("age", 18), Filters.like("email", "%@company.com")));

        assertNotNull(notAndCondition);
        assertEquals(3, notAndCondition.parameters().size());
    }

    @Test
    void testToSqlWithNoChangePolicy() {
        Equal innerCondition = new Equal("userName", "Bob");
        Not condition = new Not(innerCondition);

        assertEquals("NOT (userName = 'Bob')", condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToSqlWithSnakeCasePolicy() {
        Equal innerCondition = new Equal("firstName", "Charlie");
        Not condition = new Not(innerCondition);

        assertEquals("NOT (first_name = 'Charlie')", condition.toSql(NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testToString() {
        Like likeCondition = Filters.like("name", "%test%");
        Not notCondition = Filters.not(likeCondition);

        assertEquals("NOT (name LIKE '%test%')", notCondition.toString());
    }

    @Test
    void testToStringWithEqual() {
        Not condition = new Not(new Equal("status", "active"));
        assertEquals("NOT (status = 'active')", condition.toString());
    }

    @Test
    void testToStringEmptyJunctionNegatesBooleanIdentity() {
        // An initialized empty junction is a complete predicate (1 = 1 / 1 = 0), so NOT accepts it.
        assertEquals("NOT (1 = 1)", new Not(Filters.and()).toString());
        assertEquals("NOT (1 = 0)", Filters.not(Filters.or()).toString());
        assertEquals("NOT (1 = 1)", Filters.and().not().toString());
        assertTrue(new Not(Filters.and()).parameters().isEmpty());
    }

    @Test
    void testDeepNegationPreservesGroupingAndValueSemantics() {
        final int depth = 10_000;
        Condition first = new Equal("userId", 7);
        Condition copy = new Equal("userId", 7);
        int expectedHash = first.hashCode();

        for (int i = 0; i < depth; i++) {
            first = new Not(first);
            copy = new Not(copy);
            expectedHash = 31 * (31 * 17 + Operator.NOT.hashCode()) + expectedHash;
            if (expectedHash == 0) {
                expectedHash = 1;
            }
        }

        assertEquals("NOT (".repeat(depth) + "user_id = 7" + ")".repeat(depth), first.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals(List.of(7), first.parameters());
        assertEquals(first, copy);
        assertNotEquals(first, new Not(copy));
        assertNotEquals(first, new Not(new Equal("userId", 7)));
        assertEquals(expectedHash, first.hashCode());
        assertFalse(AbstractCondition.containsNonPredicateComponent(first));
    }

    @Test
    void testMixedNegationsAndJunctionsPreserveOperandOrderAtEveryDepth() {
        final int depth = 10_000;
        final Equal sibling = new Equal("y", 2);
        Condition first = new Equal("x", 1);
        Condition copy = new Equal("x", 1);
        Condition different = new Equal("x", 3);

        for (int i = 0; i < depth; i++) {
            first = new And(new Not(first), sibling);
            copy = new And(new Not(copy), sibling);
            different = new And(new Not(different), sibling);
        }

        assertEquals("((NOT (".repeat(depth) + "x = 1" + ")) AND (y = 2))".repeat(depth), first.toSql(null));
        final List<Object> bindings = Criteria.builder().where(new Not(first)).build().parameters();
        assertEquals(depth + 1, bindings.size());
        assertEquals(1, bindings.get(0));
        assertEquals(2, bindings.get(depth));
        assertEquals(first, copy);
        assertNotEquals(first, different);
        assertEquals(first.hashCode(), copy.hashCode());
        assertFalse(AbstractCondition.containsNonPredicateComponent(first));
    }

    @Test
    void testNegationsRespectCustomRenderingAndParameters() {
        final Not custom = new Not(new Equal("ignored", 1)) {
            @Override
            public String toSql(final NamingPolicy namingPolicy) {
                return "custom -- tail";
            }

            @Override
            public ImmutableList<Object> parameters() {
                return ImmutableList.of(17);
            }
        };

        final Not twice = new Not(new Not(custom));
        assertEquals("NOT (NOT (custom -- tail\n))", twice.toSql(null));
        assertEquals(List.of(17), twice.parameters());
        final And and = new And(twice, new Equal("value", 2));
        assertEquals("((NOT (NOT (custom -- tail\n))) AND (value = 2))", and.toString());
        assertEquals(List.of(17, 2), and.parameters());
        assertNotEquals(and, new And(new Not(custom), new Equal("value", 2)));
    }

    @Test
    void testHashCode() {
        Equal inner = new Equal("field", "value");
        Not cond1 = new Not(inner);
        Not cond2 = new Not(new Equal("field", "value"));

        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testNestedNegationHashMatchesSingleNegationPerLevel() {
        final Equal leaf = new Equal("a", 1);
        final int single = new Not(leaf).hashCode();
        assertEquals(single, Not.wrapHash(leaf.hashCode(), 1));
        assertEquals(Not.wrapHash(single, 1), new Not(new Not(leaf)).hashCode());
        assertEquals(Not.wrapHash(single, 2), new Not(new Not(new Not(leaf))).hashCode());
    }

    @Test
    void testEquals() {
        Like likeCondition1 = Filters.like("name", "%test%");
        Like likeCondition2 = Filters.like("name", "%test%");
        Like likeCondition3 = Filters.like("name", "%demo%");

        Not not1 = Filters.not(likeCondition1);
        Not not2 = Filters.not(likeCondition2);
        Not not3 = Filters.not(likeCondition3);

        assertTrue(not1.equals(not1));
        assertTrue(not1.equals(not2));
        assertFalse(not1.equals(not3));
        assertFalse(not1.equals(null));
        assertFalse(not1.equals("not a Not"));
    }

    @Test
    void testEqualsShortCircuitsOnOperatorTypeDepthAndSharedTailBeforeComparingInnerConditions() {
        final class CountingCondition extends ComposableCondition {
            int equalsCalls;
            private final String label;

            CountingCondition(final String label) {
                super(Operator.EQUAL);
                this.label = label;
            }

            @Override
            public ImmutableList<Object> parameters() {
                return ImmutableList.empty();
            }

            @Override
            public String toSql(final NamingPolicy namingPolicy) {
                return label + " = 1";
            }

            @Override
            public boolean equals(final Object obj) {
                equalsCalls++;
                return obj instanceof final CountingCondition other && label.equals(other.label);
            }

            @Override
            public int hashCode() {
                return label.hashCode();
            }
        }

        final class CustomOpNot extends Not {
            private final Operator customOp;

            CustomOpNot(final Condition cond, final Operator customOp) {
                super(cond);
                this.customOp = customOp;
            }

            @Override
            public Operator operator() {
                return customOp;
            }
        }

        final CountingCondition left = new CountingCondition("x");
        final CountingCondition rightSame = new CountingCondition("x");
        final CountingCondition rightDiff = new CountingCondition("y");

        // Different types (non-Not, Not subclass, or mismatched nesting depth) short-circuit without comparing inner conditions.
        assertFalse(new Not(left).equals(new Equal("x", 1)));
        assertFalse(new Not(new Not(left)).equals(new Equal("x", 1)));
        final Not customSubclass = new Not(rightSame) {
        };
        assertFalse(new Not(left).equals(customSubclass));
        assertFalse(new Not(new Not(left)).equals(new Not(customSubclass)));
        assertFalse(new Not(new Not(left)).equals(new Not(rightSame)));
        assertEquals(0, left.equalsCalls);
        assertEquals(0, rightSame.equalsCalls);

        // Different operators short-circuit without comparing inner conditions (both for custom operator override and uninitialized Not).
        assertFalse(new CustomOpNot(left, Operator.NOT).equals(new CustomOpNot(rightSame, Operator.NOT_EXISTS)));
        assertFalse(new Not(left).equals(new Not()));
        assertFalse(new Not(new Not(left)).equals(new Not()));
        assertEquals(0, left.equalsCalls);
        assertEquals(0, rightSame.equalsCalls);

        // Shared inner condition instance short-circuits by reference identity without invoking inner equals().
        final Not sharedTail = new Not(left);
        assertTrue(new Not(left).equals(new Not(left)));
        assertTrue(new Not(sharedTail).equals(new Not(sharedTail)));
        assertEquals(0, left.equalsCalls);

        // Matching types and operators with distinct inner instances compare inner conditions.
        assertTrue(new CustomOpNot(left, Operator.NOT).equals(new CustomOpNot(rightSame, Operator.NOT)));
        assertEquals(1, left.equalsCalls);

        assertFalse(new CustomOpNot(left, Operator.NOT).equals(new CustomOpNot(rightDiff, Operator.NOT)));
        assertEquals(2, left.equalsCalls);

        assertTrue(new Not(left).equals(new Not(rightSame)));
        assertEquals(3, left.equalsCalls);

        assertTrue(new Not(new Not(left)).equals(new Not(new Not(rightSame))));
        assertEquals(4, left.equalsCalls);

        assertFalse(new Not(new Not(left)).equals(new Not(new Not(rightDiff))));
        assertEquals(5, left.equalsCalls);
    }

    private static Stream<Condition> wrappedPredicateCases() {
        return Stream.of(Filters.between("age", 18, 65), Filters.in("status", Arrays.asList("active", "pending")), Filters.like("name", "%test%"));
    }
}
