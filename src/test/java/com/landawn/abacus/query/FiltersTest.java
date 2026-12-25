package com.landawn.abacus.query;

import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SimpleTimeZone;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Between;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.CrossJoin;
import com.landawn.abacus.query.condition.Equal;
import com.landawn.abacus.query.condition.Exists;
import com.landawn.abacus.query.condition.FullJoin;
import com.landawn.abacus.query.condition.GreaterThan;
import com.landawn.abacus.query.condition.GreaterThanOrEqual;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.Having;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.InSubQuery;
import com.landawn.abacus.query.condition.InnerJoin;
import com.landawn.abacus.query.condition.Is;
import com.landawn.abacus.query.condition.IsInfinite;
import com.landawn.abacus.query.condition.IsNaN;
import com.landawn.abacus.query.condition.IsNot;
import com.landawn.abacus.query.condition.IsNotInfinite;
import com.landawn.abacus.query.condition.IsNotNaN;
import com.landawn.abacus.query.condition.IsNotNull;
import com.landawn.abacus.query.condition.IsNull;
import com.landawn.abacus.query.condition.Join;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.LeftJoin;
import com.landawn.abacus.query.condition.LessThan;
import com.landawn.abacus.query.condition.LessThanOrEqual;
import com.landawn.abacus.query.condition.Like;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.NamedProperty;
import com.landawn.abacus.query.condition.NaturalJoin;
import com.landawn.abacus.query.condition.Not;
import com.landawn.abacus.query.condition.NotBetween;
import com.landawn.abacus.query.condition.NotEqual;
import com.landawn.abacus.query.condition.NotIn;
import com.landawn.abacus.query.condition.NotInSubQuery;
import com.landawn.abacus.query.condition.NotLike;
import com.landawn.abacus.query.condition.On;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.Or;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.RightJoin;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.query.entity.AccountDevice;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.NamingPolicy;

class FiltersTest extends TestBase {

    @Nested
    class ExpressionsAndConstants {

        @Test
        void testFiltersIsFinal() {
            assertTrue(java.lang.reflect.Modifier.isFinal(Filters.class.getModifiers()));
        }

        @Test
        void testConstants() {
            assertNotNull(SortDirection.ASC);
            assertEquals(SortDirection.ASC, SortDirection.ASC);

            assertNotNull(SortDirection.DESC);
            assertEquals(SortDirection.DESC, SortDirection.DESC);

            assertNotNull(Filters.QME);
        }

        @Test
        void testAlwaysTrueAndAlwaysFalseReturnDistinctExpressions() {
            // Both accessors must work and return non-null, distinct objects
            var t = Filters.alwaysTrue();
            var f = Filters.alwaysFalse();
            assertNotNull(t);
            assertNotNull(f);
            assertNotSame(t, f, "alwaysTrue and alwaysFalse must be distinct instances");
            // Semantics: alwaysTrue uses '<', alwaysFalse uses '>'
            assertTrue(t.toString().contains("<"), "alwaysTrue expression should contain '<'");
            assertTrue(f.toString().contains(">"), "alwaysFalse expression should contain '>'");
        }

        @Test
        void testNamedProperty() {
            NamedProperty prop = Filters.namedProperty("userName");
            assertNotNull(prop);
            assertEquals("userName", prop.propName());
        }

        @Test
        void testExpr() {
            SqlExpression expr = Filters.expr("UPPER(name) = 'JOHN'");
            assertNotNull(expr);
            assertEquals("UPPER(name) = 'JOHN'", expr.literal());
        }

        @Test
        void testExprCreatesIndependentEqualInstances() {
            final SqlExpression first = Filters.expr("a");
            final SqlExpression second = Filters.expr("a");
            assertNotSame(first, second);
            assertEquals(first, second);
        }
    }

    @Nested
    class Negation {

        @Test
        void testNot() {
            Condition condition = Filters.equal("name", "John");
            Not notCondition = Filters.not(condition);
            assertNotNull(notCondition);
            assertEquals(Operator.NOT, notCondition.operator());
        }

        @Test
        void testNotWithCompoundAndPredicateConditions() {
            Like likeCondition = Filters.like("name", "%test%");
            Not notLike = Filters.not(likeCondition);
            assertNotNull(notLike);

            Not notIn = Filters.not(Filters.in("status", Arrays.asList("inactive", "deleted")));
            assertNotNull(notIn);

            Not notBetween = Filters.not(Filters.between("age", 18, 65));
            assertNotNull(notBetween);

            Not complexNot = Filters.not(Filters.and(Filters.eq("status", "active"), Filters.gt("age", 18), Filters.like("email", "%@company.com")));
            assertNotNull(complexNot);
        }

        @Test
        void testNotWithNullThrowsIllegalArgumentException() {
            // Not(null) should throw because Junction rejects null conditions.
            assertThrows(IllegalArgumentException.class, () -> Filters.not(null));
        }
    }

    @Nested
    class BinaryConditions {

        @Test
        void testBinary() {
            Binary binary = Filters.binary("age", Operator.GREATER_THAN, 18);
            assertNotNull(binary);
            assertEquals("age", binary.propName());
            assertEquals(Operator.GREATER_THAN, binary.operator());
        }

        @Test
        void testBinaryParameterized() {
            Binary binary = Filters.binary("price", Operator.GREATER_THAN);
            assertNotNull(binary);
            assertEquals("price", binary.propName());
            assertEquals(Operator.GREATER_THAN, binary.operator());
            assertSame(Filters.QME, binary.propValue());
            // Renders identically to the dedicated parameterized factory for the same operator.
            assertEquals(Filters.greaterThan("price").toString(), binary.toString());
        }

        @Test
        void testBinaryParameterizedInvalidArgsThrow() {
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("", Operator.GREATER_THAN));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("price", Operator.WHERE));
        }

        @Test
        void testBinaryPlaceholderRejectsIsAndIsNot() {
            // 'propName IS ?' is not valid SQL, so the scalar-placeholder overload rejects IS/IS_NOT like IN/NOT_IN
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", Operator.IS));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", Operator.IS_NOT));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", Operator.IN));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", Operator.NOT_IN));
            assertEquals("price > ?", Filters.binary("price", Operator.GREATER_THAN).toString());

            // the guard is deliberately limited to this overload: the 3-arg form lets the caller own the rendered
            // SQL through an explicit SqlExpression right-hand side, so 'x IS ?' stays constructible there
            assertEquals("x IS ?", Filters.binary("x", Operator.IS, Filters.QME).toString());
            assertEquals("x IS NOT ?", Filters.binary("x", Operator.IS_NOT, Filters.QME).toString());
            assertEquals("x IS ?", Filters.is("x", Filters.QME).toString());
        }

        @Test
        void testBinaryWithMembershipOperatorAndValues() {
            Binary in = Filters.binary("status", Operator.IN, Arrays.asList("NEW", "OPEN"));
            assertEquals(Operator.IN, in.operator());
            assertEquals(Arrays.asList("NEW", "OPEN"), in.parameters());

            Binary notIn = Filters.binary("status", Operator.NOT_IN, new String[] { "CLOSED", "DELETED" });
            assertEquals(Operator.NOT_IN, notIn.operator());
            assertEquals(Arrays.asList("CLOSED", "DELETED"), notIn.parameters());
        }

        @Test
        void testBinaryWithoutValueReportsRejectedOperatorBeforeInvalidPropName() {
            for (final Operator operator : Arrays.asList(Operator.IN, Operator.NOT_IN, Operator.IS, Operator.IS_NOT, Operator.WHERE, Operator.AND, null)) {
                final String operatorMessage = assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", operator)).getMessage();
                assertEquals(operatorMessage, assertThrows(IllegalArgumentException.class, () -> Filters.binary(" ", operator)).getMessage());
                assertEquals(operatorMessage, assertThrows(IllegalArgumentException.class, () -> Filters.binary(null, operator)).getMessage());
            }

            // Same order as the overload with a value.
            assertEquals(assertThrows(IllegalArgumentException.class, () -> Filters.binary(" ", null, 1)).getMessage(),
                    assertThrows(IllegalArgumentException.class, () -> Filters.binary(" ", null)).getMessage());
            assertEquals(assertThrows(IllegalArgumentException.class, () -> Filters.binary(" ", Operator.EQUAL, 1)).getMessage(),
                    assertThrows(IllegalArgumentException.class, () -> Filters.binary(" ", Operator.EQUAL)).getMessage());

            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", Operator.IN)).getMessage().contains("Filters.in(...)"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.binary("x", Operator.IS_NOT)).getMessage().contains("Filters.is(...)"));
        }

        @Test
        void testBlankSqlExpressionRejectedAsValueOperand() {
            // D-G: `a = ` is not a usable predicate
            assertThrows(IllegalArgumentException.class, () -> Filters.equal("a", Filters.expr("")));
            assertThrows(IllegalArgumentException.class, () -> Filters.gt("a", Filters.expr("  ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.like("a", Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.between("a", Filters.expr(""), 5));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("a", Filters.expr(""), 1));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("a", Operator.EQUAL, Filters.expr(" ")));

            // a non-blank expression is still accepted verbatim
            assertEquals("a = now()", Filters.equal("a", Filters.expr("now()")).toString());
        }
    }

    @Nested
    class Equality {

        @Test
        void testEqual() {
            Equal equal = Filters.equal("name", "John");
            assertNotNull(equal);
            assertEquals("name", equal.propName());
            assertEquals("John", equal.propValue());
        }

        @Test
        void testEqualWithNullRendersIsNull() {
            // CRITICAL: equal(prop, null) MUST render as "prop IS NULL", not "prop = NULL"
            // (otherwise the condition is never true in SQL three-valued logic)
            Equal eq = Filters.equal("col", null);
            assertTrue(eq.toString().contains("IS NULL"), "equal(c, null) should render as IS NULL but was: " + eq.toString());
            assertFalse(eq.toString().contains("= NULL"));
        }

        @Test
        void testEqualWithoutValue() {
            Equal equal = Filters.equal("name");
            assertNotNull(equal);
            assertEquals("name", equal.propName());
        }

        @Test
        void testEq() {
            Equal equal = Filters.eq("age", 30);
            assertNotNull(equal);
            assertEquals("age", equal.propName());
            assertEquals(30, (Integer) equal.propValue());
        }

        @Test
        void testEqWithoutValue() {
            Equal equal = Filters.eq("status");
            assertNotNull(equal);
        }
    }

    @Nested
    class EntityAndMapEquality {

        @Test
        void testBeanEqualityOverloadsDirectMapCallersToMapOverloads() {
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("id", 4L);

            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual((Object) props));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(props, Arrays.asList("id")));
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual((Object) props));
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(props, Arrays.asList("id")));
        }

        @Test
        void testAnyEqualTwoProps() {
            Or or = Filters.anyEqual("name", "John", "age", 30);
            assertNotNull(or);
            assertEquals(2, or.conditions().size());
        }

        @Test
        void testAnyEqualThreeProps() {
            Or or = Filters.anyEqual("name", "John", "age", 30, "status", "active");
            assertNotNull(or);
            assertEquals(3, or.conditions().size());
        }

        @Test
        void testAnyEqualMap() {
            Map<String, Object> props = new HashMap<>();
            props.put("name", "John");
            props.put("age", 30);

            Or or = Filters.anyEqual(props);
            assertNotNull(or);
            assertEquals(2, or.conditions().size());
        }

        // Exercise the size-specific overload branches for map/entity conversion helpers.
        @Test
        void testAnyEqualMapSingleEntry() {
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("status", "ACTIVE");

            final Or condition = Filters.anyEqual(props);

            assertEquals(1, condition.conditions().size());
            assertEquals("status", ((Equal) condition.conditions().get(0)).propName());
        }

        @Test
        void testAnyEqualMapThreeEntries() {
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("status", "ACTIVE");
            props.put("type", "PREMIUM");
            props.put("verified", true);

            final Or condition = Filters.anyEqual(props);

            assertEquals(3, condition.conditions().size());
            assertEquals("status", ((Equal) condition.conditions().get(0)).propName());
            assertEquals("verified", ((Equal) condition.conditions().get(2)).propName());
        }

        @Test
        void testAnyEqualEntity() {
            Account account = new Account().setId(1L).setFirstName("John").setStatus(2);
            Or or = Filters.anyEqual(account);
            assertNotNull(or);
            assertEquals(11, or.conditions().size());
            assertEquals(
                    "((id = 1) OR (gui IS NULL) OR (emailAddress IS NULL) OR (firstName = 'John') OR (middleName IS NULL) OR (lastName IS NULL) OR (birthDate IS NULL) OR (status = 2) OR (lastUpdateTime IS NULL) OR (createTime IS NULL) OR (contact IS NULL))",
                    or.toString());
            assertEquals(List.of(1L, "John", 2), or.parameters());
            assertSql(
                    "SELECT * FROM account WHERE (id = ?) OR (gui IS NULL) OR (email_address IS NULL) OR (first_name = ?) OR (middle_name IS NULL) OR (last_name IS NULL) OR (birth_date IS NULL) OR (status = ?) OR (last_update_time IS NULL) OR (create_time IS NULL) OR (contact IS NULL)",
                    List.of(1L, "John", 2), Dsl.PSC.select("*").from("account").where(or).build());
        }

        // Verify entity overloads honor the explicitly selected property subset.
        @Test
        void testAnyEqualEntityWithSelectProps() {
            Account account = new Account().setId(7L).setFirstName("Jane").setStatus(3);

            Or or = Filters.anyEqual(account, Arrays.asList("id", "firstName"));

            assertEquals(2, or.conditions().size());
            assertEquals("id", ((Equal) or.conditions().get(0)).propName());
            assertEquals(Long.valueOf(7L), ((Equal) or.conditions().get(0)).propValue());
            assertEquals("firstName", ((Equal) or.conditions().get(1)).propName());
            assertEquals("Jane", ((Equal) or.conditions().get(1)).propValue());
        }

        @Test
        void testAnyEqualEntityWithSelectPropsEmptySelectPropNames() {
            Account account = new Account().setId(7L);

            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(account, Arrays.asList()));
        }

        @Test
        void testAnyEqualEntityWithSelectPropsSingleSelectProp() {
            final Account account = new Account().setId(17L).setFirstName("Jane");

            final Or condition = Filters.anyEqual(account, Arrays.asList("id"));

            assertEquals(1, condition.conditions().size());
            assertEquals(Long.valueOf(17L), ((Equal) condition.conditions().get(0)).propValue());
        }

        @Test
        void testAnyEqualEntityWithSelectPropsRejectsNullEntity() {
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(null, Arrays.asList("id")));
        }

        @Test
        void testAllEqualTwoProps() {
            And and = Filters.allEqual("status", "active", "verified", true);
            assertNotNull(and);
            assertEquals(2, and.conditions().size());
        }

        @Test
        void testAllEqualThreeProps() {
            And and = Filters.allEqual("name", "John", "age", 30, "status", "active");
            assertNotNull(and);
            assertEquals(3, and.conditions().size());
        }

        @Test
        void testAllEqualMap() {
            Map<String, Object> props = new HashMap<>();
            props.put("status", "active");
            props.put("verified", true);

            And and = Filters.allEqual(props);
            assertNotNull(and);
            assertEquals(2, and.conditions().size());
        }

        @Test
        void testAllEqualMapSingleEntry() {
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("status", "ACTIVE");

            final And condition = Filters.allEqual(props);

            assertEquals(1, condition.conditions().size());
            assertEquals("status", ((Equal) condition.conditions().get(0)).propName());
        }

        @Test
        void testAllEqualMapThreeEntries() {
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("status", "ACTIVE");
            props.put("type", "PREMIUM");
            props.put("verified", true);

            final And condition = Filters.allEqual(props);

            assertEquals(3, condition.conditions().size());
            assertEquals("status", ((Equal) condition.conditions().get(0)).propName());
            assertEquals("verified", ((Equal) condition.conditions().get(2)).propName());
        }

        @Test
        void testEqualityBindsSqlTemporalTypesInEncounterOrder() {
            final java.sql.Date date = java.sql.Date.valueOf("2024-04-03");
            final Time time = Time.valueOf("10:12:13");
            final Timestamp stamp = Timestamp.valueOf("2024-04-03 10:12:13.123456789");
            final Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("eventDay", date);
            filters.put("eventTime", time);
            filters.put("updatedAt", stamp);
            filters.put("version", 5);
            final var condition = Filters.allEqual(filters);
            date.setTime(0);
            time.setTime(0);
            stamp.setTime(0);
            assertSql("SELECT id FROM events WHERE (event_day = ?) AND (event_time = ?) AND (updated_at = ?) AND (version = ?)",
                    List.of(java.sql.Date.valueOf("2024-04-03"), Time.valueOf("10:12:13"), Timestamp.valueOf("2024-04-03 10:12:13.123456789"), 5),
                    Dsl.PSC.select("id").from("events").where(condition).build());
        }

        @Test
        void testAllEqualEntity() {
            Account account = new Account().setId(1L).setFirstName("John").setStatus(2);
            And and = Filters.allEqual(account);
            assertNotNull(and);
            assertEquals(11, and.conditions().size());
            assertEquals(
                    "((id = 1) AND (gui IS NULL) AND (emailAddress IS NULL) AND (firstName = 'John') AND (middleName IS NULL) AND (lastName IS NULL) AND (birthDate IS NULL) AND (status = 2) AND (lastUpdateTime IS NULL) AND (createTime IS NULL) AND (contact IS NULL))",
                    and.toString());
            assertEquals(List.of(1L, "John", 2), and.parameters());
            assertSql(
                    "SELECT * FROM account WHERE (id = ?) AND (gui IS NULL) AND (email_address IS NULL) AND (first_name = ?) AND (middle_name IS NULL) AND (last_name IS NULL) AND (birth_date IS NULL) AND (status = ?) AND (last_update_time IS NULL) AND (create_time IS NULL) AND (contact IS NULL)",
                    List.of(1L, "John", 2), Dsl.PSC.select("*").from("account").where(and).build());
        }

        // Verify entity overloads honor the explicitly selected property subset.
        @Test
        void testAllEqualEntityWithSelectProps() {
            Account account = new Account().setId(9L).setLastName("Doe").setStatus(5);

            And and = Filters.allEqual(account, Arrays.asList("id", "lastName"));

            assertEquals(2, and.conditions().size());
            assertEquals("id", ((Equal) and.conditions().get(0)).propName());
            assertEquals(Long.valueOf(9L), ((Equal) and.conditions().get(0)).propValue());
            assertEquals("lastName", ((Equal) and.conditions().get(1)).propName());
            assertEquals("Doe", ((Equal) and.conditions().get(1)).propValue());
        }

        @Test
        void testAllEqualEntityWithSelectPropsEmptySelectPropNames() {
            Account account = new Account().setId(9L);

            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(account, Arrays.asList()));
        }

        @Test
        void testAllEqualEntitySingleSelectedProperty() {
            Account account = new Account();
            account.setFirstName("John");

            And condition = Filters.allEqual(account, Arrays.asList("firstName"));

            assertEquals(1, condition.conditions().size());
        }

        @Test
        void testAllEqualEntityWithSelectPropsThreeSelectProps() {
            final Account account = new Account().setId(23L).setFirstName("Jane").setLastName("Doe");

            final And condition = Filters.allEqual(account, Arrays.asList("id", "firstName", "lastName"));

            assertEquals(3, condition.conditions().size());
            assertEquals("id", ((Equal) condition.conditions().get(0)).propName());
            assertEquals("lastName", ((Equal) condition.conditions().get(2)).propName());
        }

        @Test
        void testAllEqualEntityWithSelectPropsRejectsNullEntity() {
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(null, Arrays.asList("id")));
        }

        @Test
        void testAllEqualMissingCollectionHasNoDefaultPrimitiveId() {
            for (final Account account : List.of(new Account(), new Account().setDevices(List.of()))) {
                final var predicate = Filters.allEqual(account, List.of("devices.id"));
                assertEquals("((devices.id IS NULL))", predicate.toString());
                assertTrue(predicate.parameters().isEmpty());
            }
        }

        @Test
        void testAllEqualRejectsAnEntityWithoutSelectableProperties() {
            final TransientRow row = new TransientRow();
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(row));
            assertTrue(failure.getMessage().contains("no selectable property"), failure.getMessage());
            assertEquals(failure.getMessage(), assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(row))).getMessage());
        }

        @Test
        @SuppressWarnings({ "rawtypes", "unchecked" })
        void testAnyEqualAndAllEqualMapInvalidInputErrorMessages() {
            assertEquals("'props' cannot be null or empty",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual((Map<String, ?>) null)).getMessage());
            assertEquals("'props' cannot be null or empty",
                    assertThrows(IllegalArgumentException.class, () -> Filters.allEqual((Map<String, ?>) null)).getMessage());

            assertEquals("'props' cannot be null or empty", assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(Map.of())).getMessage());
            assertEquals("'props' cannot be null or empty", assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(Map.of())).getMessage());

            final Map<String, Object> disappearingMap = new AbstractMap<>() {
                @Override
                public Set<Entry<String, Object>> entrySet() {
                    return new java.util.AbstractSet<>() {
                        @Override
                        public Iterator<Entry<String, Object>> iterator() {
                            return Collections.emptyIterator();
                        }

                        @Override
                        public int size() {
                            return 1;
                        }
                    };
                }
            };
            assertEquals("'props' cannot be null or empty", assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(disappearingMap)).getMessage());
            assertEquals("'props' cannot be null or empty", assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(disappearingMap)).getMessage());

            final Map<String, Object> nullEntryMap = new AbstractMap<>() {
                @Override
                public Set<Entry<String, Object>> entrySet() {
                    return Collections.singleton(null);
                }
            };
            assertEquals("Map entries must not be null", assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(nullEntryMap)).getMessage());
            assertEquals("Map entries must not be null", assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(nullEntryMap)).getMessage());

            final Map<String, Object> nullKeyMap = new HashMap<>();
            nullKeyMap.put(null, 1);
            assertEquals("Map keys must be non-null String values: null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(nullKeyMap)).getMessage());
            assertEquals("Map keys must be non-null String values: null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(nullKeyMap)).getMessage());

            final Map rawNonStringKey = Map.of(123, "v");
            assertEquals("Map keys must be non-null String values: 123",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(rawNonStringKey)).getMessage());
            assertEquals("Map keys must be non-null String values: 123",
                    assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(rawNonStringKey)).getMessage());

            assertEquals("Property name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(Map.of(" ", 1))).getMessage());
            assertEquals("Property name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(Map.of(" ", 1))).getMessage());

            assertEquals("Property name must not consist only of SQL comments: \"/* c */\"",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(Map.of("/* c */", 1))).getMessage());
            assertEquals("Property name must not consist only of SQL comments: \"/* c */\"",
                    assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(Map.of("/* c */", 1))).getMessage());
        }

        @Test
        void testEntityEqualFactoriesRejectNullPropertyNameWithIllegalArgumentException() {
            // D6: a null name is an IllegalArgumentException, not a NullPointerException
            Account account = new Account().setId(7L).setFirstName("Jane");
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(account, Arrays.asList((String) null)));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(account, Arrays.asList("id", null)));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(account), Arrays.asList((String) null)));
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(account, Arrays.asList("nonexistent")));
        }

        @Test
        void testEntityEqualityFactoriesConsumePropertyNamesInOnePass() {
            final Account account = new Account().setId(7L).setFirstName("Ada").setLastName("Lovelace");
            final Or any = Filters.anyEqual(account, collectionWithUnstableSize("id", "firstName", "lastName"));
            final And all = Filters.allEqual(account, collectionWithUnstableSize("id", "firstName", "lastName"));

            assertEquals(3, any.conditions().size());
            assertEquals(3, all.conditions().size());
            assertEquals(Arrays.asList(7L, "Ada", "Lovelace"), any.parameters());
            assertEquals(Arrays.asList(7L, "Ada", "Lovelace"), all.parameters());
        }

        @Test
        void testEntityEqualityFactoriesDistinguishMissingParentsFromPrimitiveDefaults() {
            final MappedOwner missing = new MappedOwner();
            missing.setAccount(null);
            final MappedOwner present = new MappedOwner();
            present.getAccount().setDevices(List.of());
            final List<String> names = List.of("account.status", "account.devices.status");
            assertEquals("((account.status IS NULL) AND (account.devices.status IS NULL))", Filters.allEqual(missing, names).toString());
            assertEquals("((account.status = 0) OR (account.devices.status IS NULL))", Filters.anyEqual(present, names).toString());

            present.getAccount().setDevices(List.of(new AccountDevice().setStatus(7), new AccountDevice().setStatus(9)));
            assertEquals(List.of(0, 7), Filters.anyOfAllEqual(List.of(missing, present), names).parameters());
        }

        @Test
        void testEntityEqualityFactoriesRejectPathsThroughScalarColumnsBeforeReading() {
            final SerializedOwner owner = new SerializedOwner();
            final List<String> names = List.of("name", "account.first_name");
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(owner, names));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(owner, names));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(owner), names));
            assertEquals(0, owner.reads);
            // A bean explicitly stored in one column is still a valid value as a whole.
            assertEquals(List.of(owner.account), Filters.allEqual(owner, List.of("account")).parameters());
        }

        @Test
        void testEntityEqualityFactoriesRejectSubEntitiesBeforeReadingAnyValues() {
            final MappedOwner owner = new MappedOwner();
            final List<String> names = List.of("account.firstName", "account.devices");
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(owner, names));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(owner, List.of("account.firstName", "account")));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(owner), names));
            assertEquals(0, owner.reads);
        }

        @Test
        void testEntityEqualityFactoriesResolveColumnAndNestedAliases() {
            final MappedOwner owner = new MappedOwner();
            owner.setAccount(new Account().setFirstName("Jo"));
            assertSql("SELECT o.display_label AS \"firstName\" FROM owners o WHERE o.display_label = ?", List.of("Ada"),
                    Dsl.PSC.selectFrom(MappedOwner.class).where(Filters.allEqual(owner, List.of("FIRST_NAME"))).build());
            assertEquals(Filters.anyEqual("firstName", "Ada", "account.firstName", "Jo"),
                    Filters.anyEqual(owner, List.of("display_label", "account.first_name")));
            assertEquals(1, owner.reads);
            assertEquals(List.of("Jo", "Jo"), Filters.anyOfAllEqual(List.of(owner, owner), List.of("account.FirstName")).parameters());
            assertEquals("((FIRST_NAME = 'Ada'))", Filters.allEqual(Map.of("FIRST_NAME", "Ada")).toString());
        }

        @Test
        void testEntityWithoutSelectablePropertyIsRejectedWithPointedMessage() {
            for (final java.util.function.Supplier<Object> call : java.util.List.<java.util.function.Supplier<Object>> of(
                    () -> Filters.allEqual(new NoSelectableProperty()), () -> Filters.anyEqual(new NoSelectableProperty()),
                    () -> Filters.anyOfAllEqual(java.util.List.of(new NoSelectableProperty())))) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call::get);
                assertTrue(e.getMessage().contains("declares no selectable property"), e.getMessage());
            }
        }

        @Test
        void testEqualityFactoriesConsumeLiveMapInOnePass() {
            final Or any = Filters.anyEqual(mapWithUnstableSize());
            final And all = Filters.allEqual(mapWithUnstableSize());

            assertEquals(3, any.conditions().size());
            assertEquals(3, all.conditions().size());
            assertEquals(Arrays.asList(1, 2, 3), any.parameters());
            assertEquals(Arrays.asList(1, 2, 3), all.parameters());
        }

        @Test
        void testEqualityFactoriesCaptureValuesBeforeValidatingExpressions() {
            for (int factory = 0; factory < 3; factory++) {
                final Map<String, Object> props = new LinkedHashMap<>();
                props.put("created", new SqlExpression("CURRENT_DATE") {
                    @Override
                    public String literal() {
                        props.put("tenantId", 99);
                        return super.literal();
                    }
                });
                props.put("tenantId", 42);

                final Condition condition = switch (factory) {
                    case 0 -> Filters.allEqual(props);
                    case 1 -> Filters.anyEqual(props);
                    default -> Filters.anyOfAllEqual(List.of(props));
                };
                assertEquals(99, props.get("tenantId"));
                assertEquals(List.of(42), condition.parameters());
                final String join = factory == 1 ? " OR " : " AND ";
                assertSql("SELECT * FROM t WHERE (created = CURRENT_DATE)" + join + "(tenant_id = ?)", List.of(42),
                        Dsl.PSC.select("*").from("t").where(condition).build());
            }
        }

        @Test
        void testEqualityFactoriesTreatTheEntryCountAsAHint() {
            final Map<String, Object> props = new AbstractMap<>() {
                @Override
                public Set<Entry<String, Object>> entrySet() {
                    return new AbstractSet<>() {
                        @Override
                        public Iterator<Entry<String, Object>> iterator() {
                            return Map.<String, Object> of("id", 3).entrySet().iterator();
                        }

                        @Override
                        public int size() {
                            return Integer.MAX_VALUE;
                        }
                    };
                }
            };

            assertEquals(List.of(3), Filters.allEqual(props).parameters());
            assertEquals(List.of(3), Filters.anyEqual(props).parameters());
            assertEquals(List.of(3), Filters.anyOfAllEqual(List.of(props)).parameters());
        }

        @Test
        void testEqualityFactoriesCopyDatesInTheFirstMiddleAndFinalEntry() {
            for (int index = 0; index < 3; index++) {
                final Map<String, Object> props = new LinkedHashMap<>();
                final Date created = new Date(123);
                for (int i = 0; i < 3; i++) {
                    props.put("field" + i, i == index ? created : i);
                }

                final List<Object> expected = new ArrayList<>(props.values());
                expected.set(index, new Date(123));
                final List<Condition> conditions = List.of(Filters.allEqual(props), Filters.anyEqual(props), Filters.anyOfAllEqual(List.of(props)));
                created.setTime(456);
                for (final Condition condition : conditions) {
                    assertEquals(expected, condition.parameters());
                }
            }
        }

        @Test
        void testEqualityFactoriesUseTheFirstEntryViewEvenWhenSizeIsInherited() {
            for (int factory = 0; factory < 3; factory++) {
                final Map<String, Object> props = new AbstractMap<>() {
                    private int calls;

                    @Override
                    public Set<Entry<String, Object>> entrySet() {
                        return Set.of(Map.entry("id", ++calls));
                    }
                };
                final Condition condition = switch (factory) {
                    case 0 -> Filters.allEqual(props);
                    case 1 -> Filters.anyEqual(props);
                    default -> Filters.anyOfAllEqual(List.of(props));
                };
                assertEquals(List.of(1), condition.parameters());
            }
        }

        @Test
        void testInvalidKeysFailBeforeLaterEntriesCallbacksAndRows() {
            // Deferred map / EntityId entries validate propName in encounter order before later entries or callbacks.
            final Map<String, Object> badKeyThenCommentKey = new LinkedHashMap<>();
            badKeyThenCommentKey.put(" ", Filters.expr("1"));
            badKeyThenCommentKey.put("/* c */", 1);
            final IllegalArgumentException blankFirst = assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(badKeyThenCommentKey));
            assertTrue(blankFirst.getMessage().contains("null, empty, or blank"), blankFirst.getMessage());

            final int[] cloneCalls = { 0 };
            final GregorianCalendar countingCal = new GregorianCalendar() {
                private static final long serialVersionUID = 1L;

                @Override
                public Object clone() {
                    cloneCalls[0]++;
                    return super.clone();
                }
            };
            final Map<String, Object> badKeyThenCal = new LinkedHashMap<>();
            badKeyThenCal.put(" ", Filters.expr("1"));
            badKeyThenCal.put("b", countingCal);
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(badKeyThenCal));
            assertEquals(0, cloneCalls[0], "later Calendar callback must not execute after an earlier invalid key");

            final IllegalArgumentException mixedRow0Bad = assertThrows(IllegalArgumentException.class,
                    () -> Filters.anyOfAllEqual(List.of(Map.of(" ", Filters.expr("1")), new Account())));
            assertTrue(mixedRow0Bad.getMessage().contains("null, empty, or blank"), mixedRow0Bad.getMessage());

            final IllegalArgumentException entityIdRow0Bad = assertThrows(IllegalArgumentException.class,
                    () -> Filters.idToCond(Arrays.asList(EntityId.of(" ", Filters.expr("1")), null)));
            assertTrue(entityIdRow0Bad.getMessage().contains("null, empty, or blank"), entityIdRow0Bad.getMessage());
        }
    }

    @Nested
    class AlternativeRows {

        @Test
        void testAnyOfAllEqualEntities() {
            Account account1 = new Account().setId(1L).setFirstName("Alice").setStatus(1);
            Account account2 = new Account().setId(2L).setFirstName("Bob").setStatus(0);

            Or or = Filters.anyOfAllEqual(Arrays.asList(account1, account2));
            assertNotNull(or);
            assertEquals(2, or.conditions().size());
            assertEquals(
                    "((((id = 1) AND (gui IS NULL) AND (emailAddress IS NULL) AND (firstName = 'Alice') AND (middleName IS NULL) AND (lastName IS NULL) AND (birthDate IS NULL) AND (status = 1) AND (lastUpdateTime IS NULL) AND (createTime IS NULL) AND (contact IS NULL))) OR (((id = 2) AND (gui IS NULL) AND (emailAddress IS NULL) AND (firstName = 'Bob') AND (middleName IS NULL) AND (lastName IS NULL) AND (birthDate IS NULL) AND (status = 0) AND (lastUpdateTime IS NULL) AND (createTime IS NULL) AND (contact IS NULL))))",
                    or.toString());
            assertEquals(List.of(1L, "Alice", 1, 2L, "Bob", 0), or.parameters());

            // Homogeneous 1-arg anyOfAllEqual on concise single-field and two-field entities (exercises cached PropInfo fast path).
            final Or singleFieldOr = Filters.anyOfAllEqual(List.of(new NamedBeanA("Alice"), new NamedBeanA("Bob")));
            assertEquals(2, singleFieldOr.conditions().size());
            assertEquals("((((name = 'Alice'))) OR (((name = 'Bob'))))", singleFieldOr.toString());
            assertEquals(List.of("Alice", "Bob"), singleFieldOr.parameters());
            assertSql("SELECT * FROM t WHERE (name = ?) OR (name = ?)", List.of("Alice", "Bob"), Dsl.PSC.select("*").from("t").where(singleFieldOr).build());

            final Or pairOr = Filters.anyOfAllEqual(List.of(new PairEntityBean(1L, "Alice"), new PairEntityBean(2L, null)));
            assertEquals(2, pairOr.conditions().size());
            assertEquals("((((id = 1) AND (name = 'Alice'))) OR (((id = 2) AND (name IS NULL))))", pairOr.toString());
            assertEquals(List.of(1L, "Alice", 2L), pairOr.parameters());
            assertSql("SELECT * FROM t WHERE ((id = ?) AND (name = ?)) OR ((id = ?) AND (name IS NULL))", List.of(1L, "Alice", 2L),
                    Dsl.PSC.select("*").from("t").where(pairOr).build());
        }

        @Test
        void testAnyOfAllEqualEntitiesWithSelectPropNames() {
            Account account1 = new Account();
            Account account2 = new Account();

            Or or = Filters.anyOfAllEqual(Arrays.asList(account1, account2), Arrays.asList("id", "firstName"));
            assertNotNull(or);
        }

        @Test
        void testAnyOfAllEqualJavadocRenderingIncludesNestedJunctionParentheses() {
            final Map<String, Object> activePremium = new LinkedHashMap<>();
            activePremium.put("status", "active");
            activePremium.put("type", "premium");
            final Map<String, Object> verifiedTrial = new LinkedHashMap<>();
            verifiedTrial.put("status", "trial");
            verifiedTrial.put("verified", true);

            assertEquals("((((status = 'active') AND (type = 'premium'))) OR (((status = 'trial') AND (verified = true))))",
                    Filters.anyOfAllEqual(Arrays.asList(activePremium, verifiedTrial)).toString());

            final Account john = new Account().setFirstName("John").setStatus(1);
            final Account jane = new Account().setFirstName("Jane").setStatus(2);
            assertEquals("((((firstName = 'John') AND (status = 1))) OR (((firstName = 'Jane') AND (status = 2))))",
                    Filters.anyOfAllEqual(Arrays.asList(john, jane), Arrays.asList("firstName", "status")).toString());
        }

        @Test
        void testAnyOfAllEqualKeepsFirstEntityColumnsForDifferentBeanClasses() {
            final List<?> rows = Arrays.asList(null, new MappedOwner(), new AlternateOwner());
            final String sql = "SELECT o.display_label AS \"firstName\" FROM owners o WHERE (o.display_label = ?) OR (o.display_label = ?)";

            assertSql(sql, List.of("Ada", "Bob"), Dsl.PSC.selectFrom(MappedOwner.class).where(Filters.anyOfAllEqual(rows)).build());
            assertSql(sql, List.of("Ada", "Bea"), Dsl.PSC.selectFrom(MappedOwner.class).where(Filters.anyOfAllEqual(rows, List.of("display_label"))).build());
        }

        @Test
        void testTwoBeanGroupsKeepRepeatedColumnsAndSkipNullRows() {
            final PairEntityBean first = new PairEntityBean(1L, "Ada");
            final PairEntityBean second = new PairEntityBean(2L, "Bob");
            final List<String> columns = List.of("name", "name");
            final Or groups = Filters.anyOfAllEqual(Arrays.asList(null, first, null, second, null), columns);
            assertEquals(List.of("Ada", "Ada", "Bob", "Bob"), groups.parameters());
            assertEquals(List.of("Ada", "Ada"), Filters.anyEqual(first, columns).parameters());
            assertEquals(List.of("Bob", "Bob"), Filters.allEqual(second, columns).parameters());
        }

        @Test
        void testAnyOfAllEqualKeepsFirstEntityPathsForNestedAliases() {
            final MappedOwner owner = new MappedOwner();
            owner.setAccount(new Account().setFirstName("Jo"));
            final Or actual = Filters.anyOfAllEqual(List.of(owner, new AlternateOwner()), List.of("account.first_name", "display_label"));

            assertEquals(Filters.or(Filters.allEqual("account.firstName", "Jo", "firstName", "Ada"),
                    Filters.allEqual("account.firstName", "Kai", "firstName", "Bea")), actual);
            assertEquals(List.of("Jo", "Ada", "Kai", "Bea"), actual.parameters());
            assertEquals(1, owner.reads);
        }

        @Test
        void testAnyOfAllEqualMapSet() {
            Map<String, Object> props1 = new LinkedHashMap<>();
            props1.put("status", "active");
            props1.put("type", "A");

            Map<String, Object> props2 = new LinkedHashMap<>();
            props2.put("status", "pending");
            props2.put("type", "B");

            LinkedHashSet<Map<String, Object>> propsSet = new LinkedHashSet<>(Arrays.asList(props1, props2));

            Or or = Filters.anyOfAllEqual(propsSet);

            assertEquals(2, or.conditions().size());
            assertTrue(or.parameters().containsAll(Arrays.asList("active", "A", "pending", "B")));
        }

        @Test
        void testAnyOfAllEqualRejectsMixedEntitiesAndMapsInEitherOrder() {
            final Account account = new Account().setId(3L);
            final Map<String, Object> props = new LinkedHashMap<>();
            props.put("id", 4L);

            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(props, account)));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(account, props)));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(account, props), Arrays.asList("id")));
        }

        @Test
        void testAnyOfAllEqualWithSelectProps_NullEntityIgnored() {
            final Account account = new Account().setId(29L).setFirstName("Alex");

            final Or condition = Filters.anyOfAllEqual(Arrays.asList(null, account, null), Arrays.asList("id", "firstName"));

            assertEquals(1, condition.conditions().size());
            assertEquals(2, condition.parameters().size());
        }

        @Test
        void testAnyOfAllEqualHomogeneousAndHeterogeneousEntities() {
            // Homogeneous entities share one resolved BeanInfo/PropInfo[] snapshot.
            final Account a1 = new Account().setId(1L).setFirstName("Ada");
            final Account a2 = new Account().setId(2L).setFirstName("Grace");
            final Account a3 = new Account().setId(3L).setFirstName("Alan");

            final Or homogeneous = Filters.anyOfAllEqual(Arrays.asList(a1, a2, a3), Arrays.asList("id", "firstName"));
            assertEquals(3, homogeneous.conditions().size());
            assertEquals(Arrays.asList(1L, "Ada", 2L, "Grace", 3L, "Alan"), homogeneous.parameters());

            // Heterogeneous runtime bean classes resolve per-class metadata and read each row through its own class.
            final NamedBeanA beanA = new NamedBeanA("alpha");
            final NamedBeanB beanB = new NamedBeanB("beta");
            final NamedBeanA beanA2 = new NamedBeanA("gamma");

            final Or heterogeneous = Filters.anyOfAllEqual(Arrays.asList(beanA, beanB, beanA2), Collections.singletonList("name"));
            assertEquals(3, heterogeneous.conditions().size());
            assertEquals(Arrays.asList("alpha", "beta", "gamma"), heterogeneous.parameters());

            // Single-arg overload with heterogeneous runtime classes sharing the first class's selectable properties.
            final Or singleArgHetero = Filters.anyOfAllEqual(Arrays.asList(beanA, beanB));
            assertEquals(Arrays.asList("alpha", "beta"), singleArgHetero.parameters());

            // An unreadable property on a later distinct runtime class must fail before invoking any getter on earlier rows.
            final CountingBean counting = new CountingBean();
            assertThrows(IllegalArgumentException.class,
                    () -> Filters.anyOfAllEqual(Arrays.asList(counting, new NoSelectableProperty()), Collections.singletonList("name")));
            assertEquals(0, counting.reads);

            // Nested paths use a resolved chain of property readers for each bean class.
            final NestedOwnerBean owner1 = new NestedOwnerBean(new NamedBeanA("nested1"));
            final NestedOwnerBean owner2 = new NestedOwnerBean(new NamedBeanA("nested2"));
            final Or nestedOr = Filters.anyOfAllEqual(Arrays.asList(owner1, owner2), Collections.singletonList("child.name"));
            assertEquals(Arrays.asList("nested1", "nested2"), nestedOr.parameters());
            assertEquals(Collections.singletonList("nested1"), Filters.allEqual(owner1, Collections.singletonList("child.name")).parameters());
        }

        // Mixing entities and property maps names the actual rule rather than a nonexistent map overload.
        @Test
        void testAnyOfAllEqualMixedEntitiesAndMapsMessage() {
            final Account account = new Account().setId(9L);
            final Map<String, Object> props = Map.of("id", 1);

            final String mixed = assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(account, props))).getMessage();
            assertTrue(mixed.contains("cannot be mixed"), mixed);
            assertTrue(mixed.contains("when the first non-null element is an entity"), mixed);

            final String withPropNames = assertThrows(IllegalArgumentException.class,
                    () -> Filters.anyOfAllEqual(Arrays.asList(account, props), Arrays.asList("id"))).getMessage();
            assertTrue(withPropNames.contains("anyOfAllEqual(Collection)"), withPropNames);
        }

        @Test
        void testSparseMapRowsAreCompactedWithoutChangingCallerOrderOrContents() {
            final List<Map<String, Integer>> rows = Arrays.asList(null, Map.of("id", 7), null, null, Map.of("id", 9), null);
            final Or condition = Filters.anyOfAllEqual(rows);

            assertEquals(List.of(7, 9), condition.parameters());
            assertEquals(2, condition.conditions().size());
            assertEquals(Arrays.asList(null, Map.of("id", 7), null, null, Map.of("id", 9), null), rows);
        }

        @Test
        void testShrinkingMapNamesTheRowArgument() {
            // Shrinking live Map inside anyOfAllEqual reports entitiesOrPropMaps rather than 'props'.
            final Map<String, Object> shrinkingMap = new AbstractMap<>() {
                private int calls;

                @Override
                public Set<Entry<String, Object>> entrySet() {
                    return calls++ == 0 ? Collections.singleton(new SimpleImmutableEntry<>("a", 1)) : Collections.emptySet();
                }

                @Override
                public boolean isEmpty() {
                    return false;
                }

                @Override
                public int size() {
                    return 1;
                }
            };
            shrinkingMap.entrySet(); // consume first call so entrySet() yields empty inside equalConditions
            final IllegalArgumentException shrinkErr = assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(shrinkingMap)));
            assertEquals("Map elements of entitiesOrPropMaps must not be empty", shrinkErr.getMessage());
        }

        @Test
        void testInvalidFirstBeanTakesPrecedenceOverMixedRowValidation() {
            // AnyOfAllEqual(Collection) validates rows[0] bean metadata first and rejects mixed entity + Map rows before calling getters.
            final IllegalArgumentException nonBeanErr = assertThrows(IllegalArgumentException.class,
                    () -> Filters.anyOfAllEqual(List.of("notABean", Map.of("id", 1))));
            assertTrue(nonBeanErr.getMessage().contains("Not a bean class"), nonBeanErr.getMessage());
            final IllegalArgumentException mixedErr = assertThrows(IllegalArgumentException.class,
                    () -> Filters.anyOfAllEqual(List.of(new Account(), Map.of("id", 1))));
            assertTrue(mixedErr.getMessage().contains("mixed"), mixedErr.getMessage());
        }

        @Test
        void testEntityAndPropertyValidationRetainTheirPrecedence() {
            assertEquals("All specified entities/maps are null.",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, null))).getMessage());
            assertEquals("All specified entities are null.",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, null), null)).getMessage());
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(), null)).getMessage().contains("entities"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(new Row(1), Map.of("id", 2)), null)).getMessage()
                    .contains("maps require the map overload"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(new NoProperties(), Map.of("id", 2)))).getMessage()
                    .contains("NoProperties"));
        }

        @Test
        void testBothOverloadsSnapshotExternalRowsOnce() {
            final SnapshotCollection<Object> inferredRows = new SnapshotCollection<>(Arrays.asList(null, new Row(7), null));
            final SnapshotCollection<Object> explicitRows = new SnapshotCollection<>(Arrays.asList(null, new Row(7), null));
            final SnapshotCollection<String> names = new SnapshotCollection<>(List.of("id"));

            assertEquals(List.of(7), Filters.anyOfAllEqual(inferredRows).parameters());
            assertEquals(List.of(7), Filters.anyOfAllEqual(explicitRows, names).parameters());
            assertEquals(1, inferredRows.snapshots);
            assertEquals(1, explicitRows.snapshots);
            assertEquals(1, names.snapshots);
        }

        @Test
        void testEveryRowsMetadataIsCheckedBeforeAnyGetter() {
            final AtomicInteger reads = new AtomicInteger();
            final Row first = new Row(7);
            first.onRead = reads::incrementAndGet;
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, first, null, new MissingId()), List.of("id")));
            assertEquals(0, reads.get());
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, first, null, Map.of("id", 9))));
            assertEquals(0, reads.get());
            assertEquals(List.of(7), Filters.anyOfAllEqual(List.of(first), List.of("id")).parameters());
            assertEquals(1, reads.get());
        }

        @Test
        void testGetterCallbacksCannotChangeOwnedRowAndNameSnapshots() {
            final List<Object> rows = new ArrayList<>();
            final List<String> names = new ArrayList<>(List.of("id"));
            final Row first = new Row(7);
            first.onRead = () -> {
                rows.clear();
                rows.add(Map.of("invalid", 1));
                names.clear();
                names.add("missing");
            };
            rows.add(first);
            rows.add(null);
            rows.add(new OtherRow(9));

            assertEquals(List.of(7, 9), Filters.anyOfAllEqual(rows, names).parameters());
            assertEquals(List.of("missing"), names);
        }

        @Test
        void testSparseEntityBatchesPreserveOrderAndMixedRuntimeClasses() {
            final List<Object> rows = new ArrayList<>(Collections.nCopies(65_536, null));
            rows.set(17, new Row(7));
            rows.set(65_535, new OtherRow(9));

            final Or inferred = Filters.anyOfAllEqual(rows);
            final Or explicit = Filters.anyOfAllEqual(rows, List.of("id"));
            assertEquals(List.of(7, 9), inferred.parameters());
            assertEquals(inferred.parameters(), explicit.parameters());
            assertEquals(inferred.toString(), explicit.toString());
            assertNull(rows.get(0));
        }
    }

    @Nested
    class ComparisonPairs {

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.landawn.abacus.query.FiltersTest#comparisonPairConditions")
        void testComparisonPairFactoriesUseExpectedOperators(final String name, final And condition, final Operator lowerOp, final Operator upperOp) {
            assertNotNull(condition);
            assertEquals(2, condition.conditions().size());
            assertEquals(lowerOp, condition.conditions().get(0).operator());
            assertEquals(upperOp, condition.conditions().get(1).operator());
        }

        @ParameterizedTest(name = "{0} (parameterized)")
        @MethodSource("com.landawn.abacus.query.FiltersTest#comparisonPairParameterizedConditions")
        void testParameterizedComparisonPairFactoriesUseExpectedOperators(final String name, final And condition, final Operator lowerOp,
                final Operator upperOp) {
            assertNotNull(condition);
            assertEquals(2, condition.conditions().size());
            assertEquals(lowerOp, condition.conditions().get(0).operator());
            assertEquals(upperOp, condition.conditions().get(1).operator());
        }
    }

    @Nested
    class EntityIds {

        @Test
        void testIdToCond() {
            final EntityId entityId = EntityId.of("userId", 1, "orderId", 100);

            final And condition = Filters.idToCond(entityId);

            assertEquals(Operator.AND, condition.operator());
            assertEquals(2, condition.conditions().size());
            assertEquals(2, condition.parameters().size());
            assertTrue(condition.parameters().containsAll(Arrays.asList(1, 100)));
        }

        @Test
        void testIdToCond_SingleProperty() {
            final EntityId entityId = EntityId.of("userId", 1);

            final And condition = Filters.idToCond(entityId);

            assertEquals(1, condition.conditions().size());
            assertEquals(Arrays.asList(1), condition.parameters());
        }

        @Test
        void testIdToCond_NullEntityId() {
            assertThrows(IllegalArgumentException.class, () -> Filters.idToCond((EntityId) null));
        }

        @Test
        void testIdToCond_Collection() {
            final List<EntityId> entityIds = Arrays.asList(EntityId.of("userId", 1, "orderId", 100), EntityId.of("userId", 2, "orderId", 200));

            final Or condition = Filters.idToCond(entityIds);

            assertEquals(Operator.OR, condition.operator());
            assertEquals(2, condition.conditions().size());
            assertEquals(4, condition.parameters().size());
            assertTrue(condition.parameters().containsAll(Arrays.asList(1, 100, 2, 200)));
        }

        @Test
        void testIdToCond_CollectionEmpty() {
            assertThrows(IllegalArgumentException.class, () -> Filters.idToCond(Arrays.<EntityId> asList()));
        }

        @Test
        void testId2Cond() {
            final EntityId entityId = EntityId.of("userId", 1, "orderId", 100);

            final And condition = Filters.id2Cond(entityId);

            assertEquals(Operator.AND, condition.operator());
            assertEquals(2, condition.conditions().size());
            assertEquals(2, condition.parameters().size());
            assertTrue(condition.parameters().containsAll(Arrays.asList(1, 100)));
        }

        @Test
        void testId2Cond_SingleProperty() {
            final EntityId entityId = EntityId.of("userId", 1);

            final And condition = Filters.id2Cond(entityId);

            assertEquals(1, condition.conditions().size());
            assertEquals(Arrays.asList(1), condition.parameters());
        }

        @Test
        void testId2Cond_ThreeProperties() {
            final EntityId entityId = EntityId.of("tenantId", 1, "userId", 2, "orderId", 3);

            final And condition = Filters.id2Cond(entityId);

            assertEquals(3, condition.conditions().size());
            assertTrue(condition.parameters().containsAll(Arrays.asList(1, 2, 3)));
        }

        @Test
        void testId2Cond_NullEntityId() {
            assertThrows(IllegalArgumentException.class, () -> Filters.id2Cond((EntityId) null));
        }

        @Test
        void testId2Cond_Collection() {
            final List<EntityId> entityIds = Arrays.asList(EntityId.of("userId", 1, "orderId", 100), EntityId.of("userId", 2, "orderId", 200));

            final Or condition = Filters.id2Cond(entityIds);

            assertEquals(Operator.OR, condition.operator());
            assertEquals(2, condition.conditions().size());
            assertEquals(4, condition.parameters().size());
            assertTrue(condition.parameters().containsAll(Arrays.asList(1, 100, 2, 200)));
        }

        @Test
        void testId2Cond_CollectionEmpty() {
            assertThrows(IllegalArgumentException.class, () -> Filters.id2Cond(Arrays.<EntityId> asList()));
        }

        @Test
        void testIdCollectionFactoryConsumesInputInOnePass() {
            final Collection<EntityId> entityIds = collectionWithUnstableSize(EntityId.of("id", 1), EntityId.of("id", 2));

            final Or condition = Filters.idToCond(entityIds);

            assertEquals(2, condition.conditions().size());
            assertEquals(Arrays.asList(1, 2), condition.parameters());
        }

        @Test
        void testIdCollectionIsCapturedBeforeValidatingValues() {
            final List<EntityId> ids = new ArrayList<>();
            ids.add(EntityId.of("created", new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    if (ids.size() == 2) {
                        ids.removeLast();
                    }
                    return super.literal();
                }
            }));
            ids.add(EntityId.of("id", 42));

            final Or condition = Filters.idToCond(ids);
            assertEquals(1, ids.size());
            assertEquals(2, condition.conditions().size());
            assertEquals(List.of(42), condition.parameters());
            assertSql("SELECT * FROM t WHERE (created = CURRENT_DATE) OR (id = ?)", List.of(42), Dsl.PSC.select("*").from("t").where(condition).build());
        }

        @Test
        void testIdCollectionWithOneCompositeIdKeepsBothKeysInOrder() {
            final List<EntityId> ids = new ArrayList<>(List.of(EntityId.of("region", 7, "accountId", 2)));
            final Or condition = Filters.idToCond(ids);
            ids.clear();

            assertEquals(1, condition.conditions().size());
            assertEquals(List.of(2, 7), condition.parameters());
            assertThrows(UnsupportedOperationException.class, () -> condition.conditions().clear());
            assertSql("SELECT * FROM users WHERE (account_id = ?) AND (region = ?)", List.of(2, 7), Dsl.PSC.select("*").from("users").where(condition).build());
        }

        @Test
        void testIdFactoryValidatesCustomImplementationsLikePropertyMaps() {
            for (final Set<?> entries : List.of(Collections.singleton(null), Set.of(Map.entry(1, "value")))) {
                final EntityId id = (EntityId) Proxy.newProxyInstance(EntityId.class.getClassLoader(), new Class<?>[] { EntityId.class },
                        (proxy, method, args) -> switch (method.getName()) {
                            case "entrySet" -> entries;
                            case "size" -> entries.size();
                            default -> throw new AssertionError(method);
                        });
                assertThrows(IllegalArgumentException.class, () -> Filters.idToCond(id));
            }
        }
    }

    @Nested
    class OperandSnapshots {

        @Test
        void testDeferredMapBindingsPreserveRowOrderAndSnapshotPlainValues() {
            final byte[] payload = { 42 };
            final var expression = new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    payload[0] = 99;
                    return super.literal();
                }
            };
            final var condition = Filters.anyOfAllEqual(List.of(Map.of("createdAt", expression), Map.of("payload", payload),
                    Map.of("updatedAt", Filters.expr("CURRENT_TIMESTAMP")), Map.of("id", 7)));
            assertEquals(99, payload[0]);
            final var result = Dsl.PSC.renderCondition(condition).build();
            assertEquals("(created_at = CURRENT_DATE) OR (payload = ?) OR (updated_at = CURRENT_TIMESTAMP) OR (id = ?)", result.query());
            assertEquals(2, result.parameters().size());
            assertArrayEquals(new byte[] { 42 }, (byte[]) result.parameters().get(0));
            assertEquals(7, result.parameters().get(1));
        }

        @Test
        void testIdBatchesCaptureLaterBindingsBeforeOperandCallbacks() {
            final Map<String, Object> later = new LinkedHashMap<>(Map.of("tenantId", 42));
            final EntityId first = EntityId.of("createdAt", replacingExpression(later));
            final EntityId second = (EntityId) Proxy.newProxyInstance(EntityId.class.getClassLoader(), new Class<?>[] { EntityId.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "entrySet" -> later.entrySet();
                        default -> throw new AssertionError(method);
                    });
            final var condition = Filters.idToCond(List.of(first, second));
            assertEquals(99, later.get("tenantId"));
            assertEquals(List.of(42), condition.parameters());
        }

        @Test
        void testMapBatchesCaptureLaterBindingsBeforeOperandCallbacks() {
            final Map<String, Object> later = new LinkedHashMap<>();
            later.put("tenantId", 42);
            later.put("optional", null);
            final Map<String, Object> first = new LinkedHashMap<>();
            first.put("id", 8);
            first.put("createdAt", replacingExpression(later));

            final var condition = Filters.anyOfAllEqual(Arrays.asList(Map.of("id", 7), null, first, later, Map.of("id", 9)));
            assertEquals(99, later.get("tenantId"));
            assertEquals(4, condition.conditions().size());
            assertEquals(List.of(7, 8, 42, 9), condition.parameters());
            assertTrue(condition.toString().contains("optional IS NULL"));
        }

        @Test
        void testMixedRowSnapshotsMutableOperandsBeforeExpressionCallbacks() {
            final Calendar calendar = new GregorianCalendar();
            calendar.setTimeInMillis(1_000L);
            final Object[] array = { new Date(2_000L) };
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", 7);
            row.put("computed", new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    calendar.setTimeInMillis(9_999L);
                    array[0] = "mutated";
                    return super.literal();
                }
            });
            row.put("timestamp", calendar);
            row.put("payload", array);
            row.put("optional", null);

            final var condition = Filters.allEqual(row);
            assertEquals("mutated", array[0]);
            assertEquals(9_999L, calendar.getTimeInMillis());
            final List<Object> params = condition.parameters();
            assertEquals(3, params.size());
            assertEquals(7, params.get(0));
            assertEquals(1_000L, ((Calendar) params.get(1)).getTimeInMillis());
            assertEquals(new Date(2_000L), ((Object[]) params.get(2))[0]);
        }

        @Test
        void testBatchesDeferCustomDateCalendarAndObjectArrayCallbacksUntilLaterRowsAreCaptured() {
            final Map<String, Object> laterForDate = new LinkedHashMap<>(Map.of("tenantId", 10));
            final Date mutatingDate = new Date(1_000L) {
                @Override
                public Object clone() {
                    laterForDate.put("tenantId", 99);
                    return super.clone();
                }
            };
            final var dateCond = Filters.anyOfAllEqual(List.of(Map.of("d", mutatingDate), laterForDate));
            assertEquals(99, laterForDate.get("tenantId"));
            assertEquals(10, dateCond.parameters().get(1));

            final Map<String, Object> laterForCalendar = new LinkedHashMap<>(Map.of("tenantId", 20));
            final Calendar mutatingCalendar = new GregorianCalendar() {
                @Override
                public Object clone() {
                    laterForCalendar.put("tenantId", 99);
                    return super.clone();
                }
            };
            final var calCond = Filters.anyOfAllEqual(List.of(Map.of("c", mutatingCalendar), laterForCalendar));
            assertEquals(99, laterForCalendar.get("tenantId"));
            assertEquals(20, calCond.parameters().get(1));

            final Map<String, Object> laterForArray = new LinkedHashMap<>(Map.of("tenantId", 30));
            final Date nestedMutatingDate = new Date(2_000L) {
                @Override
                public Object clone() {
                    laterForArray.put("tenantId", 99);
                    return super.clone();
                }
            };
            final EntityId firstId = EntityId.of("arr", new Object[] { nestedMutatingDate });
            final EntityId secondId = (EntityId) Proxy.newProxyInstance(EntityId.class.getClassLoader(), new Class<?>[] { EntityId.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "entrySet" -> laterForArray.entrySet();
                        default -> throw new AssertionError(method);
                    });
            final var arrayIdCond = Filters.idToCond(List.of(firstId, secondId));
            assertEquals(99, laterForArray.get("tenantId"));
            assertEquals(30, arrayIdCond.parameters().get(1));
        }

        @Test
        void testBatchesSnapshotMutableDateCalendarArrayValuesAndFlushWhenFinalRowHasCallback() {
            final Date date = new Date(1_000L);
            final Calendar calendar = Calendar.getInstance();
            calendar.setTimeInMillis(2_000L);
            final Object[] array = { new Date(3_000L) };

            final Map<String, Object> middle = new LinkedHashMap<>();
            middle.put("d", date);
            middle.put("c", calendar);
            middle.put("a", array);

            final SqlExpression mutator = new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    date.setTime(9_999L);
                    calendar.setTimeInMillis(8_888L);
                    ((Date) array[0]).setTime(7_777L);
                    array[0] = "mutated";
                    return super.literal();
                }
            };

            // Both the first row and the final row carry expression callbacks so the trailing flush path runs too.
            final var mapCondition = Filters.anyOfAllEqual(List.of(Map.of("t1", mutator), middle, Map.of("t2", Filters.expr("CURRENT_TIMESTAMP"))));
            assertEquals(9_999L, date.getTime());
            assertEquals(8_888L, calendar.getTimeInMillis());
            assertEquals("mutated", array[0]);

            final List<Object> mapParams = mapCondition.parameters();
            assertEquals(3, mapParams.size());
            assertEquals(new Date(1_000L), mapParams.get(0));
            assertEquals(2_000L, ((Calendar) mapParams.get(1)).getTimeInMillis());
            assertEquals(new Date(3_000L), ((Object[]) mapParams.get(2))[0]);

            final Date idDate = new Date(4_000L);
            final Calendar idCalendar = Calendar.getInstance();
            idCalendar.setTimeInMillis(5_000L);
            final Object[] idArray = { new Date(6_000L) };
            final SqlExpression idMutator = new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    idDate.setTime(11_111L);
                    idCalendar.setTimeInMillis(22_222L);
                    ((Date) idArray[0]).setTime(33_333L);
                    idArray[0] = "mutated";
                    return super.literal();
                }
            };
            final EntityId first = EntityId.of("t1", idMutator);
            final EntityId second = EntityId.of("k1", idDate, "k2", idCalendar, "k3", idArray);
            final EntityId last = EntityId.of("t2", Filters.expr("CURRENT_TIMESTAMP"));
            final var idCondition = Filters.idToCond(List.of(first, second, last));
            final List<Object> idParams = idCondition.parameters();
            assertEquals(3, idParams.size());
            assertEquals(new Date(4_000L), idParams.get(0));
            assertEquals(5_000L, ((Calendar) idParams.get(1)).getTimeInMillis());
            assertEquals(new Date(6_000L), ((Object[]) idParams.get(2))[0]);
        }

        @Test
        void testBatchesSnapshotObjectArraysContainingConditionsBeforeEarlierCallbacks() {
            final Date mapDate = new Date(1_000L);
            final SqlExpression mapElemExpr = SqlExpression.of("x");
            final Object[] mapArray = { mapElemExpr, mapDate };
            final SqlExpression mapMutator = new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    mapDate.setTime(9_999L);
                    mapArray[0] = "mutated";
                    return super.literal();
                }
            };

            final var mapCondition = Filters.anyOfAllEqual(List.of(Map.of("t", mapMutator), Map.of("arr", mapArray)));
            assertEquals("mutated", mapArray[0]);
            assertEquals(9_999L, mapDate.getTime());
            final Object[] mapCaptured = (Object[]) mapCondition.parameters().get(0);
            assertEquals(mapElemExpr, mapCaptured[0]);
            assertEquals(new Date(1_000L), mapCaptured[1]);

            final Date idDate = new Date(2_000L);
            final SqlExpression idElemExpr = SqlExpression.of("y");
            final Object[] idArray = { idElemExpr, idDate };
            final SqlExpression idMutator = new SqlExpression("CURRENT_DATE") {
                @Override
                public String literal() {
                    idDate.setTime(8_888L);
                    idArray[0] = "mutated";
                    return super.literal();
                }
            };

            final var idCondition = Filters.idToCond(List.of(EntityId.of("t", idMutator), EntityId.of("arr", idArray)));
            assertEquals("mutated", idArray[0]);
            assertEquals(8_888L, idDate.getTime());
            final Object[] idCaptured = (Object[]) idCondition.parameters().get(0);
            assertEquals(idElemExpr, idCaptured[0]);
            assertEquals(new Date(2_000L), idCaptured[1]);

            // An Object[] containing a Condition alongside a custom Date subclass must still defer the custom Date callback.
            final Map<String, Object> laterForMixedArray = new LinkedHashMap<>(Map.of("tenantId", 40));
            final Date customDate = new Date(3_000L) {
                @Override
                public Object clone() {
                    laterForMixedArray.put("tenantId", 99);
                    return super.clone();
                }
            };
            final var mixedCond = Filters.anyOfAllEqual(List.of(Map.of("arr", new Object[] { SqlExpression.of("z"), customDate }), laterForMixedArray));
            assertEquals(99, laterForMixedArray.get("tenantId"));
            assertEquals(40, mixedCond.parameters().get(1));
        }

        @Test
        void testCalendarCopiesWaitForAllEntriesAndDoNotInspectCustomZones() {
            final GregorianCalendar nullTzCalendar = new GregorianCalendar();
            nullTzCalendar.setTimeZone(null);

            // A malformed later row must be detected before Calendar.clone() fails on its null zone.
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(Map.of("c", nullTzCalendar), Map.of())));
            assertThrows(IllegalArgumentException.class, () -> Filters.idToCond(Arrays.asList(EntityId.of("c", nullTzCalendar), null)));
            assertThrows(NullPointerException.class, () -> Filters.anyOfAllEqual(List.of(Map.of("c", nullTzCalendar), Map.of("id", 1))));
            assertThrows(NullPointerException.class, () -> Filters.idToCond(List.of(EntityId.of("c", nullTzCalendar), EntityId.of("id", 1))));

            final Map<String, Object> later = new LinkedHashMap<>(Map.of("tenantId", 50));
            final Calendar customTzCalendar = new GregorianCalendar() {
                @Override
                public TimeZone getTimeZone() {
                    later.put("tenantId", 99);
                    return super.getTimeZone();
                }
            };
            final var cond = Filters.anyOfAllEqual(List.of(Map.of("c", customTzCalendar), later));
            assertEquals(50, cond.parameters().get(1));
            assertEquals(50, later.get("tenantId"));
        }

        @Test
        @ResourceLock(Resources.TIME_ZONE)
        void testSharedDefaultTimeZoneCloneCannotReplaceALaterBinding() {
            final Map<String, Object> later = new LinkedHashMap<>();
            final TimeZone original = TimeZone.getDefault();
            final GregorianCalendar direct;
            final GregorianCalendar nested;
            try {
                TimeZone.setDefault(new SimpleTimeZone(0, "Test/Shared") {
                    @Override
                    public Object clone() {
                        later.replace("tenantId", 99);
                        return super.clone();
                    }
                });
                // The no-arg constructor shares the default zone until getTimeZone() clones it.
                direct = new GregorianCalendar();
                nested = new GregorianCalendar();
            } finally {
                TimeZone.setDefault(original);
            }

            later.put("tenantId", 42);
            final var maps = Filters.anyOfAllEqual(List.of(Map.of("createdAt", direct), later));
            assertEquals(42, maps.parameters().get(1));
            // Calendar.clone() can keep sharing the zone. Reading the original must still trigger its first clone.
            assertEquals(42, later.get("tenantId"));
            direct.getTimeZone();
            assertEquals(99, later.get("tenantId"));

            later.clear();
            later.put("events", new Object[] { new Object[] { nested } });
            later.put("tenantId", 43);
            final var single = Filters.allEqual(later);
            assertEquals(43, single.parameters().get(1));
            assertEquals(43, later.get("tenantId"));
            nested.getTimeZone();
            assertEquals(99, later.get("tenantId"));

            // With a private zone, Calendar.clone() itself now invokes the callback.
            later.clear();
            later.put("tenantId", 44);
            final var privateZone = Filters.anyOfAllEqual(List.of(Map.of("createdAt", direct), later));
            assertEquals(99, later.get("tenantId"));
            assertEquals(44, privateZone.parameters().get(1));
        }
    }

    @Nested
    class ComparisonOperators {

        @Test
        void testNotEqual() {
            NotEqual notEqual = Filters.notEqual("status", "deleted");
            assertNotNull(notEqual);
            assertEquals("status", notEqual.propName());
            assertEquals("deleted", notEqual.propValue());
        }

        @Test
        void testNotEqualWithNullRendersIsNotNull() {
            // CRITICAL: notEqual(prop, null) MUST render as "prop IS NOT NULL"
            NotEqual ne = Filters.notEqual("col", null);
            assertTrue(ne.toString().contains("IS NOT NULL"), "notEqual(c, null) should render as IS NOT NULL but was: " + ne.toString());
        }

        @Test
        void testNotEqualWithoutValue() {
            NotEqual ne = Filters.notEqual("status");
            assertNotNull(ne);
        }

        @Test
        void testNe() {
            NotEqual ne = Filters.ne("status", "inactive");
            assertNotNull(ne);
            assertEquals("status", ne.propName());
        }

        @Test
        void testNePlaceholderAndCollectionJunctionRenderOrderedBindings() {
            final Junction junction = Filters.junction(Operator.AND, List.of(Filters.ne("status"), Filters.eq("id", 7)));
            final AbstractQueryBuilder.SP result = Dsl.PSC.renderCondition(junction).build();
            assertEquals("(status != ?) AND (id = ?)", result.query());
            assertEquals(List.of(7), result.parameters());
        }

        @Test
        void testGreaterThan() {
            GreaterThan gt = Filters.greaterThan("age", 18);
            assertNotNull(gt);
            assertEquals("age", gt.propName());
            assertEquals(Integer.valueOf(18), gt.propValue());
        }

        @Test
        void testGreaterThanWithoutValue() {
            GreaterThan gt = Filters.greaterThan("value");
            assertNotNull(gt);
        }

        @Test
        void testGt() {
            GreaterThan gt = Filters.gt("score", 90);
            assertNotNull(gt);
            assertEquals("score", gt.propName());
        }

        @Test
        void testGreaterThanOrEqual() {
            GreaterThanOrEqual ge = Filters.greaterThanOrEqual("age", 21);
            assertNotNull(ge);
            assertEquals("age", ge.propName());
        }

        @Test
        void testGreaterThanOrEqualWithoutValue() {
            GreaterThanOrEqual ge = Filters.greaterThanOrEqual("count");
            assertNotNull(ge);
        }

        @Test
        void testGe() {
            GreaterThanOrEqual ge = Filters.ge("score", 80);
            assertNotNull(ge);
        }

        @Test
        void testLessThan() {
            LessThan lt = Filters.lessThan("age", 65);
            assertNotNull(lt);
            assertEquals("age", lt.propName());
        }

        @Test
        void testLessThanWithoutValue() {
            LessThan lt = Filters.lessThan("limit");
            assertNotNull(lt);
        }

        @Test
        void testLt() {
            LessThan lt = Filters.lt("temperature", 100);
            assertNotNull(lt);
        }

        @Test
        void testLessThanOrEqual() {
            LessThanOrEqual le = Filters.lessThanOrEqual("age", 60);
            assertNotNull(le);
            assertEquals("age", le.propName());
        }

        @Test
        void testLessThanOrEqualWithoutValue() {
            LessThanOrEqual le = Filters.lessThanOrEqual("maximum");
            assertNotNull(le);
        }

        @Test
        void testLe() {
            LessThanOrEqual le = Filters.le("price", 1000);
            assertNotNull(le);
        }
    }

    @Nested
    class Ranges {

        @Test
        void testBetween() {
            Between between = Filters.between("age", 18, 65);
            assertNotNull(between);
            assertEquals("age", between.propName());
            assertEquals(Integer.valueOf(18), between.minValue());
            assertEquals(Integer.valueOf(65), between.maxValue());
        }

        @Test
        void testBetweenParameterizedRenderedWithTwoPlaceholders() {
            Between b = Filters.between("col");
            // Should produce "col BETWEEN ? AND ?" (both placeholders are QME Expressions)
            String s = b.toString();
            assertTrue(s.contains("BETWEEN ? AND ?"), "Expected 'BETWEEN ? AND ?' but got: " + s);
        }

        @Test
        void testBetweenWithMinGreaterThanMaxRendersAsIs() {
            // No swapping; documented behavior: rendered as-is, even when min > max.
            Between b = Filters.between("col", 100, 1);
            String s = b.toString();
            assertTrue(s.contains("100"));
            assertTrue(s.contains("1"));
            // min is rendered before max regardless of value order
            assertTrue(s.indexOf("100") < s.indexOf(" AND "));
        }

        @Test
        void testNotBetween() {
            NotBetween notBetween = Filters.notBetween("age", 0, 17);
            assertNotNull(notBetween);
            assertEquals("age", notBetween.propName());
        }

        @Test
        void testNotBetweenWithoutValues() {
            NotBetween notBetween = Filters.notBetween("price");
            assertNotNull(notBetween);
        }
    }

    @Nested
    class Patterns {

        @Test
        void testLike() {
            Like like = Filters.like("name", "%John%");
            assertNotNull(like);
            assertEquals("name", like.propName());
        }

        @Test
        void testLikeObjectOperandsAndVarargsIn() {
            SubQuery subQuery = Filters.subQuery("SELECT pattern FROM patterns");
            assertEquals(subQuery, Filters.like("name", subQuery).propValue());
            SqlExpression expression = Filters.expr("LOWER(pattern)");
            assertEquals(expression, Filters.notLike("name", expression).propValue());
            assertEquals(Arrays.asList("NEW", "OPEN"), Filters.in("status", "NEW", "OPEN").parameters());
            assertEquals(Arrays.asList("CLOSED", "DELETED"), Filters.notIn("status", "CLOSED", "DELETED").parameters());
        }

        @Test
        void testLikeWithoutValue() {
            Like like = Filters.like("name");
            assertNotNull(like);
        }

        @Test
        void testNotLike() {
            NotLike notLike = Filters.notLike("name", "%test%");
            assertNotNull(notLike);
        }

        @Test
        void testNotLikeWithoutValue() {
            NotLike notLike = Filters.notLike("email");
            assertNotNull(notLike);
        }

        @Test
        void testNullValueOperandRejectedByOrderingAndLikeFactories() {
            // D1 / D3 / D4: null is only meaningful for =, !=, IS and IS NOT
            assertEquals("a IS NULL", Filters.equal("a", null).toString());
            assertEquals("a IS NOT NULL", Filters.notEqual("a", null).toString());
            assertEquals("a IS NULL", Filters.binary("a", Operator.EQUAL, null).toString());

            assertThrows(IllegalArgumentException.class, () -> Filters.greaterThan("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.gt("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.greaterThanOrEqual("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.ge("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.lessThan("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.lt("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.lessThanOrEqual("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.le("age", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.like("email", (String) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.like("email", (Object) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notLike("email", (String) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notLike("email", (Object) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.gtAndLt("age", null, 5));
            assertThrows(IllegalArgumentException.class, () -> Filters.geAndLt("age", 1, null));
            assertThrows(IllegalArgumentException.class, () -> Filters.geAndLe("age", null, 5));
            assertThrows(IllegalArgumentException.class, () -> Filters.gtAndLe("age", 1, null));
            assertThrows(IllegalArgumentException.class, () -> Filters.between("age", null, 5));
            assertThrows(IllegalArgumentException.class, () -> Filters.notBetween("age", 1, null));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("age", Operator.GREATER_THAN, null));

            // D7: an ordinary predicate is not a value operand either
            assertThrows(IllegalArgumentException.class, () -> Filters.equal("a", Filters.equal("b", 1)));
            assertThrows(IllegalArgumentException.class, () -> Filters.gt("a", Filters.isNull("b")));
            assertThrows(IllegalArgumentException.class, () -> Filters.like("a", Filters.any(Filters.subQuery("SELECT 1"))));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("x", Filters.equal("a", 1)));
        }

        @Test
        void testNullLikePatternReportsTheSameMessageAcrossTheLikeFamily() {
            final String likeMessage = assertThrows(IllegalArgumentException.class, () -> Filters.like("x", (String) null)).getMessage();
            assertEquals(likeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.like("x", (Object) null)).getMessage());
            assertEquals(likeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.contains("x", null)).getMessage());
            assertEquals(likeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.startsWith("x", null)).getMessage());
            assertEquals(likeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.endsWith("x", null)).getMessage());

            final String notLikeMessage = assertThrows(IllegalArgumentException.class, () -> Filters.notLike("x", (String) null)).getMessage();
            assertEquals(notLikeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.notLike("x", (Object) null)).getMessage());
            assertEquals(notLikeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.notContains("x", null)).getMessage());
            assertEquals(notLikeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.notStartsWith("x", null)).getMessage());
            assertEquals(notLikeMessage, assertThrows(IllegalArgumentException.class, () -> Filters.notEndsWith("x", null)).getMessage());

            assertTrue(likeMessage.contains("LIKE") && !likeMessage.contains("NOT LIKE"), likeMessage);
            assertTrue(notLikeMessage.contains("NOT LIKE"), notLikeMessage);

            // An invalid name is still reported first.
            final String nameMessage = assertThrows(IllegalArgumentException.class, () -> Filters.like(" ", "a%")).getMessage();
            assertEquals(nameMessage, assertThrows(IllegalArgumentException.class, () -> Filters.contains(" ", null)).getMessage());
            assertEquals(nameMessage, assertThrows(IllegalArgumentException.class, () -> Filters.notEndsWith(" ", null)).getMessage());
        }

        @Test
        void testLikeWildcardsPlacement() {
            // contains: %v% on both sides
            assertEquals("%foo%", Filters.contains("c", "foo").propValue());
            // notContains: %v% on both sides
            assertEquals("%foo%", Filters.notContains("c", "foo").propValue());
            // startsWith: v%
            assertEquals("foo%", Filters.startsWith("c", "foo").propValue());
            // notStartsWith: v%
            assertEquals("foo%", Filters.notStartsWith("c", "foo").propValue());
            // endsWith: %v
            assertEquals("%foo", Filters.endsWith("c", "foo").propValue());
            // notEndsWith: %v
            assertEquals("%foo", Filters.notEndsWith("c", "foo").propValue());
        }

        // The contains/startsWith/endsWith family reports an invalid name with the same message as the Like/NotLike constructors.
        @Test
        void testPatternHelpersRejectInvalidNamesLikeTheConstructors() {
            for (final String bad : List.of("/* c */", "a /*", " ")) {
                final String expected = assertThrows(IllegalArgumentException.class, () -> Filters.like(bad, "%x%")).getMessage();
                final String expectedNot = assertThrows(IllegalArgumentException.class, () -> Filters.notLike(bad, "%x%")).getMessage();
                assertEquals(expected, expectedNot, bad);

                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.contains(bad, "x")).getMessage(), bad);
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notContains(bad, "x")).getMessage(), bad);
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.startsWith(bad, "x")).getMessage(), bad);
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notStartsWith(bad, "x")).getMessage(), bad);
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.endsWith(bad, "x")).getMessage(), bad);
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notEndsWith(bad, "x")).getMessage(), bad);

                // The name is still reported before a null value.
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.contains(bad, null)).getMessage(), bad);
                assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notEndsWith(bad, null)).getMessage(), bad);
            }

            assertEquals("Property name must not consist only of SQL comments: \"/* c */\"",
                    assertThrows(IllegalArgumentException.class, () -> Filters.contains("/* c */", "x")).getMessage());
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.contains("a", null)).getMessage().contains("propValue"));
            assertEquals("name LIKE '%x%'", Filters.contains("name", "x").toString());
        }

        @Test
        void testPatternFactoriesRejectABlankPropertyName() {
            final String expected = "Property name must not be null, empty, or blank";

            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notContains(" ", "x")).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.startsWith(null, "x")).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notStartsWith("", "x")).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.endsWith("\t", "x")).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.notEndsWith(" ", "x")).getMessage());
        }

        @Test
        void testLikeAndNotLikeRejectUncastNull() {
            // Single like/notLike(String, Object) accepts uncast null and rejects cleanly.
            assertThrows(IllegalArgumentException.class, () -> Filters.like("email", null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notLike("email", null));
        }
    }

    @Nested
    class NullAndSpecialValues {

        @Test
        void testIsNull() {
            IsNull isNull = Filters.isNull("deletedAt");
            assertNotNull(isNull);
            assertEquals("deletedAt", isNull.propName());
        }

        @Test
        void testIsNullOrEmpty() {
            Or isEmpty = Filters.isNullOrEmpty("description");
            assertNotNull(isEmpty);
        }

        @Test
        void testIsNullOrZero() {
            Or isNullOrZero = Filters.isNullOrZero("count");
            assertNotNull(isNullOrZero);
        }

        @Test
        void testIsNotNull() {
            IsNotNull isNotNull = Filters.isNotNull("email");
            assertNotNull(isNotNull);
            assertEquals("email", isNotNull.propName());
        }

        @Test
        void testIsNotNullAndNotEmpty() {
            final And condition = Filters.isNotNullAndNotEmpty("email");

            assertEquals(Operator.AND, condition.operator());
            assertEquals(2, condition.conditions().size());
            assertTrue(condition.toString().contains("IS NOT NULL"));
            assertTrue(condition.toString().contains("!= ''"));
        }

        @Test
        void testIsNotNullAndNotZero() {
            final And condition = Filters.isNotNullAndNotZero("quantity");

            assertEquals(Operator.AND, condition.operator());
            assertEquals(2, condition.conditions().size());
            assertTrue(condition.toString().contains("IS NOT NULL"));
            assertTrue(condition.toString().contains("!= 0"));
        }

        @Test
        void testIsNaN() {
            IsNaN isNaN = Filters.isNaN("value");
            assertNotNull(isNaN);
        }

        @Test
        void testIsNotNaN() {
            IsNotNaN isNotNaN = Filters.isNotNaN("value");
            assertNotNull(isNotNaN);
        }

        @Test
        void testIsInfinite() {
            IsInfinite isInfinite = Filters.isInfinite("value");
            assertNotNull(isInfinite);
        }

        @Test
        void testIsNotInfinite() {
            IsNotInfinite isNotInfinite = Filters.isNotInfinite("value");
            assertNotNull(isNotInfinite);
        }
    }

    @Nested
    class BooleanPredicates {

        @Test
        void testIs() {
            // IS accepts only null, a Boolean, or an SqlExpression right-hand value
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.is("status", "active"));
            assertTrue(ex.getMessage().contains("IS requires null, a Boolean, or an explicit SqlExpression"));
            assertThrows(IllegalArgumentException.class, () -> Filters.is("status", 1));
            assertThrows(IllegalArgumentException.class, () -> Filters.is("status", Filters.subQuery("SELECT 1")));

            // a Boolean is normalized to the TRUE/FALSE keyword, never a bind parameter
            Is isTrue = Filters.is("x", true);
            assertEquals("x IS TRUE", isTrue.toString());
            assertTrue(isTrue.parameters().isEmpty());
            assertEquals(Filters.isTrue("x"), isTrue);
            assertEquals("x IS FALSE", Filters.is("x", false).toString());
            assertEquals(Filters.isFalse("x"), Filters.is("x", false));

            assertEquals("x IS NULL", Filters.is("x", null).toString());
            assertEquals("x IS UNKNOWN", Filters.is("x", Filters.expr("UNKNOWN")).toString());
        }

        @Test
        void testIsTrue() {
            Is isTrue = Filters.isTrue("active");
            assertNotNull(isTrue);
            assertEquals(Operator.IS, isTrue.operator());
            assertEquals("active IS TRUE", isTrue.toString());
        }

        @Test
        void testIsFalse() {
            Is isFalse = Filters.isFalse("active");
            assertNotNull(isFalse);
            assertEquals(Operator.IS, isFalse.operator());
            assertEquals("active IS FALSE", isFalse.toString());
        }

        @Test
        void testIsNot() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.isNot("status", "deleted"));
            assertTrue(ex.getMessage().contains("IS NOT requires null, a Boolean, or an explicit SqlExpression"));
            assertThrows(IllegalArgumentException.class, () -> Filters.isNot("status", 1));

            IsNot isNotFalse = Filters.isNot("x", false);
            assertEquals("x IS NOT FALSE", isNotFalse.toString());
            assertTrue(isNotFalse.parameters().isEmpty());
            assertEquals("x IS NOT TRUE", Filters.isNot("x", true).toString());
            assertEquals("x IS NOT NULL", Filters.isNot("x", null).toString());
            assertEquals("x IS NOT UNKNOWN", Filters.isNot("x", Filters.expr("UNKNOWN")).toString());
        }

        @Test
        void testTrueAndFalseShareLiteralExpressionsAndEmptyParameterLists() {
            final Is isTrue = Filters.isTrue("active");
            final Is isBoolTrue = Filters.is("enabled", Boolean.TRUE);
            final IsNot isNotTrue = Filters.isNot("archived", Boolean.TRUE);
            assertSame(isTrue.propValue(), isBoolTrue.propValue());
            assertSame(isTrue.propValue(), isNotTrue.propValue());
            assertEquals(SqlExpression.of("TRUE"), isTrue.propValue());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), isTrue.parameters());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), isBoolTrue.parameters());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), isNotTrue.parameters());

            final Is isFalse = Filters.isFalse("deleted");
            final Is isBoolFalse = Filters.is("disabled", Boolean.FALSE);
            final IsNot isNotFalse = Filters.isNot("locked", Boolean.FALSE);
            assertSame(isFalse.propValue(), isBoolFalse.propValue());
            assertSame(isFalse.propValue(), isNotFalse.propValue());
            assertEquals(SqlExpression.of("FALSE"), isFalse.propValue());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), isFalse.parameters());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), isBoolFalse.parameters());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), isNotFalse.parameters());

            assertEquals("active IS TRUE", isTrue.toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("deleted IS FALSE", isFalse.toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertSql("SELECT * FROM users WHERE active IS TRUE", List.of(), Dsl.PSC.select("*").from("users").where(isTrue).build());
            assertSql("SELECT * FROM users WHERE deleted IS FALSE", List.of(), Dsl.PSC.select("*").from("users").where(isFalse).build());
            assertSql("SELECT * FROM users WHERE archived IS NOT TRUE", List.of(), Dsl.PSC.select("*").from("users").where(isNotTrue).build());
            assertSql("SELECT * FROM users WHERE locked IS NOT FALSE", List.of(), Dsl.PSC.select("*").from("users").where(isNotFalse).build());
        }

        @Test
        void testIsNotTrueAndIsNotFalseRenderWithoutBindings() {
            // IsNotTrue / isNotFalse match isNot(..., Boolean.TRUE/FALSE) with empty parameters.
            assertEquals(Filters.isNot("active", Boolean.TRUE), Filters.isNotTrue("active"));
            assertEquals(Filters.isNot("deleted", Boolean.FALSE), Filters.isNotFalse("deleted"));
            assertEquals("active IS NOT TRUE", Filters.isNotTrue("active").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("deleted IS NOT FALSE", Filters.isNotFalse("deleted").toSql(NamingPolicy.NO_CHANGE));
            assertTrue(Filters.isNotTrue("active").parameters().isEmpty());
            assertTrue(Filters.isNotFalse("deleted").parameters().isEmpty());
        }
    }

    @Nested
    class Composition {

        @Test
        void testOr() {
            // Test with array of conditions
            Condition cond1 = Filters.eq("status", "active");
            Condition cond2 = Filters.eq("status", "pending");
            Or or1 = Filters.or(cond1, cond2);
            assertNotNull(or1);
            assertEquals(2, or1.conditions().size());

            // Test with collection of conditions
            List<Condition> conditions = Arrays.asList(cond1, cond2);
            Or or2 = Filters.or(conditions);
            assertNotNull(or2);
            assertEquals(2, or2.conditions().size());
        }

        @Test
        void testOrEmptyArrayBuildsEmptyOrJunction() {
            // Verify or() with empty array doesn't NPE; an empty OR renders its Boolean identity.
            Or empty = Filters.or(new Condition[0]);
            assertNotNull(empty);
            assertEquals("1 = 0", empty.toString());
        }

        @Test
        void testAnd() {
            // Test with array of conditions
            Condition cond1 = Filters.gt("age", 18);
            Condition cond2 = Filters.lt("age", 65);
            And and1 = Filters.and(cond1, cond2);
            assertNotNull(and1);
            assertEquals(2, and1.conditions().size());

            // Test with collection of conditions
            List<Condition> conditions = Arrays.asList(cond1, cond2);
            And and2 = Filters.and(conditions);
            assertNotNull(and2);
            assertEquals(2, and2.conditions().size());
        }

        @Test
        void testAndEmptyArrayBuildsEmptyAndJunction() {
            And empty = Filters.and(new Condition[0]);
            assertNotNull(empty);
            assertEquals("1 = 1", empty.toString());
        }

        @Test
        void testJunction() {
            Condition cond1 = Filters.equal("name", "John");
            Condition cond2 = Filters.equal("age", 30);
            Junction junction = Filters.junction(Operator.OR, cond1, cond2);
            assertNotNull(junction);
        }

        @Test
        void testJunctionRejectsNonComposableOperator() {
            assertThrows(IllegalArgumentException.class, () -> Filters.junction(Operator.WHERE, Filters.eq("a", 1)));
            assertThrows(IllegalArgumentException.class, () -> Filters.junction(Operator.WHERE, Arrays.asList(Filters.eq("a", 1))));
        }

        @Test
        void testComplexConditionChaining() {
            Condition condition = Filters.and(Filters.equal("status", "active"), Filters.greaterThan("age", 18),
                    Filters.or(Filters.equal("role", "admin"), Filters.equal("role", "moderator")));
            assertNotNull(condition);
        }

        @Test
        void testEmptyJunctionsComposeAsBooleanIdentityPredicates() {
            // D-C: an initialized empty AND/OR is a complete predicate and may be nested, negated, or used in a clause
            assertEquals("((1 = 1) OR (1 = 0))", Filters.or(Filters.and(), Filters.or()).toString());
            assertEquals("((1 = 1))", Filters.and(Filters.and()).toString());
            assertEquals("NOT (1 = 1)", Filters.not(Filters.and()).toString());
            assertEquals("WHERE 1 = 1", Filters.where(Filters.and()).toString());
            assertEquals("HAVING 1 = 0", Filters.having(Filters.or()).toString());
            assertEquals("((id = 1) AND (1 = 1))", Filters.eq("id", 1).and(Filters.and()).toString());
            assertEquals("SELECT id FROM users WHERE 1 = 0", Filters.subQuery("users", Arrays.asList("id"), Filters.or()).toString());
            assertEquals("ON 1 = 1", Filters.on(Filters.and()).toString());
            assertEquals("JOIN orders ON 1 = 1", Filters.join("orders", Filters.and()).toString());

            // a blank SqlExpression is still an empty predicate and is still rejected
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.expr("  ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.not(Filters.expr("")));
            assertThrows(IllegalArgumentException.class, () -> Filters.where(Filters.expr(" ")));
        }

        @Test
        void testPairPredicatesMatchExplicitJunctions() {
            assertEquals(Filters.and(Filters.gt("age", 18), Filters.lt("age", 65)), Filters.gtAndLt("age", 18, 65));
            assertEquals(Filters.or(Filters.isNull("note"), Filters.eq("note", "")), Filters.isNullOrEmpty("note"));
            assertEquals(Filters.and(Filters.isNotNull("qty"), Filters.ne("qty", 0)), Filters.isNotNullAndNotZero("qty"));
        }
    }

    @Nested
    class WhereClauses {

        @Test
        void testWhere() {
            // Test with condition
            Condition condition = Filters.eq("status", "active");
            Where where1 = Filters.where(condition);
            assertNotNull(where1);
            assertEquals(condition, where1.condition());

            // Test with string
            Where where2 = Filters.where("age > 18");
            assertNotNull(where2);
            assertNotNull(where2.condition());
        }

        @Test
        void testWhereCondition() {
            Condition condition = Filters.equal("status", "active");
            Where where = Filters.where(condition);
            assertNotNull(where);
            assertEquals(Operator.WHERE, where.operator());
        }

        @Test
        void testWhereStringRejectsClauseLeadingLiteral() {
            assertThrows(IllegalArgumentException.class, () -> Filters.where("ORDER BY a"));
            assertThrows(IllegalArgumentException.class, () -> Filters.where("WHERE a = 1"));
            assertThrows(IllegalArgumentException.class, () -> Filters.where("LEFT OUTER JOIN t"));
            assertThrows(IllegalArgumentException.class, () -> Filters.where("UNION SELECT 1"));
            assertThrows(IllegalArgumentException.class, () -> Filters.where("ON a.id = b.id"));
            assertThrows(IllegalArgumentException.class, () -> Filters.where("USING (id)"));
            assertThrows(IllegalArgumentException.class, () -> Filters.having("ORDER BY a"));
            assertThrows(IllegalArgumentException.class, () -> Filters.on("ORDER BY a"));
            // only the SQL spelling counts: an identifier that merely starts with a keyword is accepted
            assertEquals("WHERE where_flag = 1", Filters.where("where_flag = 1").toString());
            assertEquals("HAVING having_flag = 1", Filters.having("having_flag = 1").toString());
            assertEquals("ON on_flag = 1", Filters.on("on_flag = 1").toString());
        }

        @Test
        void testWhereAndHavingStringRejectBlankExpression() {
            // where(String)/having(String) use checkArgNotBlank: whitespace-only expressions are rejected up front,
            // with a message that names the blank rejection (same contract as Criteria.Builder.where(String)/having(String)).
            final IllegalArgumentException whereEx = assertThrows(IllegalArgumentException.class, () -> Filters.where("  "));
            assertTrue(whereEx.getMessage().toLowerCase().contains("blank"), whereEx.getMessage());

            final IllegalArgumentException havingEx = assertThrows(IllegalArgumentException.class, () -> Filters.having("  "));
            assertTrue(havingEx.getMessage().toLowerCase().contains("blank"), havingEx.getMessage());

            // Tabs/newlines count as blank too.
            assertThrows(IllegalArgumentException.class, () -> Filters.where("\t\n"));
            assertThrows(IllegalArgumentException.class, () -> Filters.having("\t\n"));
        }
    }

    @Nested
    class Grouping {

        @Test
        void testGroupByAsc() {
            GroupBy groupBy = Filters.groupByAsc("department", "year");
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());
        }

        @Test
        void testGroupByAscSingleColumn() {
            GroupBy groupBy = Filters.groupByAsc("department");
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());
            assertTrue(groupBy.toString().contains("department ASC"), groupBy.toString());
        }

        @Test
        void testGroupByAscCollection() {
            GroupBy collForm = Filters.groupByAsc(Arrays.asList("department", "year"));
            GroupBy varargForm = Filters.groupByAsc("department", "year");
            assertNotNull(collForm);
            assertEquals(Operator.GROUP_BY, collForm.operator());
            assertEquals(varargForm.toString(), collForm.toString(), "groupByAsc(Collection) must match groupByAsc(String...)");
        }

        @Test
        void testGroupByDesc() {
            GroupBy groupBy = Filters.groupByDesc("sales", "region");
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());
        }

        @Test
        void testGroupByDescSingleColumn() {
            GroupBy groupBy = Filters.groupByDesc("sales");
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());
            assertTrue(groupBy.toString().contains("sales DESC"), groupBy.toString());
        }

        @Test
        void testGroupByDescCollection() {
            GroupBy collForm = Filters.groupByDesc(Arrays.asList("sales", "region"));
            GroupBy varargForm = Filters.groupByDesc("sales", "region");
            assertNotNull(collForm);
            assertEquals(Operator.GROUP_BY, collForm.operator());
            assertEquals(varargForm.toString(), collForm.toString(), "groupByDesc(Collection) must match groupByDesc(String...)");
        }

        @Test
        void testGroupBy() {
            // Test with varargs
            GroupBy gb1 = Filters.groupBy("department", "team");
            assertNotNull(gb1);

            // Test with collection
            List<String> props = Arrays.asList("category", "subcategory");
            GroupBy gb2 = Filters.groupBy(props);
            assertNotNull(gb2);

            // Test with collection and direction
            GroupBy gb3 = Filters.groupBy(props, SortDirection.DESC);
            assertNotNull(gb3);

            // Test with single property and direction
            GroupBy gb4 = Filters.groupBy("name", SortDirection.ASC);
            assertNotNull(gb4);

            // Test with map
            Map<String, SortDirection> orders = new LinkedHashMap<>();
            orders.put("year", SortDirection.DESC);
            orders.put("month", SortDirection.ASC);
            GroupBy gb5 = Filters.groupBy(orders);
            assertNotNull(gb5);

            // Test with condition
            Condition condition = Filters.expr("department");
            GroupBy gb6 = Filters.groupBy(condition);
            assertNotNull(gb6);
        }

        @Test
        void testGroupBySingleColumn() {
            GroupBy groupBy = Filters.groupBy("department");
            assertNotNull(groupBy);
        }

        @Test
        void testGroupByTwoColumns() {
            GroupBy groupBy = Filters.groupBy("year", SortDirection.DESC, "month", SortDirection.ASC);
            assertNotNull(groupBy);
            assertEquals("GROUP BY year DESC, month ASC", groupBy.toString());
        }

        @Test
        void testGroupByThreeColumns() {
            GroupBy groupBy = Filters.groupBy("year", SortDirection.DESC, "month", SortDirection.ASC, "day", SortDirection.DESC);
            assertNotNull(groupBy);
        }
    }

    @Nested
    class HavingClauses {

        @Test
        void testHaving() {
            // Test with condition
            Condition condition = Filters.gt("COUNT(*)", 5);
            Having having1 = Filters.having(condition);
            assertNotNull(having1);
            assertEquals(condition, having1.condition());

            // Test with string
            Having having2 = Filters.having("COUNT(*) > 10");
            assertNotNull(having2);
            assertNotNull(having2.condition());
        }

        @Test
        void testHavingCondition() {
            Condition condition = Filters.expr("COUNT(*) > 5");
            Having having = Filters.having(condition);
            assertNotNull(having);
        }

        @Test
        void testHavingStringNonEmptyExprStillWorks() {
            Having h = Filters.having("SUM(amount) > 1000");
            assertNotNull(h);
            assertTrue(h.toString().contains("SUM(amount) > 1000"));
        }

        @ParameterizedTest(name = "having({0})")
        @NullAndEmptySource
        void testHavingRejectsNullAndEmptyExpressions(final String expression) {
            assertThrows(IllegalArgumentException.class, () -> Filters.having(expression));
        }
    }

    @Nested
    class Ordering {

        @Test
        void testOrderByAscDescSingleColumn() {
            OrderBy asc = Filters.orderByAsc("created_date");
            assertNotNull(asc);
            assertEquals(Operator.ORDER_BY, asc.operator());
            assertTrue(asc.toString().contains("created_date ASC"), asc.toString());

            OrderBy desc = Filters.orderByDesc("score");
            assertNotNull(desc);
            assertEquals(Operator.ORDER_BY, desc.operator());
            assertTrue(desc.toString().contains("score DESC"), desc.toString());

            assertThrows(IllegalArgumentException.class, () -> Filters.groupByAsc((String[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.groupByAsc(new String[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.groupByDesc((String[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.groupByDesc(new String[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderByAsc((String[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderByAsc(new String[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderByDesc((String[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderByDesc(new String[0]));
        }

        @Test
        void testOrderBy() {
            // Test with varargs
            OrderBy ob1 = Filters.orderBy("name", "age");
            assertNotNull(ob1);

            // Test orderByAsc with varargs
            OrderBy ob2 = Filters.orderByAsc("firstName", "lastName");
            assertNotNull(ob2);

            // Test orderByAsc with collection
            List<String> props = Arrays.asList("category", "price");
            OrderBy ob3 = Filters.orderByAsc(props);
            assertNotNull(ob3);

            // Test orderByDesc with varargs
            OrderBy ob4 = Filters.orderByDesc("createdAt", "id");
            assertNotNull(ob4);

            // Test orderByDesc with collection
            OrderBy ob5 = Filters.orderByDesc(props);
            assertNotNull(ob5);

            // Test with collection
            OrderBy ob6 = Filters.orderBy(props);
            assertNotNull(ob6);

            // Test with collection and direction
            OrderBy ob7 = Filters.orderBy(props, SortDirection.DESC);
            assertNotNull(ob7);

            // Test with single property and direction
            OrderBy ob8 = Filters.orderBy("salary", SortDirection.DESC);
            assertNotNull(ob8);

            // Test with map
            Map<String, SortDirection> orders = new LinkedHashMap<>();
            orders.put("priority", SortDirection.DESC);
            orders.put("date", SortDirection.ASC);
            OrderBy ob9 = Filters.orderBy(orders);
            assertNotNull(ob9);

            // Test with condition
            Condition condition = Filters.expr("name ASC");
            OrderBy ob10 = Filters.orderBy(condition);
            assertNotNull(ob10);
        }

        @Test
        void testOrderBySingleColumn() {
            OrderBy orderBy = Filters.orderBy("name");
            assertNotNull(orderBy);
        }

        @Test
        void testOrderByTwoColumns() {
            OrderBy orderBy = Filters.orderBy("year", SortDirection.DESC, "month", SortDirection.ASC);
            assertNotNull(orderBy);
            assertEquals("ORDER BY year DESC, month ASC", orderBy.toString());
        }

        @Test
        void testOrderByThreeColumns() {
            OrderBy orderBy = Filters.orderBy("name", SortDirection.ASC, "age", SortDirection.DESC, "email", SortDirection.ASC);
            assertNotNull(orderBy);
        }

        @Test
        void testPairOverloadsRejectDuplicatePropertyNames() {
            // D-L: a repeated name used to collapse silently into one entry with the last direction winning
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("a", SortDirection.ASC, "a", SortDirection.DESC));
            assertTrue(ex.getMessage().contains("Duplicate property name: a"));
            assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("a", SortDirection.ASC, "b", SortDirection.ASC, "a", SortDirection.DESC));
            assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("a", SortDirection.ASC, "b", SortDirection.ASC, "b", SortDirection.DESC));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("a", SortDirection.ASC, "a", SortDirection.DESC));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("a", SortDirection.ASC, "b", SortDirection.ASC, "a", SortDirection.DESC));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("b", SortDirection.ASC, "a", SortDirection.ASC, "b", SortDirection.DESC));

            // null names are still reported by the clause constructor, not as duplicates
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(null, SortDirection.ASC, null, SortDirection.DESC));

            // distinct names keep working
            assertEquals("GROUP BY a ASC, b DESC", Filters.groupBy("a", SortDirection.ASC, "b", SortDirection.DESC).toString());
            assertEquals("ORDER BY a ASC, b DESC, c ASC", Filters.orderBy("a", SortDirection.ASC, "b", SortDirection.DESC, "c", SortDirection.ASC).toString());
        }

        // The pair overloads report an invalid name or direction with the same message as the map overloads.
        @Test
        void testSortPairOverloadsRejectInvalidNamesLikeTheMapOverloads() {
            for (final String bad : List.of("/* x */", "a /*", " ")) {
                final Map<String, SortDirection> map = new LinkedHashMap<>();
                map.put("ok", SortDirection.ASC);
                map.put(bad, SortDirection.DESC);

                final String expectedOrderBy = assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(map)).getMessage();
                assertEquals(expectedOrderBy,
                        assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("ok", SortDirection.ASC, bad, SortDirection.DESC)).getMessage(),
                        bad);
                assertEquals(expectedOrderBy, assertThrows(IllegalArgumentException.class,
                        () -> Filters.orderBy("ok", SortDirection.ASC, bad, SortDirection.DESC, "z", SortDirection.ASC)).getMessage(), bad);

                final String expectedGroupBy = assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(map)).getMessage();
                assertEquals(expectedGroupBy,
                        assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("ok", SortDirection.ASC, bad, SortDirection.DESC)).getMessage(),
                        bad);
                assertEquals(expectedGroupBy, assertThrows(IllegalArgumentException.class,
                        () -> Filters.groupBy("ok", SortDirection.ASC, bad, SortDirection.DESC, "z", SortDirection.ASC)).getMessage(), bad);
            }

            assertEquals("Property name must not contain an unterminated block comment: \"a /*\"",
                    assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("a /*", SortDirection.ASC, "b", SortDirection.DESC)).getMessage());

            // Null names reach the map constructor, which reports them as invalid names.
            assertEquals("Property name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(null, SortDirection.ASC, "a", SortDirection.ASC)).getMessage());
            assertEquals("Property name must not be null, empty, or blank", assertThrows(IllegalArgumentException.class,
                    () -> Filters.groupBy("a", SortDirection.ASC, null, SortDirection.DESC, null, SortDirection.ASC)).getMessage());

            // With a repeated name, an invalid pair is still reported first, in signature order.
            assertEquals("Property name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("a", SortDirection.ASC, " ", SortDirection.ASC, "a", SortDirection.DESC))
                            .getMessage());
            assertEquals("SortDirection for 'b' must not be null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("a", SortDirection.ASC, "b", null, "a", SortDirection.DESC))
                            .getMessage());
            assertEquals("SortDirection for 'a' must not be null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("a", SortDirection.ASC, "a", null)).getMessage());
            assertEquals("Duplicate property name: b",
                    assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("x", SortDirection.ASC, "b", SortDirection.ASC, "b", SortDirection.DESC))
                            .getMessage());
            assertEquals("Duplicate property name: x",
                    assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("x", SortDirection.ASC, "b", SortDirection.ASC, "x", SortDirection.DESC))
                            .getMessage());

            // Names are compared exactly, so case variants are distinct.
            assertEquals("ORDER BY a ASC, A DESC", Filters.orderBy("a", SortDirection.ASC, "A", SortDirection.DESC).toString());
        }

        @Test
        void testSingleColumnSortArraysMatchScalarOverloads() {
            assertEquals(Filters.orderByAsc("a"), Filters.orderByAsc(new String[] { "a" }));
            assertEquals(Filters.orderByDesc("a"), Filters.orderByDesc(new String[] { "a" }));
            assertEquals(Filters.groupByAsc("a"), Filters.groupByAsc(new String[] { "a" }));
            assertEquals(Filters.groupByDesc("a"), Filters.groupByDesc(new String[] { "a" }));
        }
    }

    @Nested
    class JoinConditions {

        @Test
        void testOn() {
            // Test with condition
            Condition condition = Filters.eq("a.id", "b.a_id");
            On on1 = Filters.on(condition);
            assertNotNull(on1);
            assertEquals(condition, on1.condition());

            // Test with string
            On on2 = Filters.on("a.id = b.a_id");
            assertNotNull(on2);
            assertNotNull(on2.condition());

            // Test with two property names
            On on3 = Filters.on("userId", "user.id");
            assertNotNull(on3);

            // Test with map
            Map<String, String> propMap = new HashMap<>();
            propMap.put("orderId", "order.id");
            propMap.put("productId", "product.id");
            On on4 = Filters.on(propMap);
            assertNotNull(on4);
        }

        @Test
        void testOnCondition() {
            Condition condition = Filters.expr("users.id = orders.user_id");
            On on = Filters.on(condition);
            assertNotNull(on);
        }

        @Test
        void testOnStringNonEmptyExprStillWorks() {
            On on = Filters.on("users.id = orders.user_id");
            assertNotNull(on);
            assertTrue(on.toString().contains("users.id = orders.user_id"));
        }

        @Test
        void testOnStringExprBlankRejectedUpFront() {
            final String expectedMessage = assertThrows(IllegalArgumentException.class, () -> Filters.where("  ")).getMessage();
            final String actualMessage = assertThrows(IllegalArgumentException.class, () -> Filters.on("  ")).getMessage();
            assertEquals(expectedMessage, actualMessage);
            assertThrows(IllegalArgumentException.class, () -> Filters.on((String) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.on(""));
        }

        // on(...) used to report only the class name and "use a predicate", whatever was wrong with the text.
        @Test
        void testOnNamesTheDefectOfARawExpression() {
            final String openComment = assertThrows(IllegalArgumentException.class, () -> Filters.on("a = b /* x")).getMessage();
            assertTrue(openComment.contains("SqlExpression \"a = b /* x\"") && openComment.endsWith("it contains an unterminated block comment"), openComment);

            final String marker = assertThrows(IllegalArgumentException.class, () -> Filters.on(Filters.expr("a = #{b,jdbcTypeName='} AND c = 1 -- '")))
                    .getMessage();
            assertTrue(marker.contains("it contains a MyBatis #{...} marker"), marker);

            for (final String text : List.of("WHERE a = b", "ON a = b", "/* c */")) {
                final String other = assertThrows(IllegalArgumentException.class, () -> Filters.on(text)).getMessage();
                assertTrue(other.contains("\"" + text + "\"") && other.contains("use a predicate"), other);
            }

            final String join = assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin("t", Filters.expr("a = b /* x"))).getMessage();
            assertTrue(join.startsWith("Join condition") && join.endsWith("it contains an unterminated block comment"), join);

            final On withoutOperand = new On(Filters.expr("a = b")) {
                @Override
                public Condition condition() {
                    return null;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin("t", withoutOperand));
        }

        @Test
        void testUsing() {
            // Test with varargs
            Using using1 = Filters.using("id", "name");
            assertNotNull(using1);

            // Test with collection
            List<String> columns = Arrays.asList("userId", "departmentId");
            Using using2 = Filters.using(columns);
            assertNotNull(using2);
        }
    }

    @Nested
    class Joins {

        @Test
        void testJoin() {
            // Entity name only: a qualified JOIN requires an ON/USING predicate
            assertThrows(IllegalArgumentException.class, () -> Filters.join("users", (Condition) null));

            // Test with entity name and condition
            Condition condition = Filters.on("users.id", "orders.user_id");
            Join join2 = Filters.join("users", condition);
            assertEquals("JOIN users ON users.id = orders.user_id", join2.toString());

            // Test with collection of entities and condition
            List<String> entities = Arrays.asList("users", "roles");
            Join join3 = Filters.join(entities, condition);
            assertEquals("JOIN (users CROSS JOIN roles) ON users.id = orders.user_id", join3.toString());
        }

        @Test
        void testJoinEntityWithCondition() {
            Condition condition = Filters.expr("users.id = orders.user_id");
            Join join = Filters.join("orders", condition);
            assertNotNull(join);
        }

        @Test
        void testJoinEntitiesWithCondition() {
            Condition condition = Filters.expr("id = user_id");
            Join join = Filters.join(Arrays.asList("orders", "payments"), condition);
            assertNotNull(join);
        }

        @Test
        void testLeftJoin() {
            // Entity name only: a qualified LEFT JOIN requires an ON/USING predicate
            assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin("orders", (Condition) null));

            // Test with entity name and condition
            Condition condition = Filters.on("users.id", "orders.user_id");
            LeftJoin leftJoin2 = Filters.leftJoin("orders", condition);
            assertEquals("LEFT JOIN orders ON users.id = orders.user_id", leftJoin2.toString());

            // Test with collection of entities and condition
            List<String> entities = Arrays.asList("orders", "order_items");
            LeftJoin leftJoin3 = Filters.leftJoin(entities, condition);
            assertEquals("LEFT JOIN (orders CROSS JOIN order_items) ON users.id = orders.user_id", leftJoin3.toString());
        }

        @Test
        void testLeftJoinEntityWithCondition() {
            Condition condition = Filters.expr("users.id = orders.user_id");
            LeftJoin leftJoin = Filters.leftJoin("orders", condition);
            assertNotNull(leftJoin);
        }

        @Test
        void testLeftJoinEntitiesWithCondition() {
            Condition condition = Filters.expr("id = user_id");
            LeftJoin leftJoin = Filters.leftJoin(Arrays.asList("orders", "payments"), condition);
            assertNotNull(leftJoin);
        }

        @Test
        void testRightJoin() {
            // Entity name only: a qualified RIGHT JOIN requires an ON/USING predicate
            assertThrows(IllegalArgumentException.class, () -> Filters.rightJoin("departments", (Condition) null));

            // Test with entity name and condition
            Condition condition = Filters.on("employees.dept_id", "departments.id");
            RightJoin rightJoin2 = Filters.rightJoin("departments", condition);
            assertEquals("RIGHT JOIN departments ON employees.dept_id = departments.id", rightJoin2.toString());

            // Test with collection of entities and condition
            List<String> entities = Arrays.asList("departments", "locations");
            RightJoin rightJoin3 = Filters.rightJoin(entities, condition);
            assertEquals("RIGHT JOIN (departments CROSS JOIN locations) ON employees.dept_id = departments.id", rightJoin3.toString());
        }

        @Test
        void testRightJoinEntityWithCondition() {
            Condition condition = Filters.expr("users.id = orders.user_id");
            RightJoin rightJoin = Filters.rightJoin("orders", condition);
            assertNotNull(rightJoin);
        }

        @Test
        void testRightJoinEntitiesWithCondition() {
            Condition condition = Filters.expr("id = user_id");
            RightJoin rightJoin = Filters.rightJoin(Arrays.asList("orders", "payments"), condition);
            assertNotNull(rightJoin);
        }

        @Test
        void testCrossJoin() {
            // Test with entity name only
            CrossJoin crossJoin1 = Filters.crossJoin("products");
            assertNotNull(crossJoin1);

            // Test with a collection of entities
            List<String> entities = Arrays.asList("products", "categories");
            CrossJoin crossJoin3 = Filters.crossJoin(entities);
            assertNotNull(crossJoin3);
        }

        @Test
        void testCrossJoinEntities() {
            CrossJoin crossJoin = Filters.crossJoin(Arrays.asList("orders", "payments"));
            assertEquals(2, crossJoin.joinEntities().size());
        }

        @Test
        void testFullJoin() {
            // Entity name only: a qualified FULL JOIN requires an ON/USING predicate
            assertThrows(IllegalArgumentException.class, () -> Filters.fullJoin("employees", (Condition) null));

            // Test with entity name and condition
            Condition condition = Filters.on("employees.id", "managers.employee_id");
            FullJoin fullJoin2 = Filters.fullJoin("managers", condition);
            assertEquals("FULL JOIN managers ON employees.id = managers.employee_id", fullJoin2.toString());

            // Test with collection of entities and condition
            List<String> entities = Arrays.asList("employees", "departments");
            FullJoin fullJoin3 = Filters.fullJoin(entities, condition);
            assertEquals("FULL JOIN (employees CROSS JOIN departments) ON employees.id = managers.employee_id", fullJoin3.toString());
        }

        @Test
        void testFullJoinEntityWithCondition() {
            Condition condition = Filters.expr("users.id = orders.user_id");
            FullJoin fullJoin = Filters.fullJoin("orders", condition);
            assertNotNull(fullJoin);
        }

        @Test
        void testFullJoinEntitiesWithCondition() {
            Condition condition = Filters.expr("id = user_id");
            FullJoin fullJoin = Filters.fullJoin(Arrays.asList("orders", "payments"), condition);
            assertNotNull(fullJoin);
        }

        @Test
        void testInnerJoin() {
            // Entity name only: a qualified INNER JOIN requires an ON/USING predicate
            assertThrows(IllegalArgumentException.class, () -> Filters.innerJoin("roles", (Condition) null));

            // Test with entity name and condition
            Condition condition = Filters.on("users.role_id", "roles.id");
            InnerJoin innerJoin2 = Filters.innerJoin("roles", condition);
            assertEquals("INNER JOIN roles ON users.role_id = roles.id", innerJoin2.toString());

            // Test with collection of entities and condition
            List<String> entities = Arrays.asList("users", "user_roles");
            InnerJoin innerJoin3 = Filters.innerJoin(entities, condition);
            assertEquals("INNER JOIN (users CROSS JOIN user_roles) ON users.role_id = roles.id", innerJoin3.toString());
        }

        @Test
        void testInnerJoinEntityWithCondition() {
            Condition condition = Filters.expr("users.id = orders.user_id");
            InnerJoin innerJoin = Filters.innerJoin("orders", condition);
            assertNotNull(innerJoin);
        }

        @Test
        void testInnerJoinEntitiesWithCondition() {
            Condition condition = Filters.expr("id = user_id");
            InnerJoin innerJoin = Filters.innerJoin(Arrays.asList("orders", "payments"), condition);
            assertNotNull(innerJoin);
        }

        @Test
        void testNaturalJoin() {
            // Test with entity name only
            NaturalJoin naturalJoin1 = Filters.naturalJoin("departments");
            assertNotNull(naturalJoin1);

            // Test with a collection of entities
            List<String> entities = Arrays.asList("employees", "departments");
            NaturalJoin naturalJoin3 = Filters.naturalJoin(entities);
            assertNotNull(naturalJoin3);
        }

        @Test
        void testNaturalJoinEntities() {
            NaturalJoin naturalJoin = Filters.naturalJoin(Arrays.asList("orders", "payments"));
            assertEquals(2, naturalJoin.joinEntities().size());
        }

        @Test
        void testSingleArgQualifiedJoinFactoriesAlwaysThrow() {
            // D-E: a qualified join needs an ON/USING predicate (the single-argument factories were removed); CROSS/NATURAL joins remain condition-less
            for (final String entity : new String[] { "orders", "orders o", "orders ON a.id = o.id" }) {
                assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.join(entity, (Condition) null)).getMessage()
                        .contains("JOIN requires a non-null ON/USING predicate"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.innerJoin(entity, (Condition) null)).getMessage()
                        .contains("INNER JOIN requires a non-null ON/USING predicate"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin(entity, (Condition) null)).getMessage()
                        .contains("LEFT JOIN requires a non-null ON/USING predicate"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.rightJoin(entity, (Condition) null)).getMessage()
                        .contains("RIGHT JOIN requires a non-null ON/USING predicate"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.fullJoin(entity, (Condition) null)).getMessage()
                        .contains("FULL JOIN requires a non-null ON/USING predicate"));
            }

            assertEquals("CROSS JOIN orders", Filters.crossJoin("orders").toString());
            assertEquals("NATURAL JOIN orders", Filters.naturalJoin("orders").toString());

            // multi-entity joins render a CROSS JOIN tree, not a comma list
            assertEquals("CROSS JOIN (colors CROSS JOIN sizes)", Filters.crossJoin(Arrays.asList("colors", "sizes")).toString());
            assertEquals("NATURAL JOIN (employees CROSS JOIN departments)", Filters.naturalJoin(Arrays.asList("employees", "departments")).toString());
            assertEquals("JOIN (orders CROSS JOIN products) ON orders.product_id = products.id",
                    Filters.join(Arrays.asList("orders", "products"), Filters.on("orders.product_id", "products.id")).toString());
        }
    }

    @Nested
    class Membership {

        @Test
        void testIn() {
            // Test with int array
            In in1 = Filters.in("age", new int[] { 18, 21, 25 });
            assertNotNull(in1);
            assertEquals("age", in1.propName());

            // Test with long array
            In in2 = Filters.in("id", new long[] { 1L, 2L, 3L });
            assertNotNull(in2);

            // Test with double array
            In in3 = Filters.in("price", new double[] { 9.99, 19.99, 29.99 });
            assertNotNull(in3);

            // Test with object array
            In in4 = Filters.in("status", new Object[] { "active", "pending", "approved" });
            assertNotNull(in4);

            // Test with collection
            List<String> values = Arrays.asList("red", "green", "blue");
            In in5 = Filters.in("color", values);
            assertNotNull(in5);
        }

        @Test
        void testInCollectionForAge() {
            List<Integer> ages = Arrays.asList(20, 30, 40);
            In in = Filters.in("age", ages);
            assertNotNull(in);
            assertFalse(in.values().isEmpty());
        }

        @Test
        void testInBlankSqlExpressionElementRejected() {
            assertThrows(IllegalArgumentException.class, () -> Filters.in("category", Arrays.asList("a", Filters.expr(" "))));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("category", Arrays.asList("a", Filters.expr(" "))));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("category", "a", Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("category", "a", Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class,
                    () -> Filters.in(Arrays.asList("first", "last"), Arrays.asList(Arrays.asList("a", Filters.expr(" ")))));
            assertThrows(IllegalArgumentException.class,
                    () -> Filters.notIn(Arrays.asList("first", "last"), Arrays.asList(Arrays.asList("a", Filters.expr(" ")))));
        }

        @Test
        void testInObjectArrayNullDelegatesToValidation() {
            assertThrows(IllegalArgumentException.class, () -> Filters.in("status", (Object[]) null));
        }

        @Test
        void testMembershipRejectsASingleNullBinding() {
            assertThrows(IllegalArgumentException.class, () -> Filters.in("id", (Object) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("id", (Object) null));
        }

        @Test
        void testInTupleBeanLookupPreservesSqlNames() {
            final List<MappedOwner> rows = List.of(new MappedOwner());
            final String select = "SELECT o.display_label AS \"firstName\" FROM owners o WHERE ";

            assertSql(select + "(o.display_label) IN ((?))", List.of("Ada"),
                    Dsl.PSC.selectFrom(MappedOwner.class).where(Filters.in(List.of("firstName"), rows)).build());
            assertSql(select + "(first_name) NOT IN ((?))", List.of("Ada"),
                    Dsl.PSC.selectFrom(MappedOwner.class).where(Filters.notIn(List.of("first_name"), rows)).build());
        }

        @Test
        void testInWithObjectTypedCollectionOrArrayUnpacksValues() {
            // A collection/array statically typed Object selected in(String, Object...) and became ONE IN value
            // ("id IN (?)" bound to the whole list), unlike binary(prop, IN, value).
            final Object ids = Arrays.asList(1, 2);
            assertEquals("id IN (1, 2)", Filters.in("id", ids).toString());
            assertEquals("id IN (1, 2)", Filters.in("id", (Object) new int[] { 1, 2 }).toString());
            assertEquals("id IN (1, 2)", Filters.in("id", (Object) new Integer[] { 1, 2 }).toString());
            assertEquals("id NOT IN (1, 2)", Filters.notIn("id", ids).toString());
            assertEquals("id IN (1, 2)", Filters.namedProperty("id").in(ids).toString());

            final AbstractQueryBuilder.SP sp = Dsl.PSC.select("id").from("account").where(Filters.in("id", ids)).build();
            assertEquals("SELECT id FROM account WHERE id IN (?, ?)", sp.query());
            assertEquals(Arrays.asList(1, 2), sp.parameters());

            // Several values, and a lone byte[] (a binary value), are unchanged.
            assertEquals(2, Filters.in("id", ids, ids).values().size());
            assertEquals(1, Filters.in("hash", (Object) new byte[] { 1, 2 }).values().size());
        }

        @Test
        void testInWithObjectTypedLoneCollectionOrArrayEdgeCases() {
            // Covers the remaining scenarios of the lone Object-typed collection/array unpacking in in/notIn(String, Object...).
            assertEquals(List.of((short) 1, (short) 2), Filters.in("id", (Object) new short[] { 1, 2 }).parameters());
            assertEquals(List.of(1.5f, 2.5f), Filters.in("id", (Object) new float[] { 1.5f, 2.5f }).parameters());
            assertEquals(List.of(1.5d, 2.5d), Filters.notIn("id", (Object) new double[] { 1.5d, 2.5d }).parameters());

            assertEquals("id NOT IN (1, 2)", Filters.notIn("id", (Object) new long[] { 1L, 2L }).toString());
            assertEquals("g IN ('a', 'b')", Filters.in("g", (Object) new char[] { 'a', 'b' }).toString());
            assertEquals("g IN (true, false)", Filters.in("g", (Object) new boolean[] { true, false }).toString());
            assertEquals("id IN (3, 1)", Filters.in("id", (Object) new LinkedHashSet<>(Arrays.asList(3, 1))).toString());

            // A lone empty collection/array is an empty value list (previously the single value '[]'); a lone list holding null is rejected.
            assertThrows(IllegalArgumentException.class, () -> Filters.in("id", (Object) new java.util.ArrayList<>()));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("id", (Object) new int[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("id", (Object) new java.util.ArrayList<>()));
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.in("id", (Object) Arrays.asList(1, null)));
            assertTrue(ex.getMessage().contains("null"), ex.getMessage());

            // Unchanged: a lone SubQuery, Map or byte[] stays one value, and a multi-row Object[][] keeps one value per row
            // (only a one-row varargs array is unpacked).
            assertEquals("id IN ((SELECT id FROM t))", Filters.in("id", (Object) Filters.subQuery("SELECT id FROM t")).toString());
            final Map<String, Integer> map = new HashMap<>();
            map.put("k", 1);
            assertEquals(Arrays.asList(map), Filters.in("id", (Object) map).values());
            assertEquals(1, Filters.in("hash", (Object) new byte[] { 1, 2 }).values().size());
            // The casts make each call's meaning compiler-independent: an uncast Object[][] argument is an "inexact" varargs
            // argument, which javac passes as the varargs array itself but the Eclipse compiler (ECJ) wraps in a new Object[1].
            assertEquals("id IN ('[1, 2]', '[3, 4]')", Filters.in("id", (Object[]) new Object[][] { { 1, 2 }, { 3, 4 } }).toString());
            assertEquals("id IN (1, 2)", Filters.in("id", (Object[]) new Object[][] { { 1, 2 } }).toString());
            // As ONE varargs element, a lone 2-D array is unpacked one level only: its single row stays one value.
            assertEquals("id IN ('[1, 2]')", Filters.in("id", (Object) new Object[][] { { 1, 2 } }).toString());

            // Every SQL policy sees the unpacked values.
            final AbstractQueryBuilder.SP sp = Dsl.NSC.select("id").from("t").where(Filters.notIn("id", (Object) new int[] { 1, 2 })).build();
            assertEquals("SELECT id FROM t WHERE id NOT IN (:id1, :id2)", sp.query());
            assertEquals(Arrays.asList(1, 2), sp.parameters());
            assertEquals("SELECT id FROM t WHERE id IN ('a', 'b')",
                    Dsl.SCSB.select("id").from("t").where(Filters.in("id", (Object) Arrays.asList("a", "b"))).build().query());

            // The condition snapshots the lone collection: later mutation does not change it.
            final List<Integer> ids = new java.util.ArrayList<>(Arrays.asList(1, 2));
            final In in = Filters.in("id", (Object) ids);
            ids.add(3);
            ids.set(0, 9);
            assertEquals("id IN (1, 2)", in.toString());
            assertEquals(Arrays.asList(1, 2), in.values());
        }

        @Test
        void testInSubQuery() {
            SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE active = true");
            InSubQuery inSubQuery = Filters.in("user_id", subQuery);
            assertNotNull(inSubQuery);
        }

        @Test
        void testInSubQueryMultipleProps() {
            SubQuery subQuery = Filters.subQuery("SELECT id, name FROM users");
            InSubQuery inSubQuery = Filters.in(Arrays.asList("id", "name"), subQuery);
            assertNotNull(inSubQuery);
        }

        @Test
        void testNotIn() {
            // Test with int array
            NotIn notIn1 = Filters.notIn("status", new int[] { 0, -1 });
            assertNotNull(notIn1);

            // Test with long array
            NotIn notIn2 = Filters.notIn("excludeId", new long[] { 110L, 120L });
            assertNotNull(notIn2);

            // Test with double array
            NotIn notIn3 = Filters.notIn("discount", new double[] { 0.0, 100.0 });
            assertNotNull(notIn3);

            // Test with object array
            NotIn notIn4 = Filters.notIn("type", new Object[] { "guest", "bot" });
            assertNotNull(notIn4);

            // Test with collection
            List<String> values = Arrays.asList("spam", "deleted", "hidden");
            NotIn notIn5 = Filters.notIn("status", values);
            assertNotNull(notIn5);
        }

        @Test
        void testNotInObjectArrayNullDelegatesToValidation() {
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("status", (Object[]) null));
        }

        @Test
        void testNotInSubQuery() {
            SubQuery subQuery = Filters.subQuery("SELECT user_id FROM blocked_users");
            NotInSubQuery condition = Filters.notIn("id", subQuery);
            assertNotNull(condition);
        }

        @Test
        void testNotInSubQueryMultipleProps() {
            SubQuery subQuery = Filters.subQuery("SELECT id, name FROM blocked");
            NotInSubQuery notInSubQuery = Filters.notIn(Arrays.asList("id", "name"), subQuery);
            assertNotNull(notInSubQuery);
        }

        @Test
        void testPrimitiveArrayInAndNotInValidationAndValues() {
            // Verify all 8 primitive-array overloads preserve exact boxed values (including single-element byte[]).
            assertEquals(Arrays.asList(true, false), Filters.in("b", new boolean[] { true, false }).values());
            assertEquals(Arrays.asList('A', 'B'), Filters.in("c", new char[] { 'A', 'B' }).values());
            assertEquals(Collections.singletonList((byte) 7), Filters.in("by", new byte[] { 7 }).values());
            assertEquals(Arrays.asList((short) 1, (short) 2), Filters.in("s", new short[] { 1, 2 }).values());
            assertEquals(Arrays.asList(1, 2), Filters.in("i", new int[] { 1, 2 }).values());
            assertEquals(Arrays.asList(10L, 20L), Filters.in("l", new long[] { 10L, 20L }).values());
            assertEquals(Arrays.asList(1.5f, 2.5f), Filters.in("f", new float[] { 1.5f, 2.5f }).values());
            assertEquals(Arrays.asList(1.25, 2.75), Filters.in("d", new double[] { 1.25, 2.75 }).values());

            assertEquals(Arrays.asList(false), Filters.notIn("b", new boolean[] { false }).values());
            assertEquals(Arrays.asList('Z'), Filters.notIn("c", new char[] { 'Z' }).values());
            assertEquals(Collections.singletonList((byte) 9), Filters.notIn("by", new byte[] { 9 }).values());
            assertEquals(Arrays.asList((short) 3), Filters.notIn("s", new short[] { 3 }).values());
            assertEquals(Arrays.asList(4, 5), Filters.notIn("i", new int[] { 4, 5 }).values());
            assertEquals(Arrays.asList(30L), Filters.notIn("l", new long[] { 30L }).values());
            assertEquals(Arrays.asList(0.5f), Filters.notIn("f", new float[] { 0.5f }).values());
            assertEquals(Arrays.asList(3.5), Filters.notIn("d", new double[] { 3.5 }).values());

            // Empty primitive arrays are rejected for both in and notIn.
            assertThrows(IllegalArgumentException.class, () -> Filters.in("b", new boolean[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("c", new char[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("by", new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("s", new short[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("i", new int[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("l", new long[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("f", new float[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("d", new double[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("b", new boolean[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("c", new char[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("by", new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("s", new short[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("i", new int[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("l", new long[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("f", new float[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("d", new double[0]));

            // Null primitive arrays are rejected for both in and notIn.
            assertThrows(IllegalArgumentException.class, () -> Filters.in("b", (boolean[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("c", (char[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("by", (byte[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("s", (short[]) null));
            // A null primitive array is reported like an empty one.
            assertEquals(assertThrows(IllegalArgumentException.class, () -> Filters.in("i", new int[0])).getMessage(),
                    assertThrows(IllegalArgumentException.class, () -> Filters.in("i", (int[]) null)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> Filters.in("l", (long[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("f", (float[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("d", (double[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("b", (boolean[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("c", (char[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("by", (byte[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("s", (short[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("i", (int[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("l", (long[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("f", (float[]) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("d", (double[]) null));

            // Blank property name is checked before values across all 8 primitive-array in/notIn overloads.
            final String blankPropMsg = "Property name must not be null, empty, or blank";
            final String commentPropMsg = "Property name must not consist only of SQL comments: \"/* c */\"";
            final String unclosedPropMsg = "Property name must not contain an unterminated block comment: \"col /*\"";

            for (final String blank : Arrays.asList((String) null, "", " ", "\u00A0")) {
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (boolean[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new boolean[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (char[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new char[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (byte[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new byte[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (short[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new short[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (int[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new int[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (long[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new long[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (float[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new float[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, (double[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(blank, new double[0])).getMessage());

                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (boolean[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new boolean[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (char[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new char[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (byte[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new byte[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (short[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new short[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (int[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new int[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (long[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new long[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (float[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new float[0])).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, (double[]) null)).getMessage());
                assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(blank, new double[0])).getMessage());
            }

            assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in(" ", new int[] { 1 })).getMessage());
            assertEquals(blankPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn(" ", new long[] { 1L })).getMessage());
            assertEquals(commentPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in("/* c */", new int[0])).getMessage());
            assertEquals(commentPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn("/* c */", (double[]) null)).getMessage());
            assertEquals(unclosedPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.in("col /*", (boolean[]) null)).getMessage());
            assertEquals(unclosedPropMsg, assertThrows(IllegalArgumentException.class, () -> Filters.notIn("col /*", new char[0])).getMessage());
        }

        @Test
        void testPrimitiveArrayInAndNotInDoNotAliasTheCallersArray() {
            // Boxing must leave a detached snapshot, including when the primitive array came through Object varargs.
            final byte[] bytes = { 1, 2 };
            final NotIn byteValues = Filters.notIn("flag", bytes);
            final NotIn binary = Filters.notIn("hash", (Object) bytes);
            bytes[0] = 9;
            assertEquals(List.of((byte) 1, (byte) 2), byteValues.parameters());
            assertEquals(1, binary.parameters().size());

            final Object ids = new int[] { 7, 12 };
            final In objectValues = Filters.in("id", ids);
            ((int[]) ids)[0] = 99;
            assertEquals(List.of(7, 12), objectValues.parameters());

            final int[] ints = { 1, 2, 3 };
            final In in = Filters.in("x", ints);
            final String sql = in.toString();
            final int hash = in.hashCode();
            ints[0] = 99;
            assertEquals(Arrays.asList(1, 2, 3), in.values());
            assertEquals(Arrays.asList(1, 2, 3), in.parameters());
            assertEquals(sql, in.toString());
            assertEquals(hash, in.hashCode());
            assertEquals(Filters.in("x", new int[] { 1, 2, 3 }), in);

            final double[] doubles = { 1.5, 2.5 };
            final NotIn notIn = Filters.notIn("y", doubles);
            doubles[1] = -1;
            assertEquals(Arrays.asList(1.5, 2.5), notIn.values());

            final char[] chars = { 'a', 'b' };
            final In charIn = Filters.in("c", chars);
            chars[0] = 'z';
            assertEquals(Arrays.asList('a', 'b'), charIn.values());

            final boolean[] flags = { true };
            final NotIn flagNotIn = Filters.notIn("f", flags);
            flags[0] = false;
            assertEquals(Arrays.asList(true), flagNotIn.values());
        }

        @Test
        void testInAndNotInLoneObjectArrayFastPath() {
            assertEquals("status IN ('active', 'pending')", Filters.in("status", (Object) new String[] { "active", "pending" }).toString());
            assertEquals("status NOT IN ('closed', 'deleted')", Filters.notIn("status", (Object) new String[] { "closed", "deleted" }).toString());
            assertThrows(IllegalArgumentException.class, () -> Filters.in("status", (Object) new String[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.notIn("status", (Object) new String[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.in("status", (Object) new String[] { "ok", null }));

            final Object[] cyclic = new Object[1];
            cyclic[0] = cyclic;
            assertThrows(IllegalArgumentException.class, () -> Filters.in("x", (Object) cyclic));
        }

        @Test
        void testUnpacksLonePrimitiveArraysPassedAsObjects() {
            // Object-varargs in/notIn unwraps single primitive arrays cleanly via typed AbstractList views.
            assertEquals(List.of(10, 20), Filters.in("id", (Object) new int[] { 10, 20 }).parameters());
            assertEquals(List.of(10L, 20L), Filters.notIn("id", (Object) new long[] { 10L, 20L }).parameters());
        }
    }

    @Nested
    class SubqueriesAndSetOperations {

        @Test
        void testAll() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT price FROM products");
            com.landawn.abacus.query.condition.All all = Filters.all(subQuery);
            assertNotNull(all);
        }

        @Test
        void testAny() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT price FROM products");
            com.landawn.abacus.query.condition.Any any = Filters.any(subQuery);
            assertNotNull(any);
        }

        @Test
        void testSome() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT price FROM products");
            com.landawn.abacus.query.condition.Some some = Filters.some(subQuery);
            assertNotNull(some);
        }

        @Test
        void testExists() {
            SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE user_id = users.id");
            Exists exists = Filters.exists(subQuery);
            assertNotNull(exists);
        }

        @Test
        void testUnion() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM archived_users");
            com.landawn.abacus.query.condition.Union union = Filters.union(subQuery);
            assertNotNull(union);
        }

        @Test
        void testUnionAll() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM archived_users");
            com.landawn.abacus.query.condition.UnionAll unionAll = Filters.unionAll(subQuery);
            assertNotNull(unionAll);
        }

        @Test
        void testExcept() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM blocked_users");
            com.landawn.abacus.query.condition.Except except = Filters.except(subQuery);
            assertNotNull(except);
        }

        @Test
        void testIntersect() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM premium_users");
            com.landawn.abacus.query.condition.Intersect intersect = Filters.intersect(subQuery);
            assertNotNull(intersect);
        }

        @Test
        void testMinus() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM inactive_users");
            com.landawn.abacus.query.condition.Minus minus = Filters.minus(subQuery);
            assertNotNull(minus);
        }

        @Test
        void testSubQuery() {
            // Test with class, properties and condition
            List<String> props = Arrays.asList("id", "name");
            Condition condition = Filters.eq("active", true);
            SubQuery sq1 = Filters.subQuery(String.class, props, condition);
            assertNotNull(sq1);

            // Test with entity name, properties and condition
            SubQuery sq2 = Filters.subQuery("users", props, condition);
            assertNotNull(sq2);

            // Test with entity name, properties and string condition
            SubQuery sq3 = Filters.subQuery("users", props, "active = 1");
            assertNotNull(sq3);

            // Test with entity name and sql (deprecated)
            SubQuery sq4 = Filters.subQuery("users", "SELECT * FROM users");
            assertNotNull(sq4);

            // Test with sql only
            SubQuery sq5 = Filters.subQuery("SELECT COUNT(*) FROM orders");
            assertNotNull(sq5);
        }

        @Test
        void testSubQueryWithEntityClass() {
            SubQuery subQuery = Filters.subQuery(Account.class, Arrays.asList("id", "name"), Filters.equal("active", true));
            assertNotNull(subQuery);
        }

        @Test
        void testSinglePropertyEntitySubqueryKeepsProjectionAndPredicate() {
            final SubQuery subQuery = Filters.subQuery(Account.class, "id", Filters.eq("status", 7));
            assertEquals(Account.class, subQuery.entityClass());
            assertEquals(List.of("id"), subQuery.selectPropNames());
            assertEquals(List.of(7), subQuery.parameters());
        }

        @Test
        void testSubQueryWithEntityClassAndStringCondition() {
            SubQuery subQuery = Filters.subQuery(Account.class, Arrays.asList("id", "name"), "active = true");
            assertNotNull(subQuery);
            assertEquals(Account.class, subQuery.entityClass());
            // Mirrors the entityName-based overload: the raw string becomes an SqlExpression condition.
            assertEquals(Filters.subQuery("Account", Arrays.asList("id", "name"), "active = true").condition().toString(), subQuery.condition().toString());
        }

        @Test
        void testNotExists() {
            SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE user_id = users.id");
            com.landawn.abacus.query.condition.NotExists notExists = Filters.notExists(subQuery);
            assertNotNull(notExists);
        }

        @Test
        void testSubQueryRawExprStartingWithOnRejected() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("products", Arrays.asList("id"), "ON a = b"));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("products", Arrays.asList("id"), "USING (id)"));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(Account.class, Arrays.asList("id"), "ON a = b"));
            assertEquals("SELECT id FROM products WHERE price > 10", Filters.subQuery("products", Arrays.asList("id"), "price > 10").toString());
        }

        @Test
        void testSubQueryArgumentValidationMessagesFollowParameterOrder() {
            // Covers the validation order and exact messages of subQuery(entity, propNames, expr): entity, then propNames, then expr.
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("t", (Collection<String>) null, (String) null));
            assertEquals("Property names must not be null", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("t", Arrays.<String> asList(), (String) null));
            assertEquals("Property names must not be empty", ex.getMessage());

            // A non-null (even invalid) expr still reports the entity first.
            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery((Class<?>) null, Arrays.asList("id"), "ON x = 1"));
            assertEquals("Entity class must not be null", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("t", Arrays.asList("id"), (String) null));
            assertEquals("'expr' cannot be null", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(Account.class, Arrays.asList("id"), (String) null));
            assertEquals("'expr' cannot be null", ex.getMessage());

            // A blank expr is the documented "no filter".
            assertEquals("SELECT id FROM t", Filters.subQuery("t", Arrays.asList("id"), "  ").toString());
        }

        @Test
        void testSubQueryWithNullExprNamesExprAndValidatesEarlierArgumentsFirst() {
            // Expr(null) ran first and failed with "literal must not be null", naming a parameter this API lacks
            // and hiding an invalid entityClass/entityName.
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("t", Arrays.asList("id"), (String) null));
            assertTrue(ex.getMessage().contains("expr"), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(Account.class, Arrays.asList("id"), (String) null));
            assertTrue(ex.getMessage().contains("expr"), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery((Class<?>) null, Arrays.asList("id"), (String) null));
            assertTrue(ex.getMessage().toLowerCase().contains("entity class"), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(" ", Arrays.asList("id"), (String) null));
            assertTrue(ex.getMessage().toLowerCase().contains("entity name"), ex.getMessage());

            assertEquals("SELECT id FROM t", Filters.subQuery("t", Arrays.asList("id"), "").toString());
        }
    }

    @Nested
    class Limits {

        @Test
        void testLimit() {
            // Test with count only
            Limit limit1 = Filters.limit(10);
            assertNotNull(limit1);
            assertEquals(10, limit1.count());

            // Test with offset and count
            Limit limit2 = Filters.limit(50, 20);
            assertNotNull(limit2);
            assertEquals(20, limit2.offset());
            assertEquals(50, limit2.count());

            // Test with expression
            Limit limit3 = Filters.limit("10 OFFSET 5");
            assertNotNull(limit3);
        }

        @Test
        void testLimitRetainsSqlStandardFetchClauseAndExtractsOffsetAndCount() {
            String literal = "OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY";

            Limit limit = Filters.limit(literal);

            // The SQL:2008 FETCH form is parsed into concrete count/offset while its literal is retained.
            assertEquals(literal, limit.expression());
            assertEquals(20, limit.count());
            assertEquals(5, limit.offset());
        }
    }

    @Nested
    class Validation {

        @Test
        void testCollectionFactoriesNameTheCallerParameterForBadElements() {
            final Map<String, Object> props = new HashMap<>();
            props.put("a", 1);

            assertEquals("Map elements of entitiesOrPropMaps must not be empty",
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(props, new HashMap<>()))).getMessage());
            assertEquals("entityIds must not contain null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.idToCond(Arrays.asList((EntityId) null))).getMessage());
        }

        @Test
        void testFiltersCheckParametersInSignatureOrder() {
            assertEquals("Property name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> Filters.contains(" ", null)).getMessage());
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("first", null, " ", SortDirection.ASC)).getMessage()
                    .contains("SortDirection for 'first'"));
            assertTrue(
                    assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Collections.emptyList(), null)).getMessage().contains("entities"));
        }

        @Test
        void testInvalidPropertyNamesAreRejectedBeforeReadingBeanValues() {
            final CountingBean bean = new CountingBean();
            for (final String blank : List.of("\u0001", "\u00a0", "\u2007\u007f")) {
                final List<String> names = List.of("name", blank);
                final String message = "Property name must not be null, empty, or blank";
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(bean, names)).getMessage());
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(bean, names)).getMessage());
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(bean), names)).getMessage());
            }
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(bean, Arrays.asList("name", " ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(bean, Arrays.asList("name", "missing")));
            assertThrows(IllegalArgumentException.class,
                    () -> Filters.anyOfAllEqual(Arrays.asList(bean, Collections.emptyMap()), Collections.singletonList("name")));
            assertEquals(0, bean.reads);
            assertEquals("name = 'Ada'", Filters.allEqual(bean, Collections.singletonList("name")).conditions().get(0).toString());
            assertEquals(1, bean.reads);
        }

        @Test
        @SuppressWarnings("unchecked")
        void testRawPropertyNamesAreRejectedBeforeReadingBeanValues() {
            final CountingBean bean = new CountingBean();
            final List<String> names = (List<String>) (List<?>) List.of("name", 1);
            assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(bean, names));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyEqual(bean, names));
            assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(bean), names));
            assertEquals(0, bean.reads);
        }

        @Test
        void testPatternAndSortHelpersAcceptSqlServerTemporaryTableColumns() {
            // A leading #name/##name is a SQL Server temporary-table reference, as the condition constructors read it,
            // not a MySQL '#' comment: the helpers must not reject what new Like("#t.name", ...) accepts.
            assertEquals(new Like("#t.name", "%x%"), Filters.contains("#t.name", "x"));
            assertEquals(new NotLike("#t.name", "%x%"), Filters.notContains("#t.name", "x"));
            assertEquals(new Like("##g.name", "x%"), Filters.startsWith("##g.name", "x"));
            assertEquals(new NotLike("#t.name", "x%"), Filters.notStartsWith("#t.name", "x"));
            assertEquals(new Like("#t.name", "%x"), Filters.endsWith("#t.name", "x"));
            assertEquals(new NotLike("#t.name", "%x"), Filters.notEndsWith("#t.name", "x"));
            assertNotNull(Filters.orderBy("#t.a", SortDirection.ASC, "#t.b", SortDirection.DESC));
            assertNotNull(Filters.groupBy("#t.a", SortDirection.ASC, "#t.b", SortDirection.DESC));

            final SqlDialect sqlServer = SqlDialect.builder()
                    .namingPolicy(com.landawn.abacus.util.NamingPolicy.NO_CHANGE)
                    .sqlPolicy(SqlDialect.SqlPolicy.PARAMETERIZED_SQL)
                    .productInfo(SqlDialect.ProductInfo.of("Microsoft SQL Server"))
                    .build();
            assertEquals("SELECT a FROM #t WHERE #t.name LIKE ? ORDER BY #t.a ASC, #t.b DESC",
                    Dsl.forDialect(sqlServer)
                            .select("a")
                            .from("#t")
                            .where(Filters.contains("#t.name", "x"))
                            .append(Filters.orderBy("#t.a", SortDirection.ASC, "#t.b", SortDirection.DESC))
                            .build()
                            .query());

            // A bare '#' followed by a space, or a "--" comment, is still a comment-only name.
            for (final String commentOnly : List.of("# note", "-- note")) {
                assertThrows(IllegalArgumentException.class, () -> Filters.contains(commentOnly, "x"), commentOnly);
                assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(commentOnly, SortDirection.ASC, "b", SortDirection.ASC), commentOnly);
            }
        }

        @Test
        void testInvalidPatternAndSortNamesTakePrecedenceOverNullArguments() {
            // Pattern helpers and sort-pair helpers reject NBSP, comment-only, and unclosed comments before null value/direction.
            for (final String bad : List.of("\u00A0", "/* comment */", "col /* unclosed")) {
                assertThrows(IllegalArgumentException.class, () -> Filters.contains(bad, null), bad);
                assertThrows(IllegalArgumentException.class, () -> Filters.notContains(bad, null), bad);
                assertThrows(IllegalArgumentException.class, () -> Filters.startsWith(bad, null), bad);
                assertThrows(IllegalArgumentException.class, () -> Filters.notStartsWith(bad, null), bad);
                assertThrows(IllegalArgumentException.class, () -> Filters.endsWith(bad, null), bad);
                assertThrows(IllegalArgumentException.class, () -> Filters.notEndsWith(bad, null), bad);
                assertFalse(assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(bad, null, "b", SortDirection.ASC)).getMessage()
                        .contains("SortDirection"), bad);
                assertFalse(assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(bad, null, "b", SortDirection.ASC)).getMessage()
                        .contains("SortDirection"), bad);
            }
        }

        @Test
        void testWhereHavingAndOnRejectBlankUnicodeExpressionsWithTheSameMessage() {
            final String expectedBlankMsg = "'expr' cannot be null or empty or blank";
            for (final String blank : Arrays.asList((String) null, "", "   ", "\u00A0", "\u3000", "\u2007", "\u202F", "\u0000")) {
                assertEquals(expectedBlankMsg, assertThrows(IllegalArgumentException.class, () -> Filters.where(blank), String.valueOf(blank)).getMessage());
                assertEquals(expectedBlankMsg, assertThrows(IllegalArgumentException.class, () -> Filters.having(blank), String.valueOf(blank)).getMessage());
                assertEquals(expectedBlankMsg, assertThrows(IllegalArgumentException.class, () -> Filters.on(blank), String.valueOf(blank)).getMessage());
            }
        }
    }

    private static Stream<Arguments> comparisonPairConditions() {
        return Stream.of(Arguments.of("gtAndLt", Filters.gtAndLt("age", 18, 65), Operator.GREATER_THAN, Operator.LESS_THAN),
                Arguments.of("geAndLt", Filters.geAndLt("price", 100, 500), Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN),
                Arguments.of("geAndLe", Filters.geAndLe("score", 0, 100), Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN_OR_EQUAL),
                Arguments.of("gtAndLe", Filters.gtAndLe("temp", -10, 40), Operator.GREATER_THAN, Operator.LESS_THAN_OR_EQUAL));
    }

    private static Stream<Arguments> comparisonPairParameterizedConditions() {
        return Stream.of(Arguments.of("gtAndLt", Filters.gtAndLt("c"), Operator.GREATER_THAN, Operator.LESS_THAN),
                Arguments.of("geAndLt", Filters.geAndLt("c"), Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN),
                Arguments.of("geAndLe", Filters.geAndLe("c"), Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN_OR_EQUAL),
                Arguments.of("gtAndLe", Filters.gtAndLe("c"), Operator.GREATER_THAN, Operator.LESS_THAN_OR_EQUAL));
    }

    private static SqlExpression replacingExpression(final Map<String, Object> target) {
        return new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                target.put("tenantId", 99);
                return super.literal();
            }
        };
    }

    private static Map<String, Object> mapWithUnstableSize() {
        final Map<String, Object> result = new LinkedHashMap<>() {
            private int sizeCalls;

            @Override
            public int size() {
                return sizeCalls++ == 0 ? super.size() : super.size() + 1;
            }

            @Override
            public boolean isEmpty() {
                return false;
            }
        };

        result.put("a", 1);
        result.put("b", 2);
        result.put("c", 3);
        return result;
    }

    @SafeVarargs
    private static <T> Collection<T> collectionWithUnstableSize(final T... values) {
        final List<T> snapshot = Arrays.asList(values);

        return new AbstractCollection<>() {
            private int sizeCalls;

            @Override
            public Iterator<T> iterator() {
                return snapshot.iterator();
            }

            @Override
            public int size() {
                return sizeCalls++ == 0 ? snapshot.size() : snapshot.size() + 1;
            }

            @Override
            public boolean isEmpty() {
                return false;
            }
        };
    }

    public static class AlternateAccount {
        @Column("first_name")
        public String givenName = "Kai";
    }

    public static class AlternateOwner {
        @Column("firstName")
        public String name = "Bob";
        @Column("display_label")
        public String label = "Bea";
        public AlternateAccount account = new AlternateAccount();
    }

    @Table(name = "owners", alias = "o")
    public static class MappedOwner {
        @Column("display_label")
        private String firstName = "Ada";
        private Account accountValue = new Account();
        private transient int reads;

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String name) {
            firstName = name;
        }

        public Account getAccount() {
            reads++;
            return accountValue;
        }

        public void setAccount(final Account account) {
            accountValue = account;
        }
    }

    public static class SerializedOwner {
        @Column("account_json")
        public Account account = new Account().setFirstName("Jo");
        private String name = "Ada";
        private transient int reads;

        public String getName() {
            reads++;
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class NoSelectableProperty {
        private transient String value;

        public String getValue() {
            return value;
        }

        public void setValue(final String value) {
            this.value = value;
        }
    }

    public static class NamedBeanA {
        private String name;

        public NamedBeanA() {
        }

        public NamedBeanA(final String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class NamedBeanB {
        private String name;

        public NamedBeanB() {
        }

        public NamedBeanB(final String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class NestedOwnerBean {
        private NamedBeanA child;

        public NestedOwnerBean() {
        }

        public NestedOwnerBean(final NamedBeanA child) {
            this.child = child;
        }

        public NamedBeanA getChild() {
            return child;
        }

        public void setChild(final NamedBeanA child) {
            this.child = child;
        }
    }

    public static class PairEntityBean {
        private long id;
        private String name;

        public PairEntityBean() {
        }

        public PairEntityBean(final long id, final String name) {
            this.id = id;
            this.name = name;
        }

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class CountingBean {
        int reads;

        public String getName() {
            reads++;
            return "Ada";
        }

        public void setName(final String name) {
            // A writable property lets the bean metadata resolver recognize this fixture.
        }
    }

    public static class Row {
        private int value;
        private Runnable onRead;

        public Row() {
        }

        Row(final int id) {
            value = id;
        }

        public int getId() {
            if (onRead != null) {
                onRead.run();
            }
            return value;
        }

        public void setId(final int id) {
            value = id;
        }
    }

    public static class OtherRow {
        private int id;

        public OtherRow() {
        }

        OtherRow(final int id) {
            this.id = id;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    public static class MissingId {
        public int getOther() {
            return 1;
        }

        public void setOther(final int value) {
        }
    }

    public static class NoProperties {
    }

    public static class TransientRow {
        @Transient
        public int id;
    }

    private static final class SnapshotCollection<T> extends AbstractCollection<T> {
        private final List<T> values;
        private int snapshots;

        SnapshotCollection(final Collection<T> values) {
            this.values = new ArrayList<>(values);
        }

        @Override
        public Object[] toArray() {
            if (++snapshots != 1) {
                throw new AssertionError("External collection snapshotted more than once");
            }
            return values.toArray();
        }

        @Override
        public Iterator<T> iterator() {
            throw new AssertionError("Read the owned snapshot rather than revisiting the external collection");
        }

        @Override
        public int size() {
            return values.size();
        }
    }
}
