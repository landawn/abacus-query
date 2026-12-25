package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;

public class NotInTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testConstructor_BlankPropName() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn("   ", Arrays.asList("active")));
        }

        @Test
        void testConstructor_DefensiveCopy() {
            List<String> values = Arrays.asList("A", "B", "C");
            NotIn condition = new NotIn("status", values);

            assertNotSame(values, condition.values());
        }

        @Test
        void testConstructor_EmptyValues() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn("status", Arrays.asList()));
        }

        @Test
        void testConstructor_NullValues() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn("status", null));
        }

        @Test
        void testConstructor_RejectsNullMember() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn("status", Arrays.asList("deleted", null)));
        }

        @Test
        void testConstructor_Set() {
            Set<Integer> excludedDepts = new HashSet<>(Arrays.asList(10, 20, 30));
            NotIn condition = new NotIn("department_id", excludedDepts);

            assertEquals("department_id", condition.propName());
            assertEquals(3, condition.values().size());
        }

        @Test
        void testConstructor_SingleValue() {
            NotIn condition = new NotIn("type", Arrays.asList("test"));

            assertEquals("type", condition.propName());
            assertEquals(1, condition.values().size());
        }

        @Test
        void testConstructor_ValidList() {
            List<String> values = Arrays.asList("deleted", "archived", "suspended");
            NotIn condition = new NotIn("status", values);

            assertEquals("status", condition.propName());
            assertEquals(3, condition.values().size());
            assertEquals(Operator.NOT_IN, condition.operator());
        }

        @Test
        void testConstructors_RejectQuantifiedConditionValues() {
            final SubQuery subQuery = Filters.subQuery("SELECT id FROM users");

            assertThrows(IllegalArgumentException.class, () -> new NotIn("id", Arrays.asList(new All(subQuery))));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("id", Arrays.asList(1, new Any(subQuery))));
            assertThrows(IllegalArgumentException.class, () -> new NotIn(Arrays.asList("id", "tenant"), Arrays.asList(Arrays.asList(1, new Some(subQuery)))));
        }

        @Test
        void testConstructors_RejectStructuralConditionValues() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn("id", Arrays.asList(new Where(Filters.eq("active", true)))));
            assertThrows(IllegalArgumentException.class,
                    () -> new NotIn(Arrays.asList("id", "tenant"), Arrays.asList(Arrays.asList(1, new On("a.tenant", "b.tenant")))));
        }

        @Test
        void testFactoryWithEmptyCollection() {
            List<String> emptyList = new ArrayList<>();

            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("status", emptyList));
        }

        @Test
        void testFactoryWithList() {
            List<String> values = Arrays.asList("deleted", "archived", "inactive");
            NotIn notIn = Filters.notIn("status", values);

            assertNotNull(notIn);
            assertEquals("status", notIn.propName());
            assertEquals(values, notIn.values());
            assertEquals(Operator.NOT_IN, notIn.operator());
        }

        @Test
        void testFactoryWithNullCollection() {
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("status", (List<String>) null));
        }

        @Test
        void testFactoryWithSet() {
            Set<Integer> values = new HashSet<>(Arrays.asList(1, 2, 3, 4, 5));
            NotIn notIn = Filters.notIn("userId", values);

            assertEquals("userId", notIn.propName());
            assertEquals(5, notIn.values().size());
            assertTrue(notIn.values().containsAll(values));
        }

        @Test
        void testFactoryWithMixedTypes() {
            List<Object> values = Arrays.asList(1, "two", 3.0, true);
            NotIn notIn = Filters.notIn("mixedField", values);

            assertEquals(4, notIn.values().size());
            assertTrue(notIn.values().contains(1));
            assertTrue(notIn.values().contains("two"));
            assertTrue(notIn.values().contains(3.0));
            assertTrue(notIn.values().contains(true));
        }

        @Test
        void testPlainScalarListConstructorValidationAndSnapshot() {
            final List<Object> callerList = new ArrayList<>(List.of("deleted", "archived"));
            final NotIn notIn = new NotIn("userId", callerList);

            // Mutating the caller's list afterwards must not affect the constructed NotIn condition.
            callerList.set(0, "mutated");
            callerList.clear();

            assertEquals("userId", notIn.propName());
            assertEquals(List.of("userId"), notIn.propNames());
            assertEquals(Operator.NOT_IN, notIn.operator());
            assertFalse(notIn.usesRowValueConstructor());
            assertEquals(List.of("deleted", "archived"), notIn.values());
            assertSame(notIn.values(), notIn.parameters());
            assertSame(notIn.parameters(), notIn.parameters());
            assertEquals("userId NOT IN ('deleted', 'archived')", notIn.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("user_id NOT IN ('deleted', 'archived')", notIn.toSql(NamingPolicy.SNAKE_CASE));

            final NotIn equivalent = new NotIn("userId", List.of("deleted", "archived"));
            assertEquals(equivalent, notIn);
            assertEquals(equivalent.hashCode(), notIn.hashCode());

            assertThrows(IllegalArgumentException.class, () -> new NotIn("userId", Arrays.asList(1, null)));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("userId", List.of(Filters.eq("x", 1))));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("userId", (Collection<?>) null));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("userId", List.of()));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("userId", Collections.emptyList()));
            assertThrows(IllegalArgumentException.class, () -> new NotIn((String) null, List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("   ", List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("/* c */", List.of(1)));
        }

        @Test
        void testLargeValueSet() {
            List<Integer> values = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                values.add(i);
            }

            NotIn notIn = Filters.notIn("id", values);

            assertEquals(1000, notIn.values().size());
            assertEquals(1000, notIn.parameters().size());
        }
    }

    @Nested
    class RowValues {
        @Test
        void testMultiColumn_RejectsTupleSizeMismatch() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1))));
        }

        @Test
        void testMultiColumn_RejectsUnsupportedRowType() {
            assertThrows(IllegalArgumentException.class, () -> new NotIn(Arrays.asList("a", "b"), Arrays.asList(42)));
        }

        @Test
        void testRowValuePrimitiveArrayRows() {
            final NotIn longs = new NotIn(List.of("a", "b"), List.of(new long[] { 1L, 2L }, new long[] { 3L, 4L }));
            assertEquals("(a, b) NOT IN ((1, 2), (3, 4))", longs.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1L, 2L, 3L, 4L), longs.parameters());
            assertThrows(IllegalArgumentException.class, () -> new NotIn(List.of("a", "b"), List.of(new long[] { 1L })));
            assertThrows(IllegalArgumentException.class, () -> new NotIn(List.of("a", "b"), List.of(new long[0])));
        }

        @Test
        void testMultiColumn_FromMapAndBeanRows() {
            Map<String, Object> mapRow = N.asMap("firstName", "John", "lastName", "Doe");
            Account beanRow = new Account().setFirstName("Jane").setLastName("Roe");

            NotIn condition = new NotIn(Arrays.asList("firstName", "lastName"), Arrays.asList(mapRow, beanRow));

            assertEquals("(first_name, last_name) NOT IN (('John', 'Doe'), ('Jane', 'Roe'))", condition.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(Arrays.asList("John", "Doe", "Jane", "Roe"), condition.parameters());
        }

        @Test
        void testMultiColumn_ToStringAndParameters() {
            NotIn condition = new NotIn(Arrays.asList("first_name", "last_name"), Arrays.asList(Arrays.asList("John", "Doe"), Arrays.asList("Jane", "Roe")));

            assertEquals("(first_name, last_name) NOT IN (('John', 'Doe'), ('Jane', 'Roe'))", condition.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(Arrays.asList("John", "Doe", "Jane", "Roe"), condition.parameters());
            assertEquals(Arrays.asList("first_name", "last_name"), new ArrayList<>(condition.propNames()));
            assertEquals(Operator.NOT_IN, condition.operator());
        }

        @Test
        void testRowValueConstructor_AllowsSinglePropName() {
            NotIn condition = new NotIn(Arrays.asList("a"), Arrays.asList(Arrays.asList(1), Arrays.asList(2)));

            assertEquals(Arrays.asList("a"), new ArrayList<>(condition.propNames()));
            assertEquals("a", condition.propName());
            assertEquals(Arrays.asList(Arrays.asList(1), Arrays.asList(2)), condition.values());
            assertEquals(Arrays.asList(1, 2), condition.parameters());
            assertEquals("(a) NOT IN ((1), (2))", condition.toSql(NamingPolicy.NO_CHANGE));

            NotIn scalar = new NotIn("a", Arrays.asList(1, 2));
            assertNotEquals(scalar, condition);
            assertNotEquals(scalar.hashCode(), condition.hashCode());
        }

        @Test
        void testMultiColumnNotInWithHeterogeneousBeanRows() {
            final List<Object> rows = List.of(new AlphaBean(1, "X"), new BetaBean(2, "Y"), new AlphaBean(3, "Z"), new GammaBean(4, "W"));

            final NotIn notIn = new NotIn(List.of("id", "code"), rows);

            assertTrue(notIn.usesRowValueConstructor());
            assertEquals(List.of("id", "code"), notIn.propNames());
            assertEquals(List.of(List.of(1, "X"), List.of(2, "Y"), List.of(3, "Z"), List.of(4, "W")), notIn.values());
            assertEquals(List.of(1, "X", 2, "Y", 3, "Z", 4, "W"), notIn.parameters());
            assertEquals("(id, code) NOT IN ((1, 'X'), (2, 'Y'), (3, 'Z'), (4, 'W'))", notIn.toSql(NamingPolicy.NO_CHANGE));
        }
    }

    @Nested
    class Accessors {
        @Test
        void testGetPropName() {
            NotIn condition = new NotIn("status", Arrays.asList("inactive"));
            assertEquals("status", condition.propName());
        }

        @Test
        void testGetValues() {
            List<Integer> values = Arrays.asList(1, 2, 3);
            NotIn condition = new NotIn("id", values);

            List<?> result = condition.values();
            assertNotNull(result);
            assertEquals(3, result.size());
        }
    }

    @Nested
    class Parameters {
        @Test
        void testParameters() {
            List<String> values = Arrays.asList("deleted", "archived");
            NotIn condition = new NotIn("status", values);

            List<Object> params = condition.parameters();
            assertEquals(2, params.size());
            assertEquals("deleted", params.get(0));
            assertEquals("archived", params.get(1));
        }

        // Positional rejection messages are unchanged and an all-scalar NOT IN
        // list exposes its membership values as the memoized, unmodifiable parameter list.
        @Test
        void testPositionalRejectionMessagesAndScalarParameterReuse() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new NotIn("id", Arrays.asList(1, null)));
            assertEquals("values must not contain null elements; null found at index 1", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new NotIn("id", Arrays.asList(Filters.eq("a", 1), 2)));
            assertTrue(ex.getMessage().startsWith("values[0] must be a literal value, SqlExpression, or scalar SubQuery, not"), ex.getMessage());

            final NotIn condition = new NotIn("id", Arrays.asList(1, 2, 3));
            assertEquals(Arrays.asList(1, 2, 3), condition.parameters());
            assertEquals(condition.values(), condition.parameters());
            assertSame(condition.parameters(), condition.parameters());
            assertThrows(UnsupportedOperationException.class, () -> condition.parameters().add(4));
            assertEquals("id NOT IN (1, 2, 3)", condition.toString());
        }
    }

    @Nested
    class Rendering {
        @Test
        void testToString() {
            List<String> values = Arrays.asList("A", "B", "C");
            NotIn notIn = Filters.notIn("category", values);

            assertEquals("category NOT IN ('A', 'B', 'C')", notIn.toString());
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("toSqlCases")
        void testToSql(final String description, final NotIn condition, final NamingPolicy namingPolicy, final String expectedSql) {
            assertEquals(expectedSql, condition.toSql(namingPolicy));
        }

        static Stream<Arguments> toSqlCases() {
            return Stream.of(
                    Arguments.of("Strings NO_CHANGE", new NotIn("status", Arrays.asList("deleted", "archived")), NamingPolicy.NO_CHANGE,
                            "status NOT IN ('deleted', 'archived')"),
                    Arguments.of("CamelCase SNAKE_CASE", new NotIn("orderStatus", Arrays.asList("deleted")), NamingPolicy.SNAKE_CASE,
                            "order_status NOT IN ('deleted')"),
                    Arguments.of("SCREAMING_SNAKE_CASE via factory", Filters.notIn("user_status", Arrays.asList("active", "pending")),
                            NamingPolicy.SCREAMING_SNAKE_CASE, "USER_STATUS NOT IN ('active', 'pending')"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("commonExclusionCases")
        void testCommonExclusionFilters(final String description, final String propName, final Collection<?> values, final int expectedSize) {
            NotIn condition = new NotIn(propName, values);

            assertEquals(expectedSize, condition.parameters().size());
            String sql = condition.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(sql.contains(propName));
            assertTrue(sql.contains("NOT IN"));
        }

        static Stream<Arguments> commonExclusionCases() {
            return Stream.of(Arguments.of("Exclude product categories", "category", Arrays.asList("discontinued", "internal", "test"), 3),
                    Arguments.of("Exclude department IDs Set", "department_id", new HashSet<>(Arrays.asList(10, 20, 30)), 3),
                    Arguments.of("Exclude inactive statuses", "status", Arrays.asList("deleted", "archived", "suspended"), 3),
                    Arguments.of("Exclude test emails", "email", Arrays.asList("test@example.com", "demo@example.com"), 2));
        }
    }

    @Nested
    class Equality {
        @Test
        void testHashCode() {
            List<String> values1 = Arrays.asList("a", "b", "c");
            List<String> values2 = Arrays.asList("a", "b", "c");
            List<String> values3 = Arrays.asList("x", "y", "z");

            NotIn notIn1 = Filters.notIn("type", values1);
            NotIn notIn2 = Filters.notIn("type", values2);
            NotIn notIn3 = Filters.notIn("type", values3);
            NotIn notIn4 = Filters.notIn("category", values1);

            assertEquals(notIn1.hashCode(), notIn2.hashCode());
            assertNotEquals(notIn1.hashCode(), notIn3.hashCode());
            assertNotEquals(notIn1.hashCode(), notIn4.hashCode());
        }

        @Test
        void testEquals() {
            List<String> values1 = Arrays.asList("a", "b", "c");
            List<String> values2 = Arrays.asList("a", "b", "c");
            List<String> values3 = Arrays.asList("x", "y", "z");

            NotIn notIn1 = Filters.notIn("type", values1);
            NotIn notIn2 = Filters.notIn("type", values2);
            NotIn notIn3 = Filters.notIn("type", values3);
            NotIn notIn4 = Filters.notIn("category", values1);

            assertEquals(notIn1, notIn1);
            assertEquals(notIn1, notIn2);
            assertNotEquals(notIn1, notIn3);
            assertNotEquals(notIn1, notIn4);
            assertNotEquals(notIn1, null);
            assertNotEquals(null, notIn1);
            assertNotEquals(notIn1, "not a NotIn");
        }
    }

    @Nested
    class Composition {
        @Test
        void testNot() {
            NotIn condition = new NotIn("status", Arrays.asList("deleted", "archived"));
            Not result = condition.not();
            assertNotNull(result);
            assertEquals(Operator.NOT, result.operator());
        }

        @Test
        void testAnd() {
            NotIn cond1 = new NotIn("status", Arrays.asList("deleted", "archived"));
            NotIn cond2 = new NotIn("type", Arrays.asList("test", "demo"));
            And result = cond1.and(cond2);
            assertNotNull(result);
            assertEquals(2, result.conditions().size());
        }

        @Test
        void testOr() {
            NotIn cond1 = new NotIn("status", Arrays.asList("deleted"));
            NotIn cond2 = new NotIn("status", Arrays.asList("archived"));
            Or result = cond1.or(cond2);
            assertNotNull(result);
            assertEquals(2, result.conditions().size());
        }
    }

    public static class AlphaBean {
        private int id;
        private String code;

        public AlphaBean() {
        }

        public AlphaBean(final int id, final String code) {
            this.id = id;
            this.code = code;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    public static class BetaBean {
        private int id;
        private String code;

        public BetaBean() {
        }

        public BetaBean(final int id, final String code) {
            this.id = id;
            this.code = code;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    public static class GammaBean {
        private int id;
        private String code;

        public GammaBean() {
        }

        public GammaBean(final int id, final String code) {
            this.id = id;
            this.code = code;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }
}
