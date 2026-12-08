package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class NaturalJoinTest extends TestBase {

    @Test
    void testConditionOverloadsAreAbsent() {
        assertThrows(NoSuchMethodException.class, () -> NaturalJoin.class.getConstructor(String.class, Condition.class));
        assertThrows(NoSuchMethodException.class, () -> NaturalJoin.class.getConstructor(java.util.Collection.class, Condition.class));
        assertFalse(Arrays.stream(Filters.class.getMethods())
                .filter(method -> method.getName().equals("naturalJoin"))
                .map(Method::getParameterTypes)
                .anyMatch(types -> Arrays.asList(types).contains(Condition.class)));
        assertFalse(Arrays.stream(NaturalJoin.class.getConstructors())
                .map(Constructor::getParameterTypes)
                .anyMatch(types -> Arrays.asList(types).contains(Condition.class)));
    }

    @Test
    void testFactories() {
        assertEquals(new NaturalJoin("employees"), Filters.naturalJoin("employees"));
        assertEquals(new NaturalJoin(Arrays.asList("employees", "departments")), Filters.naturalJoin(Arrays.asList("employees", "departments")));
    }

    @Test
    void testMultipleEntities() {
        NaturalJoin join = new NaturalJoin(Arrays.asList("employees", "departments"));
        assertEquals(Arrays.asList("employees", "departments"), join.joinEntities());
        // Multiple entities render as a parenthesized CROSS JOIN tree (a standard joined-table operand).
        assertEquals("NATURAL JOIN (employees CROSS JOIN departments)", join.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testSingleEntity() {
        NaturalJoin join = new NaturalJoin("employees");
        assertEquals(Operator.NATURAL_JOIN, join.operator());
        assertEquals(Arrays.asList("employees"), join.joinEntities());
        assertNull(join.condition());
        assertTrue(join.parameters().isEmpty());
        assertEquals("NATURAL JOIN employees", join.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testUnterminatedBlockCommentInJoinEntityIsRejected() {
        // An open "/*" in the entity would comment out everything rendered after the join.
        assertEquals("joinEntity must not contain an unterminated block comment: t /* x",
                assertThrows(IllegalArgumentException.class, () -> new NaturalJoin("t /* x")).getMessage());
        assertEquals("joinEntity in joinEntities must not contain an unterminated block comment: t /* x",
                assertThrows(IllegalArgumentException.class, () -> new NaturalJoin(Arrays.asList("t /* x"))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> new NaturalJoin("t --/*"));
        assertEquals("NATURAL JOIN t /* x */", new NaturalJoin("t /* x */").toString());
    }

    // R21-1 / R21-3: a comment-only entity, or one carrying its own USING/ON, rendered an empty or contradictory NATURAL JOIN.
    @Test
    void testCommentOnlyOrConnectorCarryingEntityIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new NaturalJoin("/* t */"));
        assertThrows(IllegalArgumentException.class, () -> new NaturalJoin(String.valueOf((char) 0xA0)));
        assertThrows(IllegalArgumentException.class, () -> new NaturalJoin("orders o USING (id)"));
        assertThrows(IllegalArgumentException.class, () -> new NaturalJoin(Arrays.asList("a", "b ON a.id = b.id")));
    }
}
