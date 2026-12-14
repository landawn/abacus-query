package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class ComposableCellTest extends TestBase {

    @Test
    void testConstructor_NullOperatorThrowsIllegalArgumentException() {
        // A null operator is an IllegalArgumentException (previously threw NullPointerException).
        assertThrows(IllegalArgumentException.class, () -> new TestComposableCell(null, Filters.eq("status", "ACTIVE")));
    }

    @Test
    void testDefaultConstructor_EmptyState() {
        final EmptyComposableCell left = new EmptyComposableCell();
        final EmptyComposableCell right = new EmptyComposableCell();

        assertTrue(left.condition() == null);
        assertTrue(left.parameters().isEmpty());
        assertEquals(left, right);
        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testDefaultConstructorToString_NullOperator() {
        // A ComposableCell created via the package-private default constructor has a
        // null operator (mirrors Kryo deserialization of partially-populated state).
        // Calling toString() must not NPE.
        final EmptyComposableCell cell = new EmptyComposableCell();

        final String result = cell.toSql(NamingPolicy.NO_CHANGE);
        assertNotNull(result);
        // The operator should render as the literal "null" placeholder.
        assertTrue(result.contains("null"));

        // Also verify the no-arg toString() variant and a null NamingPolicy both work.
        assertNotNull(cell.toString());
        assertNotNull(cell.toSql(null));
    }

    @Test
    void testEquals() {
        final TestComposableCell left = new TestComposableCell(Operator.NOT, Filters.eq("status", "ACTIVE"));
        final TestComposableCell right = new TestComposableCell(Operator.NOT, Filters.eq("status", "ACTIVE"));

        assertEquals(left, right);
    }

    @Test
    void testEquals_DifferentCondition() {
        final TestComposableCell left = new TestComposableCell(Operator.NOT, Filters.eq("status", "ACTIVE"));
        final TestComposableCell right = new TestComposableCell(Operator.NOT, Filters.eq("status", "INACTIVE"));

        assertNotEquals(left, right);
    }

    @Test
    void testGetCondition() {
        final Equal wrapped = Filters.eq("status", "ACTIVE");
        final TestComposableCell cell = new TestComposableCell(Operator.NOT, wrapped);

        assertEquals(wrapped, cell.condition());
    }

    @Test
    void testHashCode() {
        final TestComposableCell left = new TestComposableCell(Operator.NOT, Filters.eq("status", "ACTIVE"));
        final TestComposableCell right = new TestComposableCell(Operator.NOT, Filters.eq("status", "ACTIVE"));

        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testHashCode_DifferentCondition() {
        final TestComposableCell left = new TestComposableCell(Operator.NOT, Filters.eq("status", "ACTIVE"));
        final TestComposableCell right = new TestComposableCell(Operator.NOT, Filters.eq("status", "INACTIVE"));

        assertNotEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testHashCodeTracksMutableValueInWrappedCondition() {
        // The wrapped Binary snapshots the array at construction, so external mutation must not leak into
        // the cell's rendering, equality, or hash code.
        final byte[] value = { 1 };
        final TestComposableCell condition = new TestComposableCell(Operator.NOT, new Binary("payload", Operator.EQUAL, value));

        final int originalHash = condition.hashCode();
        value[0] = 2;

        assertEquals("NOT (payload = '[1]')", condition.toString());

        final TestComposableCell equalToSnapshot = new TestComposableCell(Operator.NOT, new Binary("payload", Operator.EQUAL, new byte[] { 1 }));
        assertEquals(equalToSnapshot, condition);
        assertEquals(equalToSnapshot.hashCode(), condition.hashCode());
        assertEquals(originalHash, condition.hashCode());

        final TestComposableCell builtFromMutatedValue = new TestComposableCell(Operator.NOT, new Binary("payload", Operator.EQUAL, new byte[] { 2 }));
        assertNotEquals(builtFromMutatedValue, condition);
    }

    @Test
    void testParameters() {
        final TestComposableCell cell = new TestComposableCell(Operator.NOT, Filters.between("age", 18, 65));

        assertEquals(Arrays.asList(18, 65), cell.parameters());
    }

    @Test
    void testParametersArrayCopyIsNotSharedAcrossCalls() {
        // ComposableCell.parameters() is not memoized: each call must hand out the wrapped condition's fresh defensive copy.
        final TestComposableCell cell = new TestComposableCell(Operator.NOT, Filters.eq("payload", new byte[] { 1 }));

        final byte[] first = (byte[]) cell.parameters().get(0);
        first[0] = 9;

        assertTrue(Arrays.equals(new byte[] { 1 }, (byte[]) cell.parameters().get(0)));
        assertEquals("NOT (payload = '[1]')", cell.toString());
    }

    @Test
    void testQuantifiedConstructorsReadTheSubQueryOperatorOnce() {
        final SubQuery query = new SubQuery("SELECT id FROM users") {
            private int reads;

            @Override
            public Operator operator() {
                return ++reads <= 3 ? super.operator() : null;
            }
        };
        assertEquals(query, new All(query).subQuery());
        assertEquals(query, new Any(query).subQuery());
        assertEquals(query, new Some(query).subQuery());
    }

    @Test
    void testQuantifiedOperatorRequiresSubQuery() {
        // A quantified operator (ANY/ALL/SOME) must wrap a SubQuery; any other condition is rejected.
        assertThrows(IllegalArgumentException.class, () -> new TestComposableCell(Operator.ANY, Filters.eq("a", 1)));
    }

    @Test
    void testSubQueryAccessorsPreserveUninitializedState() {
        assertNull(new All().subQuery());
        assertNull(new Any().subQuery());
        assertNull(new Some().subQuery());
        assertNull(new Exists().subQuery());
        assertNull(new NotExists().subQuery());
    }

    @Test
    void testSubQueryAccessorsRejectNonSubQueryReplacements() {
        final SubQuery query = new SubQuery("SELECT id FROM t");
        final Any any = new Any(query) {
            @Override
            public Condition condition() {
                return Filters.eq("id", 1);
            }
        };
        final Exists exists = new Exists(query) {
            @Override
            public Condition condition() {
                return Filters.eq("id", 2);
            }
        };
        assertThrows(IllegalArgumentException.class, any::subQuery);
        assertThrows(IllegalArgumentException.class, exists::subQuery);
    }

    @Test
    void testToString() {
        final TestComposableCell cell = new TestComposableCell(Operator.NOT, Filters.eq("userName", "ACTIVE"));

        final String sql = cell.toSql(NamingPolicy.SNAKE_CASE);

        assertTrue(sql.contains("NOT"));
        assertTrue(sql.contains("user_name"));
    }

    @Nested
    class UncoveredPaths {
        @Test
        void testHashCollapsesAZeroSumToOne() {
            int prefix = 17;
            prefix = (prefix * 31) + Operator.NOT.hashCode();
            final int needed = -(prefix * 31);
            assertNotEquals(0, needed);

            final Equal equal = equalWithHash(needed);
            assertEquals(needed, equal.hashCode());
            assertEquals(1, new Not(equal).hashCode());
        }

        private static Equal equalWithHash(final int target) {
            final String propName = "age";
            int prefix = 17;
            prefix = (prefix * 31) + propName.hashCode();
            prefix = (prefix * 31) + Operator.EQUAL.hashCode();
            return new Equal(propName, target - (prefix * 31));
        }
    }

    // R22-X: an anonymous subclass has an empty simple name; the composition error message must still name its type.
    @Test
    public void testCompositionErrorNamesAnAnonymousConditionType() {
        final ComposableCell anonymous = new ComposableCell(Operator.NOT, new Where(Filters.eq("a", 1))) {
        };
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> anonymous.and(Filters.eq("b", 2)));
        assertTrue(e.getMessage().startsWith("Condition " + anonymous.getClass().getName() + " with operator 'NOT'"), e.getMessage());
    }

    private static final class TestComposableCell extends ComposableCell {
        TestComposableCell(final Operator operator, final Condition condition) {
            super(operator, condition);
        }
    }

    private static final class EmptyComposableCell extends ComposableCell {
        EmptyComposableCell() {
            super();
        }
    }
}
