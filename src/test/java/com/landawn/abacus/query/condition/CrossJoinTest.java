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

public class CrossJoinTest extends TestBase {

    @Test
    void testConditionOverloadsAreAbsent() {
        assertThrows(NoSuchMethodException.class, () -> CrossJoin.class.getConstructor(String.class, Condition.class));
        assertThrows(NoSuchMethodException.class, () -> CrossJoin.class.getConstructor(java.util.Collection.class, Condition.class));
        assertFalse(Arrays.stream(Filters.class.getMethods())
                .filter(method -> method.getName().equals("crossJoin"))
                .map(Method::getParameterTypes)
                .anyMatch(types -> Arrays.asList(types).contains(Condition.class)));
        assertFalse(Arrays.stream(CrossJoin.class.getConstructors())
                .map(Constructor::getParameterTypes)
                .anyMatch(types -> Arrays.asList(types).contains(Condition.class)));
    }

    @Test
    void testFactories() {
        assertEquals(new CrossJoin("colors"), Filters.crossJoin("colors"));
        assertEquals(new CrossJoin(Arrays.asList("sizes", "colors")), Filters.crossJoin(Arrays.asList("sizes", "colors")));
    }

    @Test
    void testMultipleEntities() {
        CrossJoin join = new CrossJoin(Arrays.asList("sizes", "colors"));
        assertEquals(Arrays.asList("sizes", "colors"), join.joinEntities());
        // Multiple entities render as a parenthesized CROSS JOIN tree (a standard joined-table operand).
        assertEquals("CROSS JOIN (sizes CROSS JOIN colors)", join.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("CROSS JOIN (sizes CROSS JOIN colors CROSS JOIN styles)",
                new CrossJoin(Arrays.asList("sizes", "colors", "styles")).toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testSingleEntity() {
        CrossJoin join = new CrossJoin("colors");
        assertEquals(Operator.CROSS_JOIN, join.operator());
        assertEquals(Arrays.asList("colors"), join.joinEntities());
        assertNull(join.condition());
        assertTrue(join.parameters().isEmpty());
        assertEquals("CROSS JOIN colors", join.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testUnterminatedBlockCommentInJoinEntityIsRejected() {
        // An open "/*" in the entity would comment out everything rendered after the join; MySQL also reads "t --/*" that way.
        assertEquals("joinEntity must not contain an unterminated block comment: t --/*",
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t --/*")).getMessage());
        assertEquals("joinEntity in joinEntities must not contain an unterminated block comment: t /* x",
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(Arrays.asList("a", "t /* x"))).getMessage());
        assertEquals("CROSS JOIN t /* x */", new CrossJoin("t /* x */").toString());
    }

    // R21-1: NBSP-only, control-only and comment-only entities rendered "CROSS JOIN <NBSP>" or "CROSS JOIN -- comment".
    @Test
    void testNonAsciiBlankOrCommentOnlyEntityIsRejected() {
        final String nbsp = String.valueOf((char) 0xA0);

        assertEquals("joinEntity must not be null, empty, or blank", assertThrows(IllegalArgumentException.class, () -> new CrossJoin(nbsp)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin(String.valueOf((char) 0x01)));
        assertEquals("joinEntity must not consist only of SQL comments: -- comment",
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin("-- comment")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("/* x */ "));
        assertEquals("joinEntity in joinEntities must not be null, empty, or blank",
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(Arrays.asList("a", nbsp))).getMessage());
        assertEquals("joinEntity in joinEntities must not consist only of SQL comments: /* x */",
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(Arrays.asList("a", "/* x */"))).getMessage());
    }

    // R21-3: an entity carrying its own ON/USING contradicted CROSS JOIN, which takes no join condition.
    @Test
    void testEntityWithTopLevelConnectorIsRejected() {
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new CrossJoin("orders o ON a = b"));
        assertTrue(ex.getMessage().startsWith("joinEntity must not contain a top-level ON or USING connector"), ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("orders o using (id)"));
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("orders o -- c\n ON a = b"));
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin(Arrays.asList("a", "b ON(a.id=b.id)")));

        // Parenthesized, quoted, commented or merely similar text is not a connector.
        assertEquals("CROSS JOIN (SELECT a.id FROM a JOIN b ON a.id = b.id) t", new CrossJoin("(SELECT a.id FROM a JOIN b ON a.id = b.id) t").toString());
        assertEquals("CROSS JOIN \"ON\" o", new CrossJoin("\"ON\" o").toString());
        assertEquals("CROSS JOIN orders /* ON a = b */", new CrossJoin("orders /* ON a = b */").toString());
        assertEquals("CROSS JOIN only_orders on_time", new CrossJoin("only_orders on_time").toString());
        assertEquals(Arrays.asList("[a]] ON 1 = 1]"), new CrossJoin("[a]] ON 1 = 1]").joinEntities());
    }
}
