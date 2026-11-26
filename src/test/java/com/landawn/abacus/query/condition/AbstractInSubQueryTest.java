package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class AbstractInSubQueryTest extends TestBase {

    @Test
    void testConstructor_AllowsStructuredWildcardProjectionWithUnknownArity() {
        SubQuery wildcard = new SubQuery("users", Arrays.asList("*"), null);
        InSubQuery condition = new InSubQuery(Arrays.asList("id", "name"), wildcard);

        assertEquals("(id, name) IN (SELECT * FROM users)", condition.toSql(NamingPolicy.NO_CHANGE));

        SubQuery qualifiedWildcard = new SubQuery("users u", Arrays.asList("u.*"), null);
        assertDoesNotThrow(() -> new InSubQuery(Arrays.asList("id", "name"), qualifiedWildcard));
    }

    @Test
    void testConstructor_RejectsBlankPropertyNames() {
        final SubQuery subQuery = Filters.subQuery("SELECT id FROM users");

        assertThrows(IllegalArgumentException.class, () -> new TestAbstractInSubQuery("   ", subQuery));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractInSubQuery(Arrays.asList("id", "   "), subQuery));
    }

    @Test
    void testConstructor_RejectsSubQueryArityMismatch() {
        final SubQuery subQuery = Filters.subQuery("pairs", Arrays.asList("left_id"), Filters.eq("status", "ACTIVE"));

        assertThrows(IllegalArgumentException.class, () -> new TestAbstractInSubQuery(Arrays.asList("leftId", "rightId"), subQuery));
    }

    @Test
    void testConstructorValidatesDefensivePropertySnapshotIsNonEmpty() {
        assertThrows(IllegalArgumentException.class,
                () -> new TestAbstractInSubQuery(new NominallyNonEmptyCollection<>(), Filters.subQuery("SELECT id FROM users")));
    }

    @Test
    void testDefaultConstructor_EmptyState() {
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery();

        assertEquals(null, condition.propName());
        assertTrue(condition.propNames().isEmpty());
        assertTrue(condition.parameters().isEmpty());
    }

    @Test
    void testDefaultConstructorToString() {
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery();

        final String sql = condition.toSql(NamingPolicy.NO_CHANGE);

        assertNotNull(sql);
    }

    @Test
    void testEquals() {
        final TestAbstractInSubQuery left = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE")));
        final TestAbstractInSubQuery right = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE")));

        assertEquals(left, right);
    }

    @Test
    void testEquals_DifferentSubQuery() {
        final TestAbstractInSubQuery left = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE")));
        final TestAbstractInSubQuery right = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "INACTIVE")));

        assertNotEquals(left, right);
    }

    @Test
    void testGetPropNames() {
        final SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Filters.eq("active", true));
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery("user_id", subQuery);

        assertEquals("user_id", condition.propName());
        assertEquals(Arrays.asList("user_id"), condition.propNames().stream().toList());
    }

    @Test
    void testGetPropNames_MultipleProperties() {
        final SubQuery subQuery = Filters.subQuery("pairs", Arrays.asList("left_id", "right_id"), Filters.eq("active", true));
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery(Arrays.asList("leftId", "rightId"), subQuery);

        assertEquals("leftId", condition.propName());
        assertEquals(Arrays.asList("leftId", "rightId"), condition.propNames().stream().toList());
    }

    @Test
    void testGetPropNames_Unmodifiable() {
        final SubQuery subQuery = Filters.subQuery("pairs", Arrays.asList("left_id", "right_id"), Filters.eq("active", true));
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery(Arrays.asList("leftId", "rightId"), subQuery);

        assertThrows(UnsupportedOperationException.class, () -> condition.propNames().add("tenantId"));
    }

    @Test
    void testGetSubQuery() {
        final SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Filters.eq("active", true));
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery("user_id", subQuery);

        assertEquals(subQuery, condition.subQuery());
    }

    @Test
    void testHashCode() {
        final SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE"));
        final TestAbstractInSubQuery left = new TestAbstractInSubQuery("user_id", subQuery);
        final TestAbstractInSubQuery right = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE")));

        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testHashCode_DifferentSubQuery() {
        final TestAbstractInSubQuery left = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE")));
        final TestAbstractInSubQuery right = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "INACTIVE")));

        assertNotEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testParameters() {
        final SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE"));
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery("user_id", subQuery);

        assertEquals(Arrays.asList("ACTIVE"), condition.parameters());
    }

    @Test
    void testParametersArrayCopyIsNotSharedAcrossCalls() {
        // AbstractInSubQuery.parameters() is not memoized: each call must hand out the subquery's fresh defensive copy.
        final SubQuery subQuery = new SubQuery("users", Arrays.asList("id"), Filters.eq("payload", new byte[] { 1 }));
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery("id", subQuery);

        final byte[] first = (byte[]) condition.parameters().get(0);
        first[0] = 9;

        assertTrue(Arrays.equals(new byte[] { 1 }, (byte[]) condition.parameters().get(0)));
        assertEquals("id IN (SELECT id FROM users WHERE payload = '[1]')", condition.toString());
    }

    @Test
    void testRejectsUnsupportedOperator() {
        SubQuery one = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractInSubQuery("id", Operator.EQUAL, one));
        assertThrows(IllegalArgumentException.class,
                () -> new TestAbstractInSubQuery(Arrays.asList("a", "b"), Operator.EQUAL, Filters.subQuery("SELECT a, b FROM t")));
        // A null operator is an IllegalArgumentException (previously threw NullPointerException).
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractInSubQuery("id", null, one));
        assertThrows(IllegalArgumentException.class,
                () -> new TestAbstractInSubQuery(Arrays.asList("a", "b"), (Operator) null, Filters.subQuery("SELECT a, b FROM t")));
    }

    @Test
    void testSubQueryConditionSnapshotsMutableArrayValue() {
        // The nested Binary snapshots its array value at construction, so mutating the caller's array
        // afterwards must not change the rendered SQL, the hash, or equality with the {1} variant.
        final byte[] value = { 1 };
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("payload", value)));

        final int hashBeforeMutation = condition.hashCode();
        value[0] = 2;

        assertEquals("user_id IN (SELECT id FROM users WHERE payload = '[1]')", condition.toSql(NamingPolicy.NO_CHANGE));
        assertEquals(hashBeforeMutation, condition.hashCode());

        final TestAbstractInSubQuery equalToSnapshot = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("payload", new byte[] { 1 })));
        assertEquals(condition, equalToSnapshot);
        assertEquals(condition.hashCode(), equalToSnapshot.hashCode());

        final TestAbstractInSubQuery mutatedVariant = new TestAbstractInSubQuery("user_id",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("payload", new byte[] { 2 })));
        assertNotEquals(condition, mutatedVariant);
    }

    // Verifies both single-column and multi-column SQL rendering.
    @Test
    void testToString() {
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery("userId",
                Filters.subQuery("users", Arrays.asList("id"), Filters.eq("status", "ACTIVE")));

        final String sql = condition.toSql(NamingPolicy.SNAKE_CASE);

        assertTrue(sql.contains("user_id"));
        assertTrue(sql.contains("IN"));
        assertTrue(sql.contains("SELECT"));
    }

    @Test
    void testToString_MultipleProperties() {
        final TestAbstractInSubQuery condition = new TestAbstractInSubQuery(Arrays.asList("leftId", "rightId"),
                Filters.subQuery("pairs", Arrays.asList("left_id", "right_id"), Filters.eq("status", "ACTIVE")));

        final String sql = condition.toSql(NamingPolicy.SNAKE_CASE);

        assertTrue(sql.contains("(left_id, right_id)"));
        assertTrue(sql.contains("IN"));
    }

    @Test
    void testValidateSubQuerySelectArity_NullProjectionNameDoesNotNpe() {
        // A projection containing null is not a wildcard; arity is still checked without NPE.
        final SubQuery withNullProp = new SubQuery("SELECT 1") {
            @Override
            public com.landawn.abacus.util.ImmutableList<String> selectPropNames() {
                final java.util.List<String> props = new java.util.ArrayList<>();
                props.add(null);
                props.add("id");
                return com.landawn.abacus.util.ImmutableList.wrap(props);
            }
        };

        assertDoesNotThrow(() -> AbstractCondition.validateSubQuerySelectArity(2, withNullProp));
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateSubQuerySelectArity(1, withNullProp));
    }

    @Nested
    class UncoveredPaths {
        @Test
        void testHashCollapsesAZeroSumToOne() {
            final String propName = "deptId";
            final InSubQuery shell = new InSubQuery(propName, new SubQuery("SELECT id FROM t"));
            int outer = 17;
            outer = (outer * 31) + shell.propNames().hashCode();
            outer = (outer * 31) + shell.operator().hashCode();
            final int neededSubQuery = -(outer * 31);
            assertNotEquals(0, neededSubQuery);

            final String sql = "SELECT id FROM t WHERE id = ?";
            int subPrefix = 17;
            subPrefix = (subPrefix * 31) + sql.hashCode();
            subPrefix = (subPrefix * 31) + "".hashCode();
            subPrefix = (subPrefix * 31) + 0;
            subPrefix = (subPrefix * 31) + 0;
            subPrefix = (subPrefix * 31) + 0;
            final int binding = (neededSubQuery - (subPrefix * 31)) - 31;
            final SubQuery subQuery = new SubQuery(sql, List.of(binding));

            assertEquals(neededSubQuery, subQuery.hashCode());
            assertEquals(1, new InSubQuery(propName, subQuery).hashCode());
        }

        @Test
        void testNullNamingPolicyMatchesNoChange() {
            final InSubQuery condition = new InSubQuery("deptId", new SubQuery("SELECT id FROM departments"));

            assertEquals(condition.toSql(NamingPolicy.NO_CHANGE), condition.toSql(null));
        }

        @Test
        void testAppendParametersToDelegatesToSubQuery() {
            final SubQuery structured = Filters.subQuery("users", List.of("id"), Filters.and(Filters.eq("status", "ACTIVE"), Filters.gt("age", 18)));
            final InSubQuery inStructured = new InSubQuery("userId", structured);

            final List<Object> out = new java.util.ArrayList<>();
            inStructured.appendParametersTo(out);
            assertEquals(List.of("ACTIVE", 18), out);

            // Nested inside And so AbstractCondition.appendParametersOf routes through AbstractInSubQuery.appendParametersTo.
            assertEquals(List.of("A", "ACTIVE", 18, "B"), Filters.and(Filters.eq("x", "A"), inStructured, Filters.eq("y", "B")).parameters());

            // Raw subquery with mutable array binding hands out fresh defensive copies through appendParametersTo.
            final InSubQuery inRawArray = new InSubQuery("id", new SubQuery("SELECT id FROM t WHERE bin = ?", List.of(new byte[] { 1, 2 })));
            final List<Object> firstOut = new java.util.ArrayList<>();
            inRawArray.appendParametersTo(firstOut);
            ((byte[]) firstOut.get(0))[0] = 9;

            final List<Object> secondOut = new java.util.ArrayList<>();
            inRawArray.appendParametersTo(secondOut);
            assertTrue(Arrays.equals(new byte[] { 1, 2 }, (byte[]) secondOut.get(0)));

            // Uninitialized default-constructed instance appends nothing.
            final List<Object> emptyOut = new java.util.ArrayList<>();
            new TestAbstractInSubQuery().appendParametersTo(emptyOut);
            assertTrue(emptyOut.isEmpty());
        }
    }

    private static final class NominallyNonEmptyCollection<E> extends AbstractCollection<E> {
        @Override
        public Iterator<E> iterator() {
            return Collections.emptyIterator();
        }

        @Override
        public int size() {
            return 1;
        }
    }

    private static final class TestAbstractInSubQuery extends AbstractInSubQuery {
        TestAbstractInSubQuery() {
            super();
        }

        TestAbstractInSubQuery(final String propName, final SubQuery subQuery) {
            super(propName, Operator.IN, subQuery);
        }

        TestAbstractInSubQuery(final Collection<String> propNames, final SubQuery subQuery) {
            super(propNames, Operator.IN, subQuery);
        }

        TestAbstractInSubQuery(final String propName, final Operator operator, final SubQuery subQuery) {
            super(propName, operator, subQuery);
        }

        TestAbstractInSubQuery(final Collection<String> propNames, final Operator operator, final SubQuery subQuery) {
            super(propNames, operator, subQuery);
        }
    }
}
