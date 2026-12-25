package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

public class OrTest extends TestBase {

    @Test
    void testConstructor_EmptyConditions() {
        Or junction = new Or();
        assertEquals(0, junction.conditions().size());
    }

    @Test
    void testConstructor_NullConditionInArray() {
        assertThrows(IllegalArgumentException.class, () -> new Or(new Equal("a", 1), null, new Equal("b", 2)));
    }

    @Test
    void testConstructor_SingleCondition() {
        Equal cond = new Equal("status", "active");
        Or junction = new Or(cond);
        assertEquals(1, junction.conditions().size());
    }

    @Test
    void testConstructor_VarArgs() {
        Equal cond1 = new Equal("a", 1);
        Equal cond2 = new Equal("b", 2);
        Or junction = new Or(cond1, cond2);

        assertEquals(2, junction.conditions().size());
        assertEquals(Operator.OR, junction.operator());
    }

    @Test
    void testConstructorRejectsClauseOperand() {
        assertThrows(IllegalArgumentException.class, () -> new Or(new OrderBy("name")));
    }

    @Test
    void testConstructorRejectsOnConnectorOperand() {
        assertThrows(IllegalArgumentException.class, () -> new Or(Filters.on("a.id", "b.a_id"), Filters.eq("active", true)));
    }

    @Test
    void testFactoryWithEmptyVarArgs() {
        Or or = Filters.or();

        assertNotNull(or);
        assertEquals(0, or.conditions().size());
    }

    @Test
    void testFactoryWithVarArgs() {
        Equal eq1 = Filters.eq("status", "active");
        Equal eq2 = Filters.eq("status", "pending");
        Equal eq3 = Filters.eq("status", "review");

        Or or = Filters.or(eq1, eq2, eq3);

        assertNotNull(or);
        assertEquals(Operator.OR, or.operator());
        assertEquals(3, or.conditions().size());
    }

    @Test
    void testConstructor_Collection() {
        Equal cond1 = new Equal("a", 1);
        Equal cond2 = new Equal("b", 2);
        List<Condition> conditions = Arrays.asList(cond1, cond2);

        Or junction = new Or(conditions);
        assertEquals(2, junction.conditions().size());
    }

    @Test
    void testConstructor_NullConditionInCollection() {
        List<Condition> conditions = new ArrayList<>();
        conditions.add(new Equal("a", 1));
        conditions.add(null);
        assertThrows(IllegalArgumentException.class, () -> new Or(conditions));
    }

    @Test
    void testFactoryWithCollection() {
        List<Condition> conditions = Arrays.asList(Filters.like("name", "John%"), Filters.like("name", "Jane%"));

        Or or = Filters.or(conditions);

        assertEquals(2, or.conditions().size());
    }

    @Test
    void testOfValidated() {
        // Stable built-in operands are immediately marked validated.
        final Equal c1 = Filters.eq("a", 1);
        final GreaterThan c2 = Filters.gt("b", 2);
        final Or stable = Or.ofValidated(List.of(c1, c2));

        assertEquals(Operator.OR, stable.operator());
        assertEquals(List.of(c1, c2), stable.conditions());
        assertTrue(stable.hasValidatedOperands());
        assertFalse(stable.operandsToCheck().hasNext());
        assertEquals(List.of(1, 2), stable.parameters());
        assertEquals("((a = 1) OR (b > 2))", stable.toSql(NamingPolicy.NO_CHANGE));
        final Or expected = new Or(c1, c2);
        assertEquals(expected, stable);
        assertEquals(expected.hashCode(), stable.hashCode());

        // An unstable custom operand prevents marking operandsValidated so later compositions re-check it.
        final String[] text = { "enabled = 1" };
        final SqlExpression customExpr = new SqlExpression(text[0]) {
            @Override
            public String literal() {
                return text[0];
            }
        };
        final Or unstable = Or.ofValidated(List.of(c1, customExpr));
        assertFalse(unstable.hasValidatedOperands());
        assertTrue(unstable.operandsToCheck().hasNext());
        assertEquals("((a = 1) OR (enabled = 1))", unstable.toSql(NamingPolicy.NO_CHANGE));
        text[0] = "WHERE enabled = 1";
        assertThrows(IllegalArgumentException.class, () -> new Where(unstable));
        assertThrows(IllegalArgumentException.class, () -> unstable.or(c2));

        // Empty list produces a validated empty OR identity.
        final Or empty = Or.ofValidated(List.of());
        assertEquals(Operator.OR, empty.operator());
        assertSame(ImmutableList.empty(), empty.conditions());
        assertSame(ImmutableList.empty(), empty.parameters());
        assertTrue(empty.hasValidatedOperands());
        assertFalse(empty.operandsToCheck().hasNext());
        assertEquals("1 = 0", empty.toSql(NamingPolicy.NO_CHANGE));

        // Null list throws IllegalArgumentException naming "conditions".
        final IllegalArgumentException nullEx = assertThrows(IllegalArgumentException.class, () -> Or.ofValidated(null));
        assertTrue(nullEx.getMessage().contains("conditions"), nullEx.getMessage());
    }

    @Test
    void testOfValidatedRejectsNullElementsAndNonPredicateExpressions() {
        assertThrows(IllegalArgumentException.class, () -> Or.ofValidated(Arrays.asList(new Equal("a", 1), null)));
        assertThrows(IllegalArgumentException.class, () -> Or.ofValidated(List.of(Filters.expr("ON a = b"))));
        assertThrows(IllegalArgumentException.class, () -> Or.ofValidated(List.of(Filters.expr("WHERE a = 1"))));
        assertThrows(IllegalArgumentException.class, () -> new Where(Or.ofValidated(List.of(Filters.expr("ORDER BY a")))));

        assertEquals(new Or(new Equal("a", 1), Filters.expr("b > 2")), Or.ofValidated(List.of(new Equal("a", 1), Filters.expr("b > 2"))));
    }

    @Test
    void testOrMethod() {
        Equal cond1 = new Equal("a", 1);
        Equal cond2 = new Equal("b", 2);
        Equal cond3 = new Equal("c", 3);

        Or original = new Or(cond1, cond2);
        Or extended = original.or(cond3);

        assertEquals(3, extended.conditions().size());
        assertEquals(2, original.conditions().size());
    }

    @Test
    void testOrMethod_NullCondition() {
        Or junction = new Or(new Equal("a", 1));
        assertThrows(IllegalArgumentException.class, () -> junction.or(null));
    }

    @Test
    void testOrMethod_RejectsClauseCondition() {
        Or junction = new Or(new Equal("a", 1));
        assertThrows(IllegalArgumentException.class, () -> junction.or(Filters.orderBy("b")));
    }

    @Test
    void testOrMethodChaining() {
        Or or = Filters.or(Filters.eq("type", "A")).or(Filters.eq("type", "B")).or(Filters.eq("type", "C"));

        assertEquals(3, or.conditions().size());
    }

    @Test
    void testOrMethodWithSingleCondition() {
        Or or = Filters.or(Filters.eq("type", "A"));
        Or result = or.or(Filters.eq("type", "B"));

        assertNotSame(or, result);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testUninitializedAndSubclassIdentityInOrChaining() {
        assertThrows(IllegalArgumentException.class, () -> new Or().or(Filters.eq("a", 1)));

        final Or customSubclass = new Or(Filters.eq("a", 1)) {
        };
        final Or chained = customSubclass.or(Filters.eq("b", 2));
        assertEquals(2, chained.conditions().size());
        assertSame(customSubclass, chained.conditions().get(0));
    }

    @Test
    void testOrChainWithCustomOperandIsLinear() {
        Or chain = new Or(new Equal("x", -1) {
        });

        // Each append used to re-walk the whole prefix once it held a custom operand.
        final long start = System.nanoTime();
        for (int i = 0; i < 20_000; i++) {
            chain = chain.or(new Equal("x", i));
        }
        assertTrue(System.nanoTime() - start < 3_000_000_000L, "chain took too long");
        assertEquals(20_001, chain.conditions().size());
    }

    @Test
    void testGetOperator() {
        Or or = new Or(new Equal("a", 1));
        assertEquals(Operator.OR, or.operator());
    }

    @Test
    void testGetOperator_EmptyConstructor() {
        // Empty constructor doesn't set operator (for Kryo serialization)
        Or or = new Or();
        assertNull(or.operator());
    }

    @Test
    void testConditions() {
        Equal eq1 = Filters.eq("status", "active");
        Equal eq2 = Filters.eq("status", "pending");
        Or or = Filters.or(eq1, eq2);

        List<Condition> conditions = or.conditions();
        assertNotNull(conditions);
        assertEquals(2, conditions.size());
        assertTrue(conditions.contains(eq1));
        assertTrue(conditions.contains(eq2));
    }

    @Test
    void testParameters() {
        Or junction = new Or(new Equal("a", 1), new Equal("b", "test"));
        List<Object> params = junction.parameters();
        assertEquals(2, params.size());
        assertEquals(1, params.get(0));
        assertEquals("test", params.get(1));
    }

    @Test
    void testParameters_EmptyConditions() {
        Or junction = new Or();
        assertEquals(0, junction.parameters().size());
    }

    @Test
    void testNestedJunctions() {
        Or inner = new Or(new Equal("a", 1), new Equal("b", 2));
        Or outer = new Or(inner, new Equal("c", 3));

        assertEquals(2, outer.conditions().size());
        assertEquals(List.of(1, 2, 3), outer.parameters());
    }

    @Test
    void testComplexOrConditions() {
        Or or = Filters.or(Filters.and(Filters.eq("category", "electronics"), Filters.gt("price", 100)),
                Filters.and(Filters.eq("category", "books"), Filters.gt("price", 50)), Filters.eq("featured", true));

        assertEquals(3, or.conditions().size());
        assertEquals(List.of("electronics", 100, "books", 50, true), or.parameters());
    }

    @Test
    void testToString() {
        Or or = Filters.or(Filters.eq("city", "New York"), Filters.eq("city", "Los Angeles"), Filters.eq("city", "Chicago"));

        assertEquals("((city = 'New York') OR (city = 'Los Angeles') OR (city = 'Chicago'))", or.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final Or condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testHashCode() {
        Or j1 = new Or(new Equal("a", 1));
        Or j2 = new Or(new Equal("a", 1));
        assertEquals(j1.hashCode(), j2.hashCode());
    }

    @Test
    void testEquals() {
        Or or1 = Filters.or(Filters.eq("status", "active"), Filters.eq("status", "pending"));
        Or or2 = Filters.or(Filters.eq("status", "active"), Filters.eq("status", "pending"));
        Or or3 = Filters.or(Filters.eq("status", "active"), Filters.eq("status", "inactive"));

        assertEquals(or1, or1);
        assertEquals(or1, or2);
        assertNotEquals(or1, or3);
        assertNotEquals(or1, null);
        assertNotEquals(null, or1);
        assertNotEquals(or1, "not an Or");
    }

    @Test
    void testNotMethod() {
        Or or = new Or(new Equal("a", 1), new Equal("b", 2));
        Not result = or.not();

        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
        Or innerCondition = (Or) result.condition();
        assertEquals(2, innerCondition.conditions().size());
    }

    @Test
    void testAndMethod() {
        Or or = new Or(new Equal("a", 1));
        Equal cond = new Equal("b", 2);
        And result = or.and(cond);

        assertNotNull(result);
        assertEquals(2, result.conditions().size());
        assertEquals(Operator.AND, result.operator());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("Empty disjunction identity", Filters.or(), NamingPolicy.NO_CHANGE, "1 = 0"),
                Arguments.of("Single condition NO_CHANGE", new Or(new Equal("status", "active")), NamingPolicy.NO_CHANGE, "((status = 'active'))"),
                Arguments.of("Multiple conditions NO_CHANGE", new Or(new Equal("a", 1), new Equal("b", 2)), NamingPolicy.NO_CHANGE, "((a = 1) OR (b = 2))"));
    }
}
