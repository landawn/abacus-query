package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SortDirection;
import com.landawn.abacus.query.condition.Criteria.Builder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

public class CriteriaTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testConstructor() {
            Criteria criteria = Criteria.builder().build();
            assertNotNull(criteria);
        }

        @Test
        void testPackageConstructorRejectsDuplicateSingletonClauses() {
            Where first = new Where(Filters.eq("a", 1));
            Where second = new Where(Filters.eq("b", 2));

            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(first, second)));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new Limit(10), new Limit(20))));
        }

        @Test
        void testPackageConstructorRejectsNonClauseCondition() {
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(Filters.eq("id", 1))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new FakeClauseCondition(Operator.WHERE))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new FakeClauseCondition(Operator.JOIN))));
        }

        @Test
        void testPackageConstructorRejectsNullConditionElement() {
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList((Condition) null)));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new NullOperatorCondition())));
        }

        @Test
        void testPackageConstructorRejectsUnsupportedAndWrongConcreteClauses() {
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new FakeClauseCondition(Operator.OFFSET))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new FakeClauseCondition(Operator.FOR_UPDATE))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new WrongConcreteClause(Operator.WHERE))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, Arrays.asList(new WrongConcreteClause(Operator.UNION))));
        }

        @Test
        void testConstructorRejectsDuplicateOfEverySingletonClauseType() {
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, List.of(new Where(Filters.eq("a", 1)), new Where(Filters.eq("b", 2)))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, List.of(new GroupBy("a"), new GroupBy("b"))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, List.of(new Having(Filters.gt("a", 1)), new Having(Filters.gt("b", 2)))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, List.of(new OrderBy("a"), new OrderBy("b"))));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, List.of(new Limit(5), new Limit(10))));
        }

        @Test
        void testPackageConstructorValidatesTheSameSnapshotItStores() {
            final Where valid = new Where(Filters.eq("id", 1));
            final Condition invalid = Filters.eq("unexpected", 2);
            final List<Condition> changing = new AbstractList<>() {
                private int iteratorCount;

                @Override
                public Iterator<Condition> iterator() {
                    return Collections.singletonList(iteratorCount++ == 0 ? valid : invalid).iterator();
                }

                @Override
                public Condition get(final int index) {
                    if (index != 0) {
                        throw new IndexOutOfBoundsException(index);
                    }

                    return iteratorCount == 0 ? valid : invalid;
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            final Criteria criteria = new Criteria(null, changing);

            assertEquals(valid, criteria.where());
            assertEquals(Collections.singletonList(valid), criteria.conditions());
        }

        @Test
        void testEmptyCriteria_CollectionsAndEquality() {
            Criteria left = Criteria.builder().build();
            Criteria right = Criteria.builder().build();
            Criteria distinct = Criteria.builder().selectModifier("DISTINCT").build();

            assertTrue(left.joins().isEmpty());
            assertTrue(left.setOperations().isEmpty());
            assertTrue(left.findConditions(Operator.WHERE).isEmpty());
            assertTrue(left.parameters().isEmpty());
            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
            assertNotEquals(left, distinct);
        }

        @Test
        void testClauseSortingUsesTheValidatedOperatorOnce() {
            final Where where = new Where(Filters.eq("id", 1)) {
                private int reads;

                @Override
                public Operator operator() {
                    return reads++ == 0 ? Operator.WHERE : Operator.LIMIT;
                }
            };
            final OrderBy order = new OrderBy("id");
            final Criteria criteria = new Criteria(null, List.of(order, where));
            assertSame(where, criteria.where());
            assertSame(order, criteria.orderBy());
            assertEquals(List.of(where, order), criteria.conditions());
        }

        @Test
        void testEmptyCriteria() {
            Criteria criteria = Criteria.builder().build();
            assertTrue(criteria.conditions().isEmpty());
            assertTrue(criteria.joins().isEmpty());
        }

        @Test
        void testPackageConstructorDefensivelyCopiesConditions() {
            List<Condition> source = new ArrayList<>();
            source.add(new Where(Filters.eq("id", 1)));

            Criteria criteria = new Criteria(null, source);
            int hashCode = criteria.hashCode();
            source.clear();

            assertEquals(1, criteria.conditions().size());
            assertEquals(Arrays.asList(1), criteria.parameters());
            assertEquals(hashCode, criteria.hashCode());
            assertEquals(" WHERE id = 1", criteria.toSql(NamingPolicy.NO_CHANGE));
        }
    }

    @Nested
    class Accessors {
        // The stored order is SQL clause order, and JOINs and set operations keep their relative insertion order.
        @Test
        void testConditionsAreInSqlClauseOrderAndJoinsKeepInsertionOrder() {
            final SubQuery s1 = Filters.subQuery("SELECT id FROM s1");
            final SubQuery s2 = Filters.subQuery("SELECT id FROM s2");
            final Criteria c = Criteria.builder()
                    .limit(5)
                    .union(s1)
                    .orderBy("o")
                    .having(Filters.gt("h", 1))
                    .leftJoin("j1", Filters.on("a", "b"))
                    .groupBy("g")
                    .except(s2)
                    .where(Filters.eq("w", 2))
                    .innerJoin("j2", Filters.on("c", "d"))
                    .build();

            final List<Operator> operators = new ArrayList<>();
            c.conditions().forEach(cond -> operators.add(cond.operator()));
            assertEquals(List.of(Operator.LEFT_JOIN, Operator.INNER_JOIN, Operator.WHERE, Operator.GROUP_BY, Operator.HAVING, Operator.UNION, Operator.EXCEPT,
                    Operator.ORDER_BY, Operator.LIMIT), operators);
            assertEquals(" LEFT JOIN j1 ON a = b INNER JOIN j2 ON c = d WHERE w = 2 GROUP BY g HAVING h > 1 UNION SELECT id FROM s1 EXCEPT SELECT id FROM s2"
                    + " ORDER BY o LIMIT 5", c.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(2, 1), c.parameters());

            // JOINs (and set operations) in a different relative order are a different query.
            final Criteria swappedJoins = Criteria.builder().innerJoin("j2", Filters.on("c", "d")).leftJoin("j1", Filters.on("a", "b")).build();
            final Criteria joins = Criteria.builder().leftJoin("j1", Filters.on("a", "b")).innerJoin("j2", Filters.on("c", "d")).build();
            assertNotEquals(joins, swappedJoins);

            // toBuilder() round-trips the sorted criteria.
            assertEquals(c, c.toBuilder().build());
        }

        @Test
        void testGetJoins() {
            Criteria criteria = Criteria.builder().build();
            List<Join> joins = criteria.joins();
            assertNotNull(joins);
        }

        @Test
        void testGetJoinsMultipleTypes() {
            Criteria criteria = Criteria.builder()
                    .join("orders", Filters.expr("id = order_id"))
                    .join(new LeftJoin("payments", Filters.expr("id = payment_id")))
                    .join(new RightJoin("products", Filters.expr("id = product_id")))
                    .build();

            List<Join> joins = criteria.joins();
            assertEquals(3, joins.size());
        }

        @Test
        void testGetWhere() {
            Criteria criteria = Criteria.builder().build();
            Clause where = criteria.where();
            assertNull(where);
        }

        @Test
        void testGetGroupBy() {
            Criteria criteria = Criteria.builder().build();
            Clause groupBy = criteria.groupBy();
            assertNull(groupBy);
        }

        @Test
        void testGetHaving() {
            Criteria criteria = Criteria.builder().build();
            Clause having = criteria.having();
            assertNull(having);
        }

        @Test
        void testGetSetOperationsWithoutSetClauses() {
            Criteria criteria = Criteria.builder().build();
            List<Clause> aggregation = criteria.setOperations();
            assertNotNull(aggregation);
        }

        @Test
        void testGetSetOperationsReturnsEmptyListByDefault() {
            Criteria criteria = Criteria.builder().build();
            List<Clause> aggregations = criteria.setOperations();
            assertNotNull(aggregations);
            assertTrue(aggregations.isEmpty());
        }

        /**
         * Second-pass locking test: setOperations() returns set-op clauses in insertion order.
         */
        @Test
        void testGetSetOperationsOrderedAndTyped() {
            final SubQuery a = new SubQuery("a", Arrays.asList("id"), null);
            final SubQuery b = new SubQuery("b", Arrays.asList("id"), null);
            final SubQuery c = new SubQuery("c", Arrays.asList("id"), null);
            final Criteria crit = Criteria.builder().intersect(a).union(b).except(c).build();

            final List<Clause> ops = crit.setOperations();
            assertEquals(3, ops.size());
            assertEquals(Operator.INTERSECT, ops.get(0).operator());
            assertEquals(Operator.UNION, ops.get(1).operator());
            assertEquals(Operator.EXCEPT, ops.get(2).operator());
        }

        @Test
        void testGetOrderBy() {
            Criteria criteria = Criteria.builder().build();
            Clause orderBy = criteria.orderBy();
            assertNull(orderBy);
        }

        @Test
        void testGetLimit() {
            Criteria criteria = Criteria.builder().build();
            Limit limit = criteria.limit();
            assertNull(limit);
        }

        @Test
        void testClauseAccessorsAcrossAllClauseCombinations() {
            final SubQuery sub = new SubQuery("SELECT id FROM t");
            final List<List<Condition>> groups = List.of(List.of(new CrossJoin("a"), new NaturalJoin("b")), List.of(new Where(Filters.eq("id", 1))),
                    List.of(new GroupBy("owner")), List.of(new Having(Filters.gt("COUNT(*)", 2))), List.of(new Union(sub), new Intersect(sub)),
                    List.of(new OrderBy("id")), List.of(new Limit(20)));

            for (int mask = 0; mask < 1 << groups.size(); mask++) {
                final List<Condition> expected = new ArrayList<>();
                final List<Condition> input = new ArrayList<>();
                for (int i = 0; i < groups.size(); i++) {
                    if ((mask & (1 << i)) != 0) {
                        expected.addAll(groups.get(i));
                        input.addAll(0, groups.get(i));
                    }
                }

                final Criteria criteria = new Criteria(null, input);
                final List<Condition> actual = new ArrayList<>(criteria.joins());
                for (final Condition clause : Arrays.asList(criteria.where(), criteria.groupBy(), criteria.having())) {
                    if (clause != null) {
                        actual.add(clause);
                    }
                }
                actual.addAll(criteria.setOperations());
                if (criteria.orderBy() != null) {
                    actual.add(criteria.orderBy());
                }
                if (criteria.limit() != null) {
                    actual.add(criteria.limit());
                }
                assertEquals(expected, actual, "clause combination " + mask);
                for (final Condition clause : expected) {
                    assertEquals(List.of(clause), criteria.findConditions(clause.operator()));
                }
            }
        }

        @Test
        void testConditions() {
            Criteria criteria = Criteria.builder().build();
            List<Condition> conditions = criteria.conditions();
            assertNotNull(conditions);
        }

        @Test
        void testConditionsMultipleTypes() {
            Criteria criteria = Criteria.builder().where(Filters.equal("name", "John")).groupBy("department").having("COUNT(*) > 5").orderBy("name").build();

            List<Condition> conditions = criteria.conditions();
            assertNotNull(conditions);
            assertTrue(conditions.size() > 0);
        }

        @Test
        void testGetNullClauses() {
            Criteria criteria = Criteria.builder().build();

            // All clauses should be null initially
            assertNull(criteria.where());
            assertNull(criteria.groupBy());
            assertNull(criteria.having());
            assertNull(criteria.orderBy());
            assertNull(criteria.limit());
            assertNull(criteria.selectModifier());
        }

        @Test
        void testFindConditionsNullOperatorReturnsEmpty() {
            Criteria criteria = Criteria.builder().crossJoin("orders").where(Filters.equal("status", "active")).build();
            assertTrue(criteria.findConditions(null).isEmpty());
        }

        @Test
        void testFindConditionsSeparatesJoinsFromWhere() {
            Criteria criteria = Criteria.builder()
                    .join("orders", Filters.on("a", "b"))
                    .join("products", Filters.on("c", "d"))
                    .where(Filters.eq("status", "active"))
                    .build();

            List<Condition> joins = criteria.findConditions(Operator.JOIN);
            assertEquals(2, joins.size());

            List<Condition> wheres = criteria.findConditions(Operator.WHERE);
            assertEquals(1, wheres.size());
        }

        @Test
        void testGetByOperator() {
            Criteria criteria = Criteria.builder().where(Filters.equal("name", "John")).build();
            List<Condition> whereConditions = criteria.findConditions(Operator.WHERE);
            assertNotNull(whereConditions);
        }

        @Test
        void testGetByOperatorMultiple() {
            // The builder replaces where when called multiple times
            Criteria criteria = Criteria.builder().where(Filters.equal("status", "active")).where(Filters.equal("type", "premium")).build();

            List<Condition> whereConditions = criteria.findConditions(Operator.WHERE);
            assertEquals(1, whereConditions.size());
        }

        @Test
        void testEmptyConditionsAndFindConditionsReturnEmptySingleton() {
            final Criteria empty = Criteria.builder().build();
            assertSame(ImmutableList.empty(), empty.conditions());
            assertSame(ImmutableList.empty(), empty.findConditions(null));
            assertSame(ImmutableList.empty(), empty.findConditions(Operator.WHERE));

            final Criteria withClauses = Criteria.builder()
                    .join("o1", Filters.on("a", "b"))
                    .join("o2", Filters.on("c", "d"))
                    .where(Filters.eq("status", "active"))
                    .build();
            assertSame(ImmutableList.empty(), withClauses.findConditions(null));
            assertSame(ImmutableList.empty(), withClauses.findConditions(Operator.HAVING));
            assertEquals(2, withClauses.findConditions(Operator.JOIN).size());
            assertEquals(1, withClauses.findConditions(Operator.WHERE).size());
        }

        @Test
        void testFindConditionsForNonCriteriaInterleavedAndSingletonConditions() {
            final Join left1 = new LeftJoin("t1", Filters.on("a", "b"));
            final Join inner1 = new InnerJoin("t2", Filters.on("c", "d"));
            final Join left2 = new LeftJoin("t3", Filters.on("e", "f"));
            final Union union1 = new Union(Filters.subQuery("SELECT id FROM s1"));
            final Intersect intersect1 = new Intersect(Filters.subQuery("SELECT id FROM s2"));
            final Union union2 = new Union(Filters.subQuery("SELECT id FROM s3"));

            final Criteria criteria = Criteria.builder()
                    .join(left1, inner1, left2)
                    .where(Filters.eq("active", true))
                    .groupBy("dept")
                    .having(Filters.gt("COUNT(*)", 1))
                    .add(union1)
                    .add(intersect1)
                    .add(union2)
                    .orderBy("dept")
                    .limit(10)
                    .build();

            // Non-Criteria operators return the shared empty list.
            for (final Operator nonCriteria : Arrays.asList(null, Operator.EQUAL, Operator.AND, Operator.ON, Operator.USING, Operator.OFFSET,
                    Operator.FOR_UPDATE)) {
                assertSame(ImmutableList.empty(), criteria.findConditions(nonCriteria), String.valueOf(nonCriteria));
            }

            // Interleaved joins sharing MASK_JOIN return matches in order without stopping at sibling join types.
            assertEquals(List.of(left1, left2), criteria.findConditions(Operator.LEFT_JOIN));
            assertEquals(List.of(inner1), criteria.findConditions(Operator.INNER_JOIN));
            assertSame(ImmutableList.empty(), criteria.findConditions(Operator.RIGHT_JOIN));

            // Interleaved set operations sharing MASK_SET_OP return matches in order without stopping at sibling set-op types.
            assertEquals(List.of(union1, union2), criteria.findConditions(Operator.UNION));
            assertEquals(List.of(intersect1), criteria.findConditions(Operator.INTERSECT));
            assertSame(ImmutableList.empty(), criteria.findConditions(Operator.EXCEPT));

            // Singleton clauses return a 1-element list holding the exact clause instance.
            assertEquals(1, criteria.findConditions(Operator.WHERE).size());
            assertSame(criteria.where(), criteria.findConditions(Operator.WHERE).get(0));
            assertEquals(1, criteria.findConditions(Operator.GROUP_BY).size());
            assertSame(criteria.groupBy(), criteria.findConditions(Operator.GROUP_BY).get(0));
            assertEquals(1, criteria.findConditions(Operator.HAVING).size());
            assertSame(criteria.having(), criteria.findConditions(Operator.HAVING).get(0));
            assertEquals(1, criteria.findConditions(Operator.ORDER_BY).size());
            assertSame(criteria.orderBy(), criteria.findConditions(Operator.ORDER_BY).get(0));
            assertEquals(1, criteria.findConditions(Operator.LIMIT).size());
            assertSame(criteria.limit(), criteria.findConditions(Operator.LIMIT).get(0));
        }
    }

    @Nested
    class Parameters {
        // testClear removed - Criteria is now immutable
        @Test
        void testParameters() {
            Criteria criteria = Criteria.builder().where(Filters.equal("age", 30)).build();
            List<Object> params = criteria.parameters();
            assertNotNull(params);
        }

        @Test
        void testParametersArrayCopyIsNotSharedAcrossCalls() {
            // Criteria.parameters() is not memoized: each call must hand out the constituent condition's fresh defensive copy.
            final Criteria criteria = Criteria.builder().where(Filters.eq("payload", new byte[] { 1 })).build();

            final byte[] first = (byte[]) criteria.parameters().get(0);
            first[0] = 9;

            assertTrue(Arrays.equals(new byte[] { 1 }, (byte[]) criteria.parameters().get(0)));
            assertEquals(" WHERE payload = '[1]'", criteria.toString());
        }

        @Test
        void testParametersEmpty() {
            Criteria criteria = Criteria.builder().build();
            List<Object> params = criteria.parameters();
            assertNotNull(params);
            assertTrue(params.isEmpty());
        }

        @Test
        void testParametersHonoursSubclassOverridingOnlyParametersWhenNested() {
            // a subclass that overrides parameters() but not appendParametersTo(List) must be honoured inside Criteria
            final And customAnd = new And(Filters.eq("a", 1)) {
                private static final long serialVersionUID = 1L;

                @Override
                public ImmutableList<Object> parameters() {
                    final List<Object> extended = new ArrayList<>();
                    extended.add("extra");
                    extended.addAll(super.parameters());
                    return ImmutableList.wrap(extended);
                }
            };

            final Where customWhere = new Where(Filters.eq("w", 1)) {
                private static final long serialVersionUID = 1L;

                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.of("whereExtra");
                }
            };

            assertEquals(List.of("extra", 1), Criteria.builder().where(customAnd).build().parameters());
            assertEquals(List.of("extra", 1, 2), Criteria.builder().where(Filters.and(customAnd, Filters.eq("b", 2))).build().parameters());
            assertEquals(List.of("whereExtra"), Criteria.builder().where(customWhere).build().parameters());
            assertEquals(List.of("open", "whereExtra", 3),
                    Criteria.builder()
                            .join(Filters.innerJoin("orders o", Filters.eq("o.status", "open")))
                            .where(customWhere)
                            .having(Filters.gt("cnt", 3))
                            .build()
                            .parameters());

            // and a Criteria nested in a cell is itself still walked correctly
            final Criteria criteria = Criteria.builder().where(customAnd).having(Filters.gt("cnt", 3)).limit(10).build();
            assertEquals(List.of("extra", 1, 3), criteria.parameters());
            assertEquals(List.of("extra", 1, 3), Filters.exists(Filters.subQuery("t", List.of("id"), criteria)).parameters());

            assertEquals(List.of("whereExtra"), customWhere.parameters());
            final Criteria whereCriteria = Criteria.builder().where(customWhere).having(Filters.gt("cnt", 3)).build();
            assertEquals(List.of("whereExtra", 3), whereCriteria.parameters());
            assertEquals(List.of("whereExtra", 3), Filters.exists(Filters.subQuery("t", List.of("id"), whereCriteria)).parameters());
            assertEquals(List.of(0, "whereExtra", 3, 2),
                    Filters.and(Filters.eq("z", 0), Filters.not(Filters.exists(Filters.subQuery("t", List.of("id"), whereCriteria))), Filters.eq("b", 2))
                            .parameters());
        }

        @Test
        void testParametersIncludesGroupByAndOrderByConditions() {
            Criteria criteria = Criteria.builder().groupBy(Filters.equal("department", "Engineering")).orderBy(Filters.equal("priority", "HIGH")).build();

            List<Object> params = criteria.parameters();
            assertEquals(Arrays.asList("Engineering", "HIGH"), params);
        }

        /**
         * Second-pass locking test: {@code parameters()} must collect parameters from every
         * clause (joins, where, groupBy, having, set ops, orderBy, limit) in SQL emission order.
         */
        @Test
        void testParametersOrderingAcrossAllClauses() {
            final SubQuery sub = new SubQuery("u2", Arrays.asList("id"), Filters.eq("subParam", 100));
            final Criteria criteria = Criteria.builder()
                    .leftJoin("orders", Filters.eq("joinP", 1))
                    .where(Filters.eq("whereP", 2))
                    .having(Filters.gt("havingP", 3))
                    .union(sub)
                    .build();

            final List<Object> params = criteria.parameters();
            // Expected order per SQL emission: join, where, groupBy, having, setOps, orderBy, limit
            assertEquals(Arrays.asList(1, 2, 3, 100), params);
        }

        @Test
        void testParametersWithMultipleConditions() {
            Criteria criteria = Criteria.builder()
                    .where(Filters.equal("name", "John"))
                    .where(Filters.equal("age", 30))
                    .where(Filters.equal("status", "active"))
                    .build();

            List<Object> params = criteria.parameters();
            assertNotNull(params);
        }

        @Test
        void testParametersBuildsANewListPerCallEvenForASingleClause() {
            final Criteria single = Criteria.builder().where(Filters.eq("a", 1)).build();
            assertEquals(List.of(1), single.parameters());
            org.junit.jupiter.api.Assertions.assertNotSame(single.where().parameters(), single.parameters());
            org.junit.jupiter.api.Assertions.assertNotSame(single.parameters(), single.parameters());

            final Criteria multi = Criteria.builder().where(Filters.eq("a", 1)).having(Filters.gt("COUNT(*)", 2)).build();
            assertEquals(List.of(1, 2), multi.parameters());
            org.junit.jupiter.api.Assertions.assertNotSame(multi.parameters(), multi.parameters());

            // A previously returned list does not follow a clause whose own parameters() is a live view.
            final List<Object> backing = new java.util.ArrayList<>(List.of(1));
            final Criteria live = Criteria.builder().where(new Where(Filters.eq("a", 1)) {
                @Override
                public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                    return com.landawn.abacus.util.ImmutableList.wrap(backing);
                }
            }).build();
            final List<Object> earlier = live.parameters();
            backing.set(0, 2);
            assertEquals(List.of(1), earlier);
        }

        @Test
        void testAppendParametersToRetainsExistingValuesAndClauseOrder() {
            final List<Object> bindings = new ArrayList<>(List.of("existing"));
            final Criteria criteria = Criteria.builder().having(Filters.gt("COUNT(*)", 2)).where(Filters.eq("id", 7)).build();
            criteria.appendParametersTo(bindings);
            assertEquals(List.of("existing", 7, 2), bindings);
            Criteria.builder().build().appendParametersTo(bindings);
            assertEquals(List.of("existing", 7, 2), bindings);
        }

        @Test
        void testHookOverrideDelegatingToParametersDoesNotRecurse() {
            // Criteria.parameters() never calls the overridable appendParametersTo hook (both share a private helper),
            // so the natural "keep them consistent" override out.addAll(parameters()) cannot recurse into itself
            final List<Condition> clauses = List.of(new Where(Filters.eq("a", 1)), new Having(Filters.gt("cnt", 3)));
            final Criteria hookOnly = new Criteria(null, clauses) {
                @Override
                protected void appendParametersTo(final List<Object> out) {
                    out.addAll(parameters());
                }
            };
            final Criteria tagged = new Criteria(null, clauses) {
                @Override
                public ImmutableList<Object> parameters() {
                    final List<Object> extended = new ArrayList<>();
                    extended.add("tag");
                    extended.addAll(super.parameters());
                    return ImmutableList.wrap(extended);
                }

                @Override
                protected void appendParametersTo(final List<Object> out) {
                    out.addAll(parameters());
                }
            };

            assertEquals(List.of(1, 3), hookOnly.parameters());
            assertEquals(List.of("tag", 1, 3), tagged.parameters());

            for (final Criteria criteria : List.of(hookOnly, tagged)) {
                final List<Object> expected = criteria.parameters();
                final List<Object> out = new ArrayList<>();
                criteria.appendParametersTo(out);
                assertEquals(expected, out);
                assertEquals(expected, Filters.exists(Filters.subQuery("t", List.of("id"), criteria)).parameters());
                final List<Object> withTail = new ArrayList<>(expected);
                withTail.add(2);
                assertEquals(withTail, Filters.and(Filters.exists(Filters.subQuery("t", List.of("id"), criteria)), Filters.eq("b", 2)).parameters());
                assertEquals(withTail,
                        Criteria.builder()
                                .where(Filters.or(Filters.in("id", Filters.subQuery("t", List.of("id"), criteria)), Filters.eq("b", 2)))
                                .build()
                                .parameters());
            }
        }

        @Test
        void testSingleClauseCriteriaAppendParametersFastPath() {
            final Criteria single = Criteria.builder().where(Filters.and(Filters.eq("a", 1), Filters.eq("b", 2))).build();
            assertEquals(List.of(1, 2), single.parameters());

            final List<Object> out = new ArrayList<>();
            single.appendParametersTo(out);
            assertEquals(List.of(1, 2), out);

            assertSame(ImmutableList.empty(), Criteria.builder().limit(10).build().parameters());
            assertEquals("DISTINCT", Criteria.builder().distinctOn("\u00A0").build().selectModifier());
            assertEquals("DISTINCT ON (-- Keep comments\n/* x */ dept)",
                    Criteria.builder().distinctOn("-- Keep comments\n/* x */ dept").build().selectModifier());

            final Criteria replaced = Criteria.builder()
                    .where(Filters.eq("a", 1))
                    .having(Filters.eq("h", 2))
                    .where(Filters.eq("a", 10))
                    .having(Filters.eq("h", 20))
                    .limit(5)
                    .build();
            assertEquals(" WHERE a = 10 HAVING h = 20 LIMIT 5", replaced.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(10, 20), replaced.parameters());
        }
    }

    @Nested
    class Rendering {
        @Test
        void testNullNamingPolicyIsNormalizedBeforeRenderingClauses() {
            final Where where = new Where(Filters.eq("firstName", "Ada")) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "WHERE " + java.util.Objects.requireNonNull(namingPolicy, "namingPolicy").convert("firstName") + " = 'Ada'";
                }
            };
            final Criteria criteria = Criteria.builder().where(where).build();

            assertEquals(" WHERE firstName = 'Ada'", criteria.toSql(null));
            assertEquals(" WHERE first_name = 'Ada'", criteria.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToString() {
            Criteria criteria = Criteria.builder()
                    .distinct()
                    .join("orders", Filters.eq("users.id", "orders.user_id"))
                    .where(Filters.eq("status", "active"))
                    .groupBy("department")
                    .having(Filters.gt("COUNT(*)", 5))
                    .orderBy("department")
                    .limit(10)
                    .build();

            String result = criteria.toString();

            // Verify order of clauses
            assertTrue(result.indexOf("DISTINCT") < result.indexOf("JOIN"));
            assertTrue(result.indexOf("JOIN") < result.indexOf("WHERE"));
            assertTrue(result.indexOf("WHERE") < result.indexOf("GROUP BY"));
            assertTrue(result.indexOf("GROUP BY") < result.indexOf("HAVING"));
            assertTrue(result.indexOf("HAVING") < result.indexOf("ORDER BY"));
            assertTrue(result.indexOf("ORDER BY") < result.indexOf("LIMIT"));
        }

        @Test
        void testToStringEmptyCriteria() {
            Criteria criteria = Criteria.builder().build();
            String sql = criteria.toSql(com.landawn.abacus.util.NamingPolicy.SNAKE_CASE);
            assertNotNull(sql);
        }

        /**
         * Rendering the same Criteria with alternating naming policies must always return the value for the
         * requested policy. (Originally guarded the since-removed single-slot toString cache; kept because the
         * per-policy rendering contract must hold regardless of any internal memoization.)
         */
        @Test
        void testToStringReturnsValuePerNamingPolicy() {
            Criteria criteria = Criteria.builder().where(Filters.eq("firstName", "John")).orderBy("lastName").build();

            for (int i = 0; i < 100; i++) {
                String noChange = criteria.toSql(NamingPolicy.NO_CHANGE);
                assertTrue(noChange.contains("firstName = 'John'") && noChange.contains("lastName"), "NO_CHANGE render wrong: " + noChange);

                String snake = criteria.toSql(NamingPolicy.SNAKE_CASE);
                assertTrue(snake.contains("first_name = 'John'") && snake.contains("last_name"), "SNAKE_CASE render wrong: " + snake);

                String screaming = criteria.toSql(NamingPolicy.SCREAMING_SNAKE_CASE);
                assertTrue(screaming.contains("FIRST_NAME = 'John'") && screaming.contains("LAST_NAME"), "SCREAMING_SNAKE_CASE render wrong: " + screaming);
            }
        }

        @Test
        void testToStringWithNamingPolicy() {
            Criteria criteria = Criteria.builder().distinct().where(Filters.equal("isActive", true)).orderBy("createdDate", SortDirection.DESC).build();

            String sql = criteria.toSql(com.landawn.abacus.util.NamingPolicy.SNAKE_CASE);
            assertNotNull(sql);
            assertTrue(sql.contains("DISTINCT"));
        }

        @Test
        void testToSqlTerminatesTrailingLineCommentOnSingleAndLastClauseAndSelectModifierOnly() {
            // SelectModifier-only Criteria (size == 0) terminates the modifier's trailing line comment too, so appended SQL stays live.
            final Criteria modifierOnly = Criteria.builder().selectModifier("DISTINCT -- mod").build();
            assertEquals(" DISTINCT -- mod\n", modifierOnly.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(" DISTINCT", Criteria.builder().selectModifier("DISTINCT").build().toSql(NamingPolicy.NO_CHANGE));

            // Single-clause Criteria (size == 1) terminates a trailing line comment on its clause, with or without selectModifier.
            final Criteria singleUnion = Criteria.builder().union(new SubQuery("SELECT id FROM t -- single")).build();
            assertEquals(" UNION SELECT id FROM t -- single\n", singleUnion.toSql(NamingPolicy.NO_CHANGE));

            final Where trailingWhere = new Where(Filters.eq("active", true)) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "WHERE active = true -- where comment";
                }
            };
            assertEquals(" WHERE active = true -- where comment\n", Criteria.builder().where(trailingWhere).build().toSql(NamingPolicy.NO_CHANGE));

            final Criteria modifierAndSingle = Criteria.builder().selectModifier("DISTINCT -- mod").union(new SubQuery("SELECT id FROM t -- single")).build();
            assertEquals(" DISTINCT -- mod\n UNION SELECT id FROM t -- single\n", modifierAndSingle.toSql(NamingPolicy.NO_CHANGE));

            // Multi-clause Criteria terminates a trailing line comment on the last clause (as well as earlier clauses).
            final Criteria multiLastComment = Criteria.builder().where(Filters.eq("active", true)).union(new SubQuery("SELECT id FROM t -- last")).build();
            assertEquals(" WHERE active = true UNION SELECT id FROM t -- last\n", multiLastComment.toSql(NamingPolicy.NO_CHANGE));

            final Criteria multiAllComments = Criteria.builder()
                    .selectModifier("DISTINCT -- mod")
                    .where(trailingWhere)
                    .union(new SubQuery("SELECT id FROM t -- last"))
                    .build();
            assertEquals(" DISTINCT -- mod\n WHERE active = true -- where comment\n UNION SELECT id FROM t -- last\n",
                    multiAllComments.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testChainedOperations() {
            Criteria criteria = Criteria.builder()
                    .where(Filters.equal("status", "active"))
                    .groupBy("department")
                    .having("COUNT(*) > 5")
                    .orderByDesc("created_date")
                    .limit(10)
                    .build();
            assertNotNull(criteria);
            assertNotNull(criteria.where());
            assertNotNull(criteria.groupBy());
            assertNotNull(criteria.having());
            assertNotNull(criteria.orderBy());
            assertNotNull(criteria.limit());
        }

        @Test
        void testComplexCriteria() {
            Criteria criteria = Criteria.builder()
                    .distinct()
                    .join("orders", Filters.expr("users.id = orders.user_id"))
                    .where(Filters.and(Filters.equal("users.status", "active"), Filters.gt("orders.total", 100)))
                    .groupBy("users.department")
                    .having(Filters.gt("COUNT(*)", 5))
                    .orderBy("COUNT(*)", SortDirection.DESC)
                    .limit(10)
                    .build();

            assertNotNull(criteria.selectModifier());
            assertEquals(1, criteria.joins().size());
            assertNotNull(criteria.where());
            assertNotNull(criteria.groupBy());
            assertNotNull(criteria.having());
            assertNotNull(criteria.orderBy());
            assertNotNull(criteria.limit());
        }

        // --- Regression: the internal clause methods must not recurse through the public add(Condition). ---
        @Test
        void testInternalClauseMethodsDoNotRecurse() {
            Criteria c = Criteria.builder()
                    .where(Filters.eq("status", "active"))
                    .groupBy("dept")
                    .having(Filters.gt("COUNT(*)", 1))
                    .orderBy("name")
                    .limit(10)
                    .union(Filters.subQuery("SELECT 1"))
                    .join("orders", Filters.on("users.id", "orders.user_id"))
                    .build();

            assertNotNull(c);
            assertNotNull(c.where());
            assertNotNull(c.groupBy());
            assertNotNull(c.having());
            assertNotNull(c.orderBy());
            assertNotNull(c.limit());
            assertEquals(1, c.joins().size());
        }

        @Test
        void testMultipleAggregations() {
            com.landawn.abacus.query.condition.SubQuery subQuery1 = Filters.subQuery("SELECT * FROM archived");
            com.landawn.abacus.query.condition.SubQuery subQuery2 = Filters.subQuery("SELECT * FROM deleted");

            Criteria criteria = Criteria.builder().union(subQuery1).unionAll(subQuery2).build();

            List<Clause> aggregations = criteria.setOperations();
            assertEquals(2, aggregations.size());
        }
    }

    @Nested
    class Equality {
        @Test
        void testHashCode() {
            Criteria c1 = Criteria.builder().where(Filters.equal("status", "active")).build();
            Criteria c2 = Criteria.builder().where(Filters.equal("status", "active")).build();

            // HashCode should be consistent
            assertEquals(c1.hashCode(), c1.hashCode());
            assertNotNull(c2.hashCode());
        }

        @Test
        void testHashCodeTracksMutableValueInClause() {
            // Array values are snapshotted at construction: a later mutation of the caller's array is invisible to
            // the condition, so equals/hashCode/toSql all keep reflecting the value as it was when the clause was built.
            final byte[] value = { 1 };
            final Criteria criteria = Criteria.builder().where(Filters.eq("payload", value)).build();
            final int hashBeforeMutation = criteria.hashCode();

            value[0] = 2;

            final Criteria equalToSnapshot = Criteria.builder().where(Filters.eq("payload", new byte[] { 1 })).build();
            assertEquals(equalToSnapshot, criteria);
            assertEquals(equalToSnapshot.hashCode(), criteria.hashCode());
            assertEquals(hashBeforeMutation, criteria.hashCode());
            assertEquals(" WHERE payload = '[1]'", criteria.toSql(NamingPolicy.NO_CHANGE));

            final Criteria mutatedValue = Criteria.builder().where(Filters.eq("payload", new byte[] { 2 })).build();
            assertNotEquals(mutatedValue, criteria);
        }

        @Test
        void testHashKeepsAZeroSum() {
            int criteriaPrefix = 17;
            criteriaPrefix = (criteriaPrefix * 31) + 0;
            final int neededWhere = -(criteriaPrefix * 31) - 31;
            assertNotEquals(0, neededWhere);

            int wherePrefix = 17;
            wherePrefix = (wherePrefix * 31) + Operator.WHERE.hashCode();
            final int neededEqual = neededWhere - (wherePrefix * 31);
            assertNotEquals(0, neededEqual);

            final Equal equal = equalWithHash(neededEqual);
            assertEquals(neededEqual, equal.hashCode());
            assertEquals(neededWhere, new Where(equal).hashCode());

            final Criteria criteria = Criteria.builder().where(equal).build();
            assertNull(criteria.selectModifier());
            assertEquals(1, criteria.conditions().size());
            assertEquals(0, criteria.hashCode());
        }

        @Test
        void testEquals() {
            Criteria c1 = Criteria.builder().distinct().where(Filters.equal("status", "active")).build();
            Criteria c2 = Criteria.builder().distinct().where(Filters.equal("status", "active")).build();

            // Test self-equality
            assertEquals(c1, c1);

            // Test equality with same content
            assertEquals(c1, c2);

            // Test inequality
            Criteria c3 = Criteria.builder().where(Filters.equal("status", "inactive")).build();
            assertFalse(c1.equals(c3));

            // Test null
            assertFalse(c1.equals(null));

            // Test different type
            assertFalse(c1.equals("string"));
        }

        // Equals/hashCode do not depend on the order the clauses were set; conditions() is in SQL clause order.
        @Test
        void testEqualsIgnoresClauseSettingOrder() {
            final Criteria orderByFirst = Criteria.builder().orderBy("x").where(Filters.eq("b", 2)).build();
            final Criteria whereFirst = Criteria.builder().where(Filters.eq("b", 2)).orderBy("x").build();

            assertEquals(whereFirst.toSql(NamingPolicy.NO_CHANGE), orderByFirst.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(whereFirst, orderByFirst);
            assertEquals(whereFirst.hashCode(), orderByFirst.hashCode());
            assertEquals(whereFirst.conditions(), orderByFirst.conditions());
            assertEquals(Operator.WHERE, orderByFirst.conditions().get(0).operator());
            assertEquals(Operator.ORDER_BY, orderByFirst.conditions().get(1).operator());
        }

        private static Equal equalWithHash(final int target) {
            final String propName = "age";
            int prefix = 17;
            prefix = (prefix * 31) + propName.hashCode();
            prefix = (prefix * 31) + Operator.EQUAL.hashCode();
            return new Equal(propName, target - (prefix * 31));
        }
    }

    @Nested
    class ClauseValidation {
        @Test
        void testBuilderRejectsCustomClauseSubclassesForTypedSingletonClauses() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(new CustomWhereClause()).build());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(new CustomGroupByClause()).build());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(new CustomHavingClause()).build());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(new CustomOrderByClause()).build());
        }

        @Test
        void testCheckCondition_RejectsClauseOperatorWithoutClauseType() {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> invokeCheckCondition(Criteria.builder(), new FakeClauseCondition(Operator.WHERE)));

            assertTrue(error.getMessage().contains("must be an instance of Where, but was: FakeClauseCondition"), error.getMessage());
        }

        @Test
        void testCheckCondition_RejectsJoinOperatorWithoutJoinType() {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> invokeCheckCondition(Criteria.builder(), new FakeClauseCondition(Operator.JOIN)));

            assertTrue(error.getMessage().contains("must be an instance of Join"));
        }

        @Test
        void testCheckCondition_RejectsNonClauseOperator() {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> invokeCheckCondition(Criteria.builder(), Filters.eq("id", 1)));

            assertTrue(error.getMessage().contains("Invalid operator"));
        }

        @Test
        void testUnsupportedClausesAnonymousClassNamesAndSelectModifierLineCommentTermination() {
            final Clause forUpdateClause = new Clause(Operator.FOR_UPDATE, Filters.eq("a", 1)) {
            };
            final IllegalArgumentException unsupportedClause = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(forUpdateClause));
            assertTrue(unsupportedClause.getMessage().contains("FOR UPDATE"), unsupportedClause.getMessage());

            final Condition anonymousCondition = new AbstractCondition(Operator.HAVING) {
                @Override
                public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                    return com.landawn.abacus.util.ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "1 = 1";
                }

                @Override
                public boolean equals(final Object obj) {
                    return this == obj;
                }

                @Override
                public int hashCode() {
                    return 0;
                }
            };
            final IllegalArgumentException anonError = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(anonymousCondition));
            assertFalse(anonError.getMessage().contains("  "), anonError.getMessage());
            assertTrue(anonError.getMessage().contains("CriteriaTest"), anonError.getMessage());

            // A trailing line comment in the select modifier is terminated whether or not clauses follow, so callers may append SQL.
            final Criteria modifierOnly = Criteria.builder().selectModifier("DISTINCT -- note").build();
            assertEquals(" DISTINCT -- note\n", modifierOnly.toSql(NamingPolicy.NO_CHANGE));
            final Criteria modifierWithWhere = Criteria.builder().selectModifier("DISTINCT -- note").where(Filters.eq("a", 1)).build();
            assertEquals(" DISTINCT -- note\n WHERE a = 1", modifierWithWhere.toSql(NamingPolicy.NO_CHANGE));
        }
    }

    @Nested
    class Copying {
        @Test
        void testToBuilderRejectsAMutableWhereThatBecameAClause() {
            final String[] whereSql = { "a = 1" };
            final Criteria mutableWhereCriteria = Criteria.builder().where(new SqlExpression(whereSql[0]) {
                @Override
                public String literal() {
                    return whereSql[0];
                }
            }).build();
            whereSql[0] = "ORDER BY x";
            assertThrows(IllegalArgumentException.class, mutableWhereCriteria::toBuilder);
        }

        @Test
        void testToBuilder() {
            final Criteria original = Criteria.builder().selectModifier("DISTINCT").orderBy("name").limit(10).build();

            final Criteria rebuilt = original.toBuilder().where(Filters.eq("status", "ACTIVE")).build();

            assertEquals("DISTINCT", rebuilt.selectModifier());
            assertEquals(0, original.parameters().size());
            assertEquals(1, rebuilt.parameters().size());
            assertTrue(original.toSql(NamingPolicy.NO_CHANGE).contains("ORDER BY"));
            assertFalse(original.toSql(NamingPolicy.NO_CHANGE).contains("status"));
            assertTrue(rebuilt.toSql(NamingPolicy.NO_CHANGE).contains("ORDER BY"));
            assertTrue(rebuilt.toSql(NamingPolicy.NO_CHANGE).contains("status"));
        }

        /**
         * Second-pass locking test: {@code toBuilder()} round-trip must preserve every
         * clause kind (selectModifier, joins, where, groupBy, having, set ops, orderBy, limit)
         * and parameter ordering.
         */
        @Test
        void testToBuilderPreservesAllClauseKinds() {
            final SubQuery sub = new SubQuery("u2", Arrays.asList("id"), Filters.eq("isAdmin", true));
            final Criteria original = Criteria.builder()
                    .distinct()
                    .leftJoin("orders", Filters.eq("o.x", 1))
                    .innerJoin("items", Filters.eq("i.x", 2))
                    .where(Filters.eq("w", 3))
                    .groupBy("g")
                    .having(Filters.gt("c", 4))
                    .union(sub)
                    .orderBy("ord")
                    .limit(10)
                    .build();

            final Criteria rebuilt = original.toBuilder().build();

            // Same selectModifier, same toString, same parameter list and order.
            assertEquals(original.selectModifier(), rebuilt.selectModifier());
            assertEquals(original.toSql(NamingPolicy.NO_CHANGE), rebuilt.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(original.parameters(), rebuilt.parameters());
            assertEquals(original, rebuilt);
            assertEquals(original.hashCode(), rebuilt.hashCode());
        }
    }

    @Nested
    class SelectModifiers {
        @Test
        void testBlankSelectModifierIsCleared() {
            Criteria criteria = Criteria.builder().distinct().selectModifier("  \t ").build();

            assertNull(criteria.selectModifier());
            assertEquals("", criteria.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testDistinct() {
            Criteria criteria = Criteria.builder().distinct().build();
            assertNotNull(criteria);
            assertNotNull(criteria.selectModifier());
        }

        @Test
        void testDistinctByIsRemoved() {
            assertThrows(NoSuchMethodException.class, () -> Builder.class.getDeclaredMethod("distinctBy", String.class));
        }

        @Test
        void testDistinctOn() {
            Criteria criteria = Criteria.builder().distinctOn("name, age").build();

            assertEquals("DISTINCT ON (name, age)", criteria.selectModifier());
        }

        @ParameterizedTest(name = "[{index}] blank DISTINCT ON columns")
        @ValueSource(strings = { "", "   " })
        void testDistinctOnEmptyOrBlankColumnsUsePlainDistinct(final String columns) {
            Criteria criteria = Criteria.builder().distinctOn(columns).build();
            assertEquals("DISTINCT", criteria.selectModifier());
        }

        @Test
        void testDistinctOnCommentOnlyColumnsFallsBackToPlainDistinct() {
            // Regression: a comment-only column list was not treated as blank and rendered "DISTINCT ON (-- x\n)",
            // i.e. the invalid "DISTINCT ON ()".
            assertEquals("DISTINCT", Criteria.builder().distinctOn("-- x").build().selectModifier());
            assertEquals("DISTINCT", Criteria.builder().distinctOn("/* x */").build().selectModifier());
            assertEquals("DISTINCT ON (a -- x\n)", Criteria.builder().distinctOn("a -- x").build().selectModifier());
        }

        @Test
        void testDistinctOnUnicodeSpaceOrControlOnlyColumnsFallBackToPlainDistinct() {
            // Regression: Strings.isBlank does not treat NBSP/U+2007/U+202F or ASCII controls as blank, so such input
            // rendered "DISTINCT ON (\u00A0)" -- an empty DISTINCT ON list. It now falls back like blank text, matching
            // AbstractQueryBuilder.distinctOn.
            for (final String spaceOnly : new String[] { "\u00A0", "\u2007", "\u202F", "\u0001", "\u0000", " \u00A0\t\u202F ", "\u3000", "/* c */ \u00A0",
                    "-- c\n\u2007" }) {
                assertEquals("DISTINCT", Criteria.builder().distinctOn(spaceOnly).build().selectModifier(), spaceOnly);
                assertEquals("SELECT DISTINCT id FROM t", com.landawn.abacus.query.Dsl.PSC.select("id").distinctOn(spaceOnly).from("t").build().query(),
                        spaceOnly);
            }

            // A real column padded with such characters is kept.
            assertEquals("DISTINCT ON (\u00A0dept)", Criteria.builder().distinctOn("\u00A0dept").build().selectModifier());
        }

        @Test
        void testDistinctOnHashCommentsAndUnterminatedBlockCommentsMatchTheBuilder() {
            // Regression: "#x" kept the SQL Server temp-name carve-out and rendered "DISTINCT ON (#x\n)" (the builder's
            // distinctOn renders plain DISTINCT), and an unclosed "/*" silently became a plain DISTINCT.
            assertEquals("DISTINCT", Criteria.builder().distinctOn("# x").build().selectModifier());
            assertEquals("DISTINCT", Criteria.builder().distinctOn("#x").build().selectModifier());
            assertEquals("DISTINCT", Criteria.builder().distinctOn("-- x\n/* y */").build().selectModifier());
            assertEquals("DISTINCT ON (a # x\n)", Criteria.builder().distinctOn("a # x").build().selectModifier());

            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().distinctOn("/* x"));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().distinctOn("a /* x"));

            // End to end through a builder.
            assertEquals("SELECT DISTINCT a FROM t",
                    com.landawn.abacus.query.Dsl.PSC.select("a").from("t").append(Criteria.builder().distinctOn("-- x").build()).build().query());
            assertEquals("SELECT DISTINCT a FROM t WHERE b = ?",
                    com.landawn.abacus.query.Dsl.PSC.select("a")
                            .from("t")
                            .append(Criteria.builder().distinctOn("# x").where(Filters.eq("b", 1)).build())
                            .build()
                            .query());
            assertEquals("SELECT DISTINCT ON (a -- x\n) a FROM t",
                    com.landawn.abacus.query.Dsl.PSC.select("a").from("t").append(Criteria.builder().distinctOn("a -- x").build()).build().query());
        }

        @Test
        void testDistinctOnNull() {
            Criteria criteria = Criteria.builder().distinctOn(null).build();
            assertEquals("DISTINCT", criteria.selectModifier());
        }

        @Test
        void testDistinctRow() {
            Criteria criteria = Criteria.builder().distinctRow().build();
            assertNotNull(criteria);
        }

        @ParameterizedTest(name = "[{index}] modifier padding")
        @ValueSource(strings = { "\u00a0", "\u2007", "\u202f", "\u007f", "\u0001 \t\u00a0" })
        void testSelectModifierNormalizesUnicodeSpacesAndAsciiControls(final String padding) {
            final Criteria cleared = Criteria.builder().distinct().selectModifier(padding).build();
            assertNull(cleared.selectModifier());
            assertEquals(new Criteria(padding, List.of()), cleared);
            assertEquals(Criteria.builder().distinct().build(), Criteria.builder().selectModifier(padding + "DISTINCT" + padding).build());
            assertEquals("TOP  10", new Criteria(padding + "TOP  10" + padding, List.of()).selectModifier());
        }

        @Test
        void testSelectModifierRejectsUnterminatedBlockComment() {
            // Regression: selectModifier("/* x") was accepted and the Criteria rendered " /* x WHERE a = 1", swallowing every
            // later clause; distinctOn(...) and the builders' selectModifier(...) already rejected it.
            final Criteria.Builder builder = Criteria.builder().selectModifier("DISTINCT");
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> builder.selectModifier("/* x"));
            assertEquals("selectModifier must not contain an unterminated block comment: /* x", e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().selectModifier("DISTINCT /* x"));

            // A rejected call leaves the previous modifier in place; closed comments are still accepted.
            assertEquals("DISTINCT", builder.build().selectModifier());
            assertEquals("DISTINCT /* hint */", Criteria.builder().selectModifier("DISTINCT /* hint */").build().selectModifier());
        }

        @Test
        void testSelectModifier_stripsUnicodeWhitespaceLikeIsBlank() {
            // the blank check uses Character.isWhitespace (Strings.isBlank), so the normalization must strip the
            // same set: " DISTINCT " padded with U+2003 EM SPACE used to keep both pad characters
            final String emPadded = " DISTINCT ";
            final Criteria padded = Criteria.builder().selectModifier(emPadded).where(Filters.eq("a", 1)).build();
            final Criteria plain = Criteria.builder().distinct().where(Filters.eq("a", 1)).build();

            assertEquals("DISTINCT", padded.selectModifier());
            assertEquals(plain, padded);
            assertEquals(plain.hashCode(), padded.hashCode());
            assertNull(Criteria.builder().selectModifier("  ").where(Filters.eq("a", 1)).build().selectModifier());
        }

        @Test
        void testSelectModifier_trimsSurroundingWhitespace() {
            final Criteria padded = Criteria.builder().selectModifier(" DISTINCT ").where(Filters.eq("a", 1)).build();
            final Criteria plain = Criteria.builder().distinct().where(Filters.eq("a", 1)).build();

            assertEquals("DISTINCT", padded.selectModifier());
            assertEquals(plain, padded);
            assertEquals(plain.hashCode(), padded.hashCode());
            assertEquals(plain.toSql(NamingPolicy.NO_CHANGE), padded.toSql(NamingPolicy.NO_CHANGE));
            assertFalse(padded.toSql(NamingPolicy.NO_CHANGE).contains("  "));

            assertNull(Criteria.builder().selectModifier("   ").where(Filters.eq("a", 1)).build().selectModifier());
        }

        @Test
        void testSelectModifierLineCommentWithZeroOneAndMultipleClauses() {
            final Criteria empty = Criteria.builder().selectModifier("DISTINCT -- note").build();
            assertEquals(" DISTINCT -- note\n", empty.toSql(NamingPolicy.NO_CHANGE));

            final Criteria single = Criteria.builder().selectModifier("DISTINCT -- note").where(Filters.eq("active", true)).build();
            assertEquals(" DISTINCT -- note\n WHERE active = true", single.toSql(NamingPolicy.NO_CHANGE));

            final Criteria multi = Criteria.builder()
                    .selectModifier("DISTINCT -- note")
                    .orderBy("createdDate", SortDirection.DESC)
                    .join("orders", Filters.on("users.id", "orders.userId"))
                    .limit(10)
                    .where(Filters.eq("active", true))
                    .groupBy("dept")
                    .having(Filters.gt("COUNT(*)", 1))
                    .union(Filters.subQuery("SELECT id FROM archived"))
                    .build();

            // The expression property name COUNT(*) keeps its function name, as SqlExpression and the builders render it
            // (it was converted as one identifier to "count(*)").
            assertEquals(" DISTINCT -- note\n JOIN orders ON users.id = orders.user_id WHERE active = true GROUP BY dept"
                    + " HAVING COUNT(*) > 1 UNION SELECT id FROM archived ORDER BY created_date DESC LIMIT 10", multi.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testModifierLineCommentsDoNotConsumeGeneratedSyntax() {
            final Criteria customModifier = Criteria.builder().selectModifier("DISTINCT -- trailing comment").where(Filters.eq("active", true)).build();
            final Criteria distinctOn = Criteria.builder().distinctOn("id -- trailing comment").where(Filters.eq("active", true)).build();

            assertAll(() -> assertEquals(" DISTINCT -- trailing comment\n WHERE active = true", customModifier.toString()),
                    () -> assertEquals(" DISTINCT ON (id -- trailing comment\n) WHERE active = true", distinctOn.toString()),
                    () -> assertEquals("DISTINCT -- trailing comment", customModifier.selectModifier()),
                    () -> assertEquals(" DISTINCT -- trailing comment\n", Criteria.builder().selectModifier("DISTINCT -- trailing comment").build().toString()),
                    () -> assertEquals(" DISTINCT ON (\"id--suffix\")", Criteria.builder().distinctOn("\"id--suffix\"").build().toString()));
        }

        @Test
        void testPackageConstructorNormalizesBlankSelectModifier() {
            final Criteria criteria = new Criteria(" \t ", new ArrayList<>());

            assertNull(criteria.selectModifier());
            assertEquals(criteria, criteria.toBuilder().build());
            assertEquals(criteria.hashCode(), criteria.toBuilder().build().hashCode());
        }

        @Test
        void testPreselect() {
            Criteria criteria = Criteria.builder().build();
            String selectModifier = criteria.selectModifier();
            assertNull(selectModifier);
        }

        // testClearAll removed - Criteria is now immutable
        @Test
        void testPreselectChaining() {
            Criteria criteria = Criteria.builder().selectModifier("DISTINCT").where(Filters.equal("status", "active")).build();
            assertNotNull(criteria);
            assertEquals("DISTINCT", criteria.selectModifier());
        }

        @Test
        void testPreselectCustom() {
            Criteria criteria = Criteria.builder().selectModifier("CUSTOM").build();
            assertEquals("CUSTOM", criteria.selectModifier());
        }

        @Test
        void testPreselectNull() {
            Criteria criteria = Criteria.builder().selectModifier(null).build();
            // Should not throw error
            assertNotNull(criteria);
        }

        @Test
        void testPreselectSetter() {
            Criteria criteria = Criteria.builder().selectModifier("DISTINCT").build();
            assertEquals("DISTINCT", criteria.selectModifier());
        }
    }

    @Nested
    class Joins {
        @Test
        void testJoinArrayIsCopiedBeforeItsElementsAreChecked() {
            final Join[] joins = new Join[2];
            joins[0] = new Join("t", new On("a", "b")) {
                @Override
                public Operator operator() {
                    joins[1] = null; // the caller's array changes between the check and the add
                    return super.operator();
                }
            };
            joins[1] = new Join("u", new On("c", "d"));
            assertEquals(" JOIN t ON a = b JOIN u ON c = d", Criteria.builder().join(joins).build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        @SuppressWarnings("deprecation")
        void testDeprecatedPredicateFreeJoinsRejectWithoutMutatingBuilder() {
            final List<java.util.function.Consumer<Builder>> joins = List.of(builder -> builder.join("orders", (Condition) null),
                    builder -> builder.innerJoin("orders", (Condition) null), builder -> builder.leftJoin("orders", (Condition) null),
                    builder -> builder.rightJoin("orders", (Condition) null), builder -> builder.fullJoin("orders", (Condition) null));
            for (final var join : joins) {
                final Builder builder = Criteria.builder().where(Filters.eq("id", 7));
                assertThrows(IllegalArgumentException.class, () -> join.accept(builder));
                final Criteria criteria = builder.build();
                assertEquals(" WHERE id = 7", criteria.toString());
                assertEquals(List.of(7), criteria.parameters());
                assertTrue(criteria.joins().isEmpty());
            }
        }

        // --- 2026-09-19 fix round: deprecated single-arg qualified joins, duplicate pair names, blank where/having, limit(null). ---
        @Test
        @SuppressWarnings("deprecation")
        void testDeprecatedSingleArgQualifiedJoinsAlwaysThrow() {
            final String expectedFragment = "ON/USING predicate";

            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().join("orders", (Condition) null)).getMessage()
                    .contains(expectedFragment));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().innerJoin("orders", (Condition) null)).getMessage()
                    .contains(expectedFragment));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().leftJoin("orders", (Condition) null)).getMessage()
                    .contains(expectedFragment));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().rightJoin("orders", (Condition) null)).getMessage()
                    .contains(expectedFragment));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().fullJoin("orders", (Condition) null)).getMessage()
                    .contains(expectedFragment));

            // The two-argument overloads reject a null predicate the same way; the condition-less forms still work.
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().join("orders", (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().leftJoin(Arrays.asList("orders", "items"), (Condition) null));
            assertEquals(" CROSS JOIN orders", Criteria.builder().crossJoin("orders").build().toSql(NamingPolicy.NO_CHANGE));
            assertEquals(" NATURAL JOIN orders", Criteria.builder().naturalJoin("orders").build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testJoin_nullElement_messageNamesCondition() {
            // the null-clause message must name the public parameter ('condition'), like the other clause validators
            final IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().join((Join) null));
            assertTrue(e1.getMessage().contains("condition"), e1.getMessage());

            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().join(Arrays.asList((Join) null)));
            assertTrue(e2.getMessage().contains("condition"), e2.getMessage());
        }

        @Test
        void testJoinArray() {
            Join join1 = new Join("orders", Filters.on("a", "b"));
            Join join2 = new LeftJoin("products", Filters.on("c", "d"));
            Criteria criteria = Criteria.builder().join(join1, join2).build();

            List<Join> joins = criteria.joins();
            assertEquals(2, joins.size());
        }

        @Test
        void testJoinCollection() {
            Join join1 = new LeftJoin("orders", Filters.expr("users.id = orders.user_id"));
            Join join2 = new InnerJoin("products", Filters.expr("orders.product_id = products.id"));
            Criteria criteria = Criteria.builder().join(Arrays.asList(join1, join2)).build();
            assertNotNull(criteria);
            assertEquals(2, criteria.joins().size());
        }

        // Join(Collection) accepts a collection of a Join subtype, such as a List<LeftJoin>.
        @Test
        void testJoinCollectionOfJoinSubtype() {
            final List<LeftJoin> leftJoins = List.of(new LeftJoin("orders", Filters.on("a", "b")), new LeftJoin("items", Filters.on("c", "d")));
            final Criteria criteria = Criteria.builder().join(leftJoins).build();

            assertEquals(List.of(leftJoins.get(0), leftJoins.get(1)), criteria.joins());
            assertEquals(" LEFT JOIN orders ON a = b LEFT JOIN items ON c = d", criteria.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testJoinCollectionNull() {
            Builder builder = Criteria.builder();
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> builder.join((java.util.Collection<Join>) null));
            assertTrue(ex.getMessage().contains("joins"), ex.getMessage());
        }

        @Test
        void testJoinCollectionOfEntities() {
            Condition condition = Filters.expr("id = user_id");
            Criteria criteria = Criteria.builder().join(Arrays.asList("orders", "payments"), condition).build();
            assertNotNull(criteria);
            assertEquals(1, criteria.joins().size());
        }

        @Test
        void testJoinCollectionSnapshotsBeforeCheckingOperators() {
            final List<Join> joins = new ArrayList<>();
            final Join second = new CrossJoin("b");
            joins.add(new CrossJoin("a") {
                @Override
                public Operator operator() {
                    joins.remove(second);
                    return super.operator();
                }
            });
            joins.add(second);

            assertEquals(" CROSS JOIN a CROSS JOIN b", Criteria.builder().join(joins).build().toString());
        }

        @Test
        void testJoinEntity() {
            Criteria criteria = Criteria.builder().join("orders", Filters.on("users.id", "orders.user_id")).build();
            assertNotNull(criteria);
            assertEquals(" JOIN orders ON users.id = orders.user_id", criteria.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testJoinEntityWithCondition() {
            Condition condition = Filters.equal("user_id", "id");
            Criteria criteria = Criteria.builder().join("orders", condition).build();
            assertNotNull(criteria);
        }

        @Test
        void testJoinMultiple() {
            List<String> tables = Arrays.asList("orders", "order_items");
            Equal eq = Filters.eq("orders.id", "order_items.order_id");
            Criteria criteria = Criteria.builder().join(tables, eq).build();

            List<Join> joins = criteria.joins();
            assertEquals(1, joins.size());
            assertEquals(2, joins.get(0).joinEntities().size());
        }

        @Test
        void testJoinSingle() {
            Criteria criteria = Criteria.builder().join("orders", Filters.on("users.id", "orders.user_id")).build();

            List<Join> joins = criteria.joins();
            assertEquals(1, joins.size());
            assertEquals(Operator.JOIN, joins.get(0).operator());
        }

        @Test
        void testJoinVarargs() {
            Join join = new LeftJoin("orders", Filters.expr("users.id = orders.user_id"));
            Criteria criteria = Criteria.builder().join(join).build();
            assertNotNull(criteria);
            assertEquals(1, criteria.joins().size());
        }

        @Test
        void testJoinVarargsNullArray() {
            Builder builder = Criteria.builder();
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> builder.join((Join[]) null));
            assertTrue(ex.getMessage().contains("joins"), ex.getMessage());
        }

        @Test
        void testJoinWithCondition() {
            Equal eq = Filters.eq("users.id", "orders.user_id");
            Criteria criteria = Criteria.builder().join("orders", eq).build();

            List<Join> joins = criteria.joins();
            assertEquals(1, joins.size());
            assertEquals(eq, joins.get(0).condition());
        }

        @Test
        void testMixedJoinChaining() {
            Criteria criteria = Criteria.builder()
                    .innerJoin("orders", Filters.eq("users.id", "orders.user_id"))
                    .leftJoin("payments", Filters.eq("orders.id", "payments.order_id"))
                    .where(Filters.eq("users.status", "active"))
                    .build();

            List<Join> joins = criteria.joins();
            assertEquals(2, joins.size());
            assertEquals(Operator.INNER_JOIN, joins.get(0).operator());
            assertEquals(Operator.LEFT_JOIN, joins.get(1).operator());
            assertNotNull(criteria.where());
        }

        @Test
        void testMultipleJoins() {
            Criteria criteria = Criteria.builder()
                    .join("orders", Filters.on("u.id", "orders.user_id"))
                    .join("products", Filters.on("orders.pid", "products.id"))
                    .join("categories", Filters.on("products.cid", "categories.id"))
                    .build();
            assertEquals(3, criteria.joins().size());
        }

        @Test
        void testWhereRejectsJoinCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.where(new Join("orders", Filters.on("users.id", "orders.user_id"))));
        }

        @Test
        void testUnionSubclassPreservationAndBuilderRawJoinAndModifierValidation() {
            // Kryo no-arg constructor leaves Criteria empty and null-safe.
            final Criteria defaultCriteria = new Criteria();
            assertNull(defaultCriteria.selectModifier());
            assertTrue(defaultCriteria.conditions().isEmpty());

            // Unterminated block comments in selectModifier are rejected.
            assertThrows(IllegalArgumentException.class, () -> new Criteria("DISTINCT /* unclosed", List.of()));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().selectModifier("DISTINCT /* unclosed"));

            // Builder.add preserves a custom Clause subclass (such as a Union subclass overriding parameters()).
            final Union customUnion = new Union(Filters.subQuery("SELECT 1")) {
                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.of("extra");
                }
            };
            final Criteria withCustomUnion = Criteria.builder().add(customUnion).build();
            assertSame(customUnion, withCustomUnion.conditions().get(0));
            assertEquals(List.of("extra"), withCustomUnion.parameters());

            // Raw Collection passed to Builder.join rejects non-Join elements.
            @SuppressWarnings({ "unchecked", "rawtypes" })
            final java.util.Collection<Join> rawJoins = (java.util.Collection) List.of(new Where(Filters.eq("a", 1)));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().join(rawJoins));

            // Non-Join Condition reporting Operator.JOIN is rejected, and invalid predicate in add() names "add".
            final IllegalArgumentException fakeJoin = assertThrows(IllegalArgumentException.class,
                    () -> Criteria.builder().add(new FakeClauseCondition(Operator.JOIN)));
            assertTrue(fakeJoin.getMessage().contains("Join"), fakeJoin.getMessage());

            final IllegalArgumentException blankAdd = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.expr("   ")));
            assertTrue(blankAdd.getMessage().contains("no SQL tokens"), blankAdd.getMessage());
        }

        @Test
        void testJoinEmptyInputsAreNoOpsAndMultiJoinFailureRollsBack() {
            final Builder emptyBuilder = Criteria.builder();
            assertSame(emptyBuilder, emptyBuilder.join(new Join[0]));
            assertSame(emptyBuilder, emptyBuilder.join(Collections.emptyList()));
            final Criteria emptyCriteria = emptyBuilder.build();
            assertTrue(emptyCriteria.joins().isEmpty());
            assertTrue(emptyCriteria.conditions().isEmpty());

            final Join validJoin = new LeftJoin("orders", Filters.on("u.id", "orders.user_id"));

            // Varargs rollback: failure on 2nd element leaves the 1st join out of the builder.
            final Builder varargsBuilder = Criteria.builder().where(Filters.eq("a", 1));
            assertThrows(IllegalArgumentException.class, () -> varargsBuilder.join(validJoin, null));
            assertTrue(varargsBuilder.build().joins().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> varargsBuilder.join(validJoin, new Join()));
            assertTrue(varargsBuilder.build().joins().isEmpty());
            assertEquals(" WHERE a = 1", varargsBuilder.build().toSql(NamingPolicy.NO_CHANGE));
            assertEquals(1, varargsBuilder.join(validJoin).build().joins().size());

            // Collection rollback: failure on 2nd element (null, uninitialized Join, or non-Join) leaves the 1st join out.
            final Builder collectionBuilder = Criteria.builder().where(Filters.eq("a", 1));
            assertThrows(IllegalArgumentException.class, () -> collectionBuilder.join(Arrays.asList(validJoin, null)));
            assertTrue(collectionBuilder.build().joins().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> collectionBuilder.join(Arrays.asList(validJoin, new Join())));
            assertTrue(collectionBuilder.build().joins().isEmpty());
            @SuppressWarnings({ "unchecked", "rawtypes" })
            final java.util.Collection<Join> mixed = (java.util.Collection) Arrays.asList(validJoin, new Where(Filters.eq("x", 1)));
            assertThrows(IllegalArgumentException.class, () -> collectionBuilder.join(mixed));
            assertTrue(collectionBuilder.build().joins().isEmpty());
            assertEquals(" WHERE a = 1", collectionBuilder.build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testJoinRejectsMissingEntitiesAndUnexpectedCrossJoinConditionsAtomically() {
            final Join uninitJoin = new Join() {
                @Override
                public Operator operator() {
                    return Operator.LEFT_JOIN;
                }
            };
            final CrossJoin badCrossJoin = new CrossJoin("orders o") {
                @Override
                public Condition condition() {
                    return Filters.eq("a", 1);
                }
            };
            final Criteria.Builder intactBuilder = Criteria.builder().where(Filters.eq("a", 1));
            assertThrows(IllegalArgumentException.class, () -> intactBuilder.join(uninitJoin));
            assertThrows(IllegalArgumentException.class, () -> intactBuilder.add(uninitJoin));
            assertThrows(IllegalArgumentException.class, () -> intactBuilder.join(badCrossJoin));
            assertThrows(IllegalArgumentException.class, () -> new Criteria(null, List.of(uninitJoin)));
            assertEquals(" WHERE a = 1", intactBuilder.build().toSql(NamingPolicy.NO_CHANGE));
        }

        // ---- Convenience join method tests ----
        @Test
        void testInnerJoin() {
            // entity + ON connector overload (the entity-only overload always throws: a qualified join needs ON/USING)
            Criteria criteria1 = Criteria.builder().innerJoin("orders", Filters.on("users.id", "orders.user_id")).build();
            List<Join> joins1 = criteria1.joins();
            assertEquals(1, joins1.size());
            assertEquals(Operator.INNER_JOIN, joins1.get(0).operator());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().innerJoin("orders", (Condition) null));

            // entity + condition overload
            Equal eq = Filters.eq("users.id", "orders.user_id");
            Criteria criteria2 = Criteria.builder().innerJoin("orders", eq).build();
            List<Join> joins2 = criteria2.joins();
            assertEquals(1, joins2.size());
            assertEquals(Operator.INNER_JOIN, joins2.get(0).operator());
            assertEquals(eq, joins2.get(0).condition());

            // multi-entity overload
            List<String> tables = Arrays.asList("orders", "order_items");
            Criteria criteria3 = Criteria.builder().innerJoin(tables, eq).build();
            List<Join> joins3 = criteria3.joins();
            assertEquals(1, joins3.size());
            assertEquals(Operator.INNER_JOIN, joins3.get(0).operator());
            assertEquals(2, joins3.get(0).joinEntities().size());
        }

        @Test
        void testLeftJoin() {
            Criteria criteria1 = Criteria.builder().leftJoin("orders", Filters.on("users.id", "orders.user_id")).build();
            List<Join> joins1 = criteria1.joins();
            assertEquals(1, joins1.size());
            assertEquals(Operator.LEFT_JOIN, joins1.get(0).operator());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().leftJoin("orders", (Condition) null));

            Equal eq = Filters.eq("users.id", "orders.user_id");
            Criteria criteria2 = Criteria.builder().leftJoin("orders", eq).build();
            List<Join> joins2 = criteria2.joins();
            assertEquals(1, joins2.size());
            assertEquals(Operator.LEFT_JOIN, joins2.get(0).operator());
            assertEquals(eq, joins2.get(0).condition());

            List<String> tables = Arrays.asList("orders", "order_items");
            Criteria criteria3 = Criteria.builder().leftJoin(tables, eq).build();
            List<Join> joins3 = criteria3.joins();
            assertEquals(1, joins3.size());
            assertEquals(Operator.LEFT_JOIN, joins3.get(0).operator());
            assertEquals(2, joins3.get(0).joinEntities().size());
        }

        @Test
        void testRightJoin() {
            Criteria criteria1 = Criteria.builder().rightJoin("orders", Filters.on("users.id", "orders.user_id")).build();
            List<Join> joins1 = criteria1.joins();
            assertEquals(1, joins1.size());
            assertEquals(Operator.RIGHT_JOIN, joins1.get(0).operator());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().rightJoin("orders", (Condition) null));

            Equal eq = Filters.eq("users.id", "orders.user_id");
            Criteria criteria2 = Criteria.builder().rightJoin("orders", eq).build();
            List<Join> joins2 = criteria2.joins();
            assertEquals(1, joins2.size());
            assertEquals(Operator.RIGHT_JOIN, joins2.get(0).operator());
            assertEquals(eq, joins2.get(0).condition());

            List<String> tables = Arrays.asList("orders", "order_items");
            Criteria criteria3 = Criteria.builder().rightJoin(tables, eq).build();
            List<Join> joins3 = criteria3.joins();
            assertEquals(1, joins3.size());
            assertEquals(Operator.RIGHT_JOIN, joins3.get(0).operator());
            assertEquals(2, joins3.get(0).joinEntities().size());
        }

        @Test
        void testFullJoin() {
            Criteria criteria1 = Criteria.builder().fullJoin("orders", Filters.on("users.id", "orders.user_id")).build();
            List<Join> joins1 = criteria1.joins();
            assertEquals(1, joins1.size());
            assertEquals(Operator.FULL_JOIN, joins1.get(0).operator());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().fullJoin("orders", (Condition) null));

            Equal eq = Filters.eq("users.id", "orders.user_id");
            Criteria criteria2 = Criteria.builder().fullJoin("orders", eq).build();
            List<Join> joins2 = criteria2.joins();
            assertEquals(1, joins2.size());
            assertEquals(Operator.FULL_JOIN, joins2.get(0).operator());
            assertEquals(eq, joins2.get(0).condition());

            List<String> tables = Arrays.asList("orders", "order_items");
            Criteria criteria3 = Criteria.builder().fullJoin(tables, eq).build();
            List<Join> joins3 = criteria3.joins();
            assertEquals(1, joins3.size());
            assertEquals(Operator.FULL_JOIN, joins3.get(0).operator());
            assertEquals(2, joins3.get(0).joinEntities().size());
        }

        @Test
        void testCrossJoin() {
            Criteria criteria1 = Criteria.builder().crossJoin("colors").build();
            List<Join> joins1 = criteria1.joins();
            assertEquals(1, joins1.size());
            assertEquals(Operator.CROSS_JOIN, joins1.get(0).operator());

            List<String> tables = Arrays.asList("sizes", "colors");
            Criteria criteria3 = Criteria.builder().crossJoin(tables).build();
            List<Join> joins3 = criteria3.joins();
            assertEquals(1, joins3.size());
            assertEquals(Operator.CROSS_JOIN, joins3.get(0).operator());
            assertEquals(2, joins3.get(0).joinEntities().size());
        }

        @Test
        void testNaturalJoin() {
            Criteria criteria1 = Criteria.builder().naturalJoin("employees").build();
            List<Join> joins1 = criteria1.joins();
            assertEquals(1, joins1.size());
            assertEquals(Operator.NATURAL_JOIN, joins1.get(0).operator());

            List<String> tables = Arrays.asList("employees", "departments");
            Criteria criteria3 = Criteria.builder().naturalJoin(tables).build();
            List<Join> joins3 = criteria3.joins();
            assertEquals(1, joins3.size());
            assertEquals(Operator.NATURAL_JOIN, joins3.get(0).operator());
            assertEquals(2, joins3.get(0).joinEntities().size());
        }

        @Test
        void testCrossAndNaturalJoinRejectUnterminatedBlockComment() {
            // An open "/*" in a join entity would comment out every clause rendered after the join.
            final Builder builder = Criteria.builder();
            assertEquals("joinEntity in joinEntities must not contain an unterminated block comment: t /* x",
                    assertThrows(IllegalArgumentException.class, () -> builder.crossJoin(List.of("a", "t /* x"))).getMessage());
            assertEquals("joinEntity must not contain an unterminated block comment: t /* x",
                    assertThrows(IllegalArgumentException.class, () -> builder.crossJoin("t /* x")).getMessage());
            assertEquals("joinEntity must not contain an unterminated block comment: t /* x",
                    assertThrows(IllegalArgumentException.class, () -> builder.naturalJoin("t /* x")).getMessage());
            assertEquals("joinEntity in joinEntities must not contain an unterminated block comment: t /* x",
                    assertThrows(IllegalArgumentException.class, () -> builder.naturalJoin(List.of("t /* x"))).getMessage());
            assertThrows(IllegalArgumentException.class, () -> builder.crossJoin("t --/*"));

            // The rejections left the builder unchanged; a terminated comment is kept verbatim.
            assertEquals(" CROSS JOIN (a CROSS JOIN t /* x */) NATURAL JOIN u /* y */",
                    builder.crossJoin(List.of("a", "t /* x */")).naturalJoin("u /* y */").build().toString());
        }
    }

    @Nested
    class WherePredicates {
        @Test
        void testBuilderRejectsClauseLikeConnectorAndEmptyWhereExpressions() {
            // An SqlExpression whose literal starts with a clause keyword reports Operator.EMPTY (rendered
            // as ""), so the mismatch message must describe the expression itself instead of trailing off
            // with nothing after "but got".
            IllegalArgumentException whereEx = assertThrows(IllegalArgumentException.class,
                    () -> Criteria.builder().where(Filters.expr("WHERE active = true")));
            assertTrue(whereEx.getMessage().contains("SqlExpression \"WHERE active = true\" cannot be nested inside a clause"), "was: " + whereEx.getMessage());

            IllegalArgumentException orderByEx = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr("ORDER BY x")));
            assertTrue(orderByEx.getMessage().contains("SqlExpression \"ORDER BY x\" cannot be nested inside a clause"), "was: " + orderByEx.getMessage());

            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where("WHERE active = true"));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr("ON users.id = orders.user_id")));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr("   ")));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where("   "));

            // the rejection of a raw expression that repeats the clause keyword says how to fix it, in every entry point
            assertTrue(whereEx.getMessage().contains("a raw expression must not begin with a clause or join keyword; pass only the clause body"),
                    "was: " + whereEx.getMessage());
            assertEquals(whereEx.getMessage(),
                    assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.expr("WHERE active = true"))).getMessage());
            assertEquals(whereEx.getMessage(), assertThrows(IllegalArgumentException.class, () -> Filters.where("WHERE active = true")).getMessage());
            assertEquals(whereEx.getMessage(), assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("WHERE active = true"))).getMessage());
        }

        @Test
        void testConditionOverloads_rejectSqlExpressionStartingWithClauseKeyword() {
            // an SqlExpression whose literal spells a clause keyword is treated as a clause condition, exactly like
            // the String overloads document; only the predicate/grouping/ordering text is accepted
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr("WHERE a = 1")));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(Filters.expr("GROUP BY a")));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(Filters.expr("HAVING count(*) > 1")));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(Filters.expr("ORDER BY a")));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.expr("LIMIT 10")));

            // an identifier that merely starts with a keyword is fine
            assertEquals(" WHERE WHERE_X = 1", Criteria.builder().where(Filters.expr("WHERE_X = 1")).build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testValidatedSqlExprFastPathUnterminatedCommentAndNullOperatorSubclass() {
            // validatedSqlExpr fast path across 1st, 2nd, and 3rd predicates via where() + add() and via add() alone.
            final SqlExpression e1 = Filters.expr("a = 1");
            final SqlExpression e2 = Filters.expr("b = 2");
            final SqlExpression e3 = Filters.expr("c = 3");

            final Criteria one = Criteria.builder().where(e1).build();
            assertEquals(" WHERE a = 1", one.toSql(NamingPolicy.NO_CHANGE));
            assertSame(e1, one.where().condition());

            final Criteria two = Criteria.builder().where(e1).add(e2).build();
            assertEquals(" WHERE ((a = 1) AND (b = 2))", two.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(((And) two.where().condition()).hasValidatedOperands());

            final Criteria three = Criteria.builder().where(e1).add(e2).add(e3).build();
            assertEquals(" WHERE ((a = 1) AND (b = 2) AND (c = 3))", three.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(((And) three.where().condition()).hasValidatedOperands());
            assertTrue(three.parameters().isEmpty());

            final Criteria threeViaAdd = Criteria.builder().add(e1).add(e2).add(e3).build();
            assertEquals(" WHERE ((a = 1) AND (b = 2) AND (c = 3))", threeViaAdd.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(((And) threeViaAdd.where().condition()).hasValidatedOperands());

            final Criteria otherClauses = Criteria.builder()
                    .groupBy(Filters.expr("dept"))
                    .having(Filters.expr("COUNT(*) > 1"))
                    .orderBy(Filters.expr("dept DESC"))
                    .build();
            assertEquals(" GROUP BY dept HAVING COUNT(*) > 1 ORDER BY dept DESC", otherClauses.toSql(NamingPolicy.NO_CHANGE));

            // Unterminated block comment in SqlExpression is rejected in every position (1st, 2nd, 3rd predicate & other clauses).
            final SqlExpression unclosed = Filters.expr("a = 1 /* open");
            final IllegalArgumentException whereUnclosed = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(unclosed));
            assertEquals("Condition SqlExpression \"a = 1 /* open\" contains an unterminated block comment and cannot be wrapped in a clause",
                    whereUnclosed.getMessage());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where("a = 1 /* open"));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(unclosed));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(e1).add(unclosed));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(e1).add(e2).add(unclosed));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(unclosed));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having("COUNT(*) > 1 /* open"));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(unclosed));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(unclosed));

            // SqlExpression subclass overriding operator() to null must not take the exact-class fast path and must be rejected.
            final SqlExpression nullOpExpr = new SqlExpression("a = 1") {
                @Override
                public Operator operator() {
                    return null;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(nullOpExpr));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(nullOpExpr));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(nullOpExpr));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(nullOpExpr));
            final IllegalArgumentException addNullOp = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(nullOpExpr));
            assertEquals("Invalid condition for Criteria: operator must not be null", addNullOp.getMessage());
        }

        @Test
        void testInvalidWhereAndLimitLeavePendingPredicatesAndClausesIntact() {
            final Criteria.Builder atomicBuilder = Criteria.builder().add(Filters.eq("tenantId", 7)).add(Filters.eq("active", true)).limit(10);
            final Where brokenWhere = new Where(Filters.eq("x", 1)) {
                @Override
                public Condition condition() {
                    return null;
                }
            };
            final Limit brokenLimit = new Limit() {
                @Override
                public Operator operator() {
                    return Operator.LIMIT;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> atomicBuilder.where(brokenWhere));
            assertThrows(IllegalArgumentException.class, () -> atomicBuilder.add(brokenWhere));
            assertThrows(IllegalArgumentException.class, () -> atomicBuilder.limit(brokenLimit));
            assertThrows(IllegalArgumentException.class, () -> atomicBuilder.add(brokenLimit));
            assertEquals(" WHERE ((tenantId = 7) AND (active = true)) LIMIT 10", atomicBuilder.build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testWhere() {
            Equal eq = Filters.eq("status", "active");
            Criteria criteria = Criteria.builder().where(eq).build();

            Clause where = criteria.where();
            assertNotNull(where);
            assertEquals(Operator.WHERE, where.operator());
            assertEquals(eq, where.condition());
        }

        @Test
        void testWhere_RejectsNestedCriteria() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Criteria.builder().build()));
        }

        @Test
        void testWhereAndHavingStringRejectBlankExpression() {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where("   ")).getMessage().contains("expr"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having("   ")).getMessage().contains("expr"));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(""));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(""));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where((String) null));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having((String) null));
        }

        @Test
        void testWhereCondition() {
            Condition condition = Filters.equal("name", "John");
            Criteria criteria = Criteria.builder().where(condition).build();
            assertNotNull(criteria);
            assertNotNull(criteria.where());
        }

        @Test
        void testWhereRejectsMismatchedClauseCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.orderBy("name")));
        }

        @Test
        void testWhereRejectsNestedCriteriaCondition() {
            Builder builder = Criteria.builder();
            Criteria nested = Criteria.builder().where(Filters.equal("status", "active")).build();
            assertThrows(IllegalArgumentException.class, () -> builder.where(nested));
        }

        @Test
        void testWhereRejectsOnCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.on("users.id", "orders.user_id")));
        }

        @Test
        void testWhereString() {
            Criteria criteria = Criteria.builder().where("age > 18").build();
            assertNotNull(criteria);
        }

        @Test
        void testWhereStringWithNullCondition() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where((String) null));
        }

        @Test
        void testWhereWithNullCondition() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where((Condition) null));
        }

        @Test
        void testWhereWithWhereCondition() {
            Where whereCondition = Filters.where(Filters.eq("id", 1));
            Criteria criteria = Criteria.builder().where(whereCondition).build();

            Clause where = criteria.where();
            assertNotNull(where);
            assertEquals(whereCondition, where);
        }

        @Test
        void testWhereWithWhereOperator() {
            Where where = new Where(Filters.equal("status", "active"));
            Criteria criteria = Criteria.builder().where(where).build();
            assertNotNull(criteria.where());
        }

        @Test
        void testWhereRejectsAClauseOperatorThatIsNotAClause() {
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> Criteria.builder().where(new FakeClauseCondition(Operator.WHERE)));

            assertEquals("Condition with operator 'WHERE' must be an instance of Where, but was: FakeClauseCondition", error.getMessage());
        }

        @Test
        void testWhereHavingLimitStringRejectUnicodeSpacesAndAsciiControlsWithExactMessage() {
            final String expectedMessage = "'expr' cannot be null or empty or blank";

            for (final String blank : List.of("\u00A0", "\u3000", "\u0000", "\u000B", "\u007F", " \u00A0\u3000\u0000\u000B\u007F\t ")) {
                assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(blank)).getMessage(), blank);
                assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(blank)).getMessage(), blank);
                assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> Criteria.builder().limit(blank)).getMessage(), blank);
            }
        }

        @Test
        void testWhereReportsTheOverriddenExpressionOperator() {
            final SqlExpression customOpExpr = new SqlExpression("a = 1") {
                @Override
                public Operator operator() {
                    return Operator.ANY;
                }
            };
            final IllegalArgumentException customOpEx = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(customOpExpr));
            assertEquals("Condition " + customOpExpr.getClass().getName() + " \"a = 1\" with operator 'ANY' cannot be nested inside a clause",
                    customOpEx.getMessage());
        }

        // R14-4e: limit(String) rejects null/blank text with the same 'expr' message as where(String) and having(String).
        @Test
        void testLimitStringNullOrBlankMessageMatchesWhereAndHaving() {
            for (final String blank : Arrays.asList(null, "", " ")) {
                final String limitMessage = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().limit(blank)).getMessage();

                assertTrue(limitMessage.contains("'expr'"), limitMessage);
                assertEquals(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(blank)).getMessage(), limitMessage);
                assertEquals(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(blank)).getMessage(), limitMessage);
            }
        }

        @Test
        void testMultipleWhereConditions() {
            Criteria criteria = Criteria.builder().where(Filters.equal("status", "active")).where(Filters.greaterThan("age", 18)).build();
            assertNotNull(criteria.where());
        }

        @Test
        void testStringWhereAndHavingReportTheSameDiagnosticsAsExpressionOverloads() {
            for (final String text : List.of("-- x", "/* c */", "ORDER BY x", "LIMIT 1", "a = 1 /* open", "ON a = b")) {
                final String whereExpr = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr(text))).getMessage();
                final String whereText = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(text)).getMessage();
                assertEquals(whereExpr, whereText, text);

                final String havingExpr = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(Filters.expr(text))).getMessage();
                final String havingText = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(text)).getMessage();
                assertEquals(havingExpr, havingText, text);
            }

            assertEquals("Condition SqlExpression \"-- x\" has no SQL tokens (blank or comment-only) and cannot be wrapped in a clause",
                    assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where("-- x")).getMessage());
            assertTrue(assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having("ORDER BY x")).getMessage()
                    .startsWith("Condition SqlExpression \"ORDER BY x\" cannot be nested inside a clause"));

            // Accepted text is unchanged, and the String form still replaces an accumulated WHERE.
            assertEquals(" WHERE a > 1", Criteria.builder().add(Filters.eq("b", 2)).where("a > 1").build().toSql(NamingPolicy.NO_CHANGE));
            assertEquals(" HAVING COUNT(*) > 1", Criteria.builder().having("COUNT(*) > 1").build().toSql(NamingPolicy.NO_CHANGE));
            assertEquals(Criteria.builder().where(Filters.expr("a > 1")).build(), Criteria.builder().where("a > 1").build());
        }
    }

    @Nested
    class Grouping {
        @Test
        void testGroupByAsc() {
            Criteria criteria = Criteria.builder().groupByAsc("department", "location").build();

            Clause groupBy = criteria.groupBy();
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());

            criteria = Criteria.builder().groupByAsc(Arrays.asList("department", "location")).build();
            assertNotNull(criteria.groupBy());
        }

        @Test
        void testGroupByAscDescSingleColumn() {
            String ascSql = Criteria.builder().groupByAsc("category").build().toString();
            assertTrue(ascSql.contains("category ASC"), ascSql);

            String descSql = Criteria.builder().groupByDesc("sales").build().toString();
            assertTrue(descSql.contains("sales DESC"), descSql);
        }

        @Test
        void testGroupByAscRendersAscDirection() {
            String varargsSql = Criteria.builder().groupByAsc("region", "product_type").build().toString();
            assertTrue(varargsSql.contains("region ASC"), varargsSql);
            assertTrue(varargsSql.contains("product_type ASC"), varargsSql);

            String collectionSql = Criteria.builder().groupByAsc(Arrays.asList("region", "product_type")).build().toString();
            assertEquals(varargsSql, collectionSql, "groupByAsc(Collection) must match groupByAsc(String...) output");
        }

        @Test
        void testGroupByDesc() {
            Criteria criteria = Criteria.builder().groupByDesc("salary", "id").build();

            Clause groupBy = criteria.groupBy();
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());

            criteria = Criteria.builder().groupByDesc(Arrays.asList("salary", "id")).build();
            assertNotNull(criteria.groupBy());
        }

        @Test
        void testGroupByDescRendersDescDirection() {
            String varargsSql = Criteria.builder().groupByDesc("sales", "region").build().toString();
            assertTrue(varargsSql.contains("sales DESC"), varargsSql);
            assertTrue(varargsSql.contains("region DESC"), varargsSql);

            String collectionSql = Criteria.builder().groupByDesc(Arrays.asList("sales", "region")).build().toString();
            assertEquals(varargsSql, collectionSql, "groupByDesc(Collection) must match groupByDesc(String...) output");
        }

        @Test
        void testGroupBy() {
            Criteria criteria = Criteria.builder().groupBy("department", "location").build();

            Clause groupBy = criteria.groupBy();
            assertNotNull(groupBy);
            assertEquals(Operator.GROUP_BY, groupBy.operator());
        }

        @Test
        void testGroupByCollection() {
            Criteria criteria = Criteria.builder().groupBy(Arrays.asList("year", "month", "day")).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByCollectionDoesNotAppendAscDirection() {
            List<String> cols = Arrays.asList("region", "product_type");
            String sql = Criteria.builder().groupBy(cols).build().toString();
            assertFalse(sql.contains("ASC"), "groupBy(Collection) must not append ASC: " + sql);
            assertFalse(sql.contains("DESC"), "groupBy(Collection) must not append DESC: " + sql);
            String varargsSql = Criteria.builder().groupBy("region", "product_type").build().toString();
            assertEquals(varargsSql, sql, "groupBy(Collection) must match groupBy(String...) output");
        }

        @Test
        void testGroupByCollectionWithDirection() {
            Criteria criteria = Criteria.builder().groupBy(Arrays.asList("year", "month"), SortDirection.DESC).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByCondition() {
            Condition condition = Filters.expr("department");
            Criteria criteria = Criteria.builder().groupBy(condition).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByMap() {
            Map<String, SortDirection> orders = new HashMap<>();
            orders.put("year", SortDirection.DESC);
            orders.put("month", SortDirection.ASC);
            Criteria criteria = Criteria.builder().groupBy(orders).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByRejectsMismatchedClauseCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy(Filters.where(Filters.equal("status", "active"))));
        }

        @Test
        void testGroupByThreeColumns() {
            Criteria criteria = Criteria.builder().groupBy("year", SortDirection.DESC, "month", SortDirection.ASC, "day", SortDirection.DESC).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByTwoColumns() {
            Criteria criteria = Criteria.builder().groupBy("year", SortDirection.DESC, "month", SortDirection.ASC).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByVarargs() {
            Criteria criteria = Criteria.builder().groupBy("department", "year").build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByWithDirection() {
            Criteria criteria = Criteria.builder().groupBy("department", SortDirection.ASC).build();
            assertNotNull(criteria);
        }

        @Test
        void testGroupByWithGroupByOperator() {
            GroupBy groupBy = new GroupBy(Filters.expr("department"));
            Criteria criteria = Criteria.builder().groupBy(groupBy).build();
            assertNotNull(criteria.groupBy());
        }

        @Test
        void testGroupByWithNullCondition() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy((Condition) null));
        }

        @Test
        void testBuilderGroupByCollection_Empty_ThrowsIAE() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(java.util.Collections.<String> emptyList()));
        }

        // --- Bug fixes: Builder.groupBy/orderBy(Collection) must reject null with IAE (previously NPE'd) ---
        @Test
        void testBuilderGroupByCollection_Null_ThrowsIAE() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy((List<String>) null));
        }

        @Test
        void testMultipleGroupBy() {
            Criteria criteria = Criteria.builder().groupBy("dept", SortDirection.ASC, "team", SortDirection.DESC, "member", SortDirection.ASC).build();

            Clause groupBy = criteria.groupBy();
            assertNotNull(groupBy);
        }
    }

    @Nested
    class HavingPredicates {
        @Test
        void testHaving() {
            GreaterThan gt = Filters.gt("COUNT(*)", 5);
            Criteria criteria = Criteria.builder().having(gt).build();

            Clause having = criteria.having();
            assertNotNull(having);
            assertEquals(Operator.HAVING, having.operator());
            assertEquals(gt, having.condition());
        }

        @Test
        void testHavingCondition() {
            Condition condition = Filters.expr("COUNT(*) > 5");
            Criteria criteria = Criteria.builder().having(condition).build();
            assertNotNull(criteria);
        }

        @Test
        void testHavingRejectsMismatchedClauseCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.having(Filters.groupBy("department")));
        }

        @Test
        void testHavingString() {
            Criteria criteria = Criteria.builder().having("COUNT(*) > 5").build();
            assertNotNull(criteria);
        }

        @Test
        void testHavingStringWithNullCondition() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having((String) null));
        }

        @Test
        void testHavingWithHavingOperator() {
            com.landawn.abacus.query.condition.Having having = new com.landawn.abacus.query.condition.Having(Filters.expr("COUNT(*) > 5"));
            Criteria criteria = Criteria.builder().having(having).build();
            assertNotNull(criteria.having());
        }

        @Test
        void testHavingWithNullCondition() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having((Condition) null));
        }
    }

    @Nested
    class Ordering {
        @Test
        void testSortKeysWithBlockCommentLeftOpenUnderAnyLexicalReadingAreRejected() {
            // Regression: a "/*" past a quote inside a "#" comment, or after a "--" comment ended by a lone '\r', was not seen
            // as unclosed, so the grouping/sort keys after it were silently dropped ("GROUP BY dept " without team).
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy("dept # it's\n/* x", "team"));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy("dept -- c\r/* x", SortDirection.DESC));

            // The multi-pair overloads validate every key (checkSortEntry path).
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("a /* x", SortDirection.DESC, "b", SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("b", SortDirection.ASC, "a -- c\r/* x", SortDirection.DESC));

            final Map<String, SortDirection> orders = new java.util.LinkedHashMap<>();
            orders.put("a -- c\r/* x", SortDirection.DESC);
            orders.put("b", SortDirection.ASC);
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(orders));

            assertEquals(" ORDER BY a DESC, b ASC",
                    Criteria.builder().orderBy("a /* x */", SortDirection.DESC, "b", SortDirection.ASC).build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testSortPairsAcceptTheSameLeadingColumnAsSingleSorts() {
            final SortDirection asc = SortDirection.ASC;
            final SortDirection desc = SortDirection.DESC;
            assertEquals(" ORDER BY offset ASC, total DESC", Criteria.builder().orderBy("offset", asc, "total", desc).build().toString());
            assertEquals(" GROUP BY offset ASC, total DESC", Criteria.builder().groupBy("offset", asc, "total", desc).build().toString());
            assertEquals(" ORDER BY offset DESC, total ASC, id ASC", Criteria.builder().orderBy("offset", desc, "total", asc, "id", asc).build().toString());
            assertEquals(" GROUP BY offset DESC, total ASC, id ASC", Criteria.builder().groupBy("offset", desc, "total", asc, "id", asc).build().toString());
        }

        @Test
        void testOrderByAsc() {
            Criteria criteria = Criteria.builder().orderByAsc("lastName", "firstName").build();

            Clause orderBy = criteria.orderBy();
            assertNotNull(orderBy);
            assertEquals(Operator.ORDER_BY, orderBy.operator());
        }

        @Test
        void testOrderByAscCollection() {
            Criteria criteria = Criteria.builder().orderByAsc(Arrays.asList("name", "email")).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByAscDescSingleColumn() {
            String ascSql = Criteria.builder().orderByAsc("lastName").build().toString();
            assertTrue(ascSql.contains("lastName ASC"), ascSql);

            String descSql = Criteria.builder().orderByDesc("score").build().toString();
            assertTrue(descSql.contains("score DESC"), descSql);
        }

        @Test
        void testOrderByAscVarargs() {
            Criteria criteria = Criteria.builder().orderByAsc("name", "age").build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByDesc() {
            Criteria criteria = Criteria.builder().orderByDesc("createdDate", "id").build();

            Clause orderBy = criteria.orderBy();
            assertNotNull(orderBy);
        }

        @Test
        void testOrderByDescCollection() {
            Criteria criteria = Criteria.builder().orderByDesc(Arrays.asList("price", "rating")).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByDescVarargs() {
            Criteria criteria = Criteria.builder().orderByDesc("created_date", "updated_date").build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderBy() {
            Criteria criteria = Criteria.builder().orderBy("name", SortDirection.ASC).build();

            Clause orderBy = criteria.orderBy();
            assertNotNull(orderBy);
        }

        @Test
        void testOrderByCollection() {
            Criteria criteria = Criteria.builder().orderBy(Arrays.asList("name", "age", "email")).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByCollectionMatchesVarargs() {
            List<String> cols = Arrays.asList("country", "state", "city");
            String collectionSql = Criteria.builder().orderBy(cols).build().toString();
            String varargsSql = Criteria.builder().orderBy("country", "state", "city").build().toString();
            assertEquals(varargsSql, collectionSql, "orderBy(Collection) and orderBy(String...) must produce identical SQL");
        }

        @Test
        void testOrderByCollectionWithDirection() {
            Criteria criteria = Criteria.builder().orderBy(Arrays.asList("price", "rating"), SortDirection.DESC).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByCondition() {
            Condition condition = Filters.expr("name ASC");
            Criteria criteria = Criteria.builder().orderBy(condition).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByMap() {
            Map<String, SortDirection> orders = new HashMap<>();
            orders.put("name", SortDirection.ASC);
            orders.put("age", SortDirection.DESC);
            Criteria criteria = Criteria.builder().orderBy(orders).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByMultiple() {
            Criteria criteria = Criteria.builder().orderBy("dept", SortDirection.ASC, "salary", SortDirection.DESC).build();

            Clause orderBy = criteria.orderBy();
            assertNotNull(orderBy);
        }

        @Test
        void testOrderByRejectsMismatchedClauseCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy(Filters.where(Filters.equal("status", "active"))));
        }

        @Test
        void testOrderByRejectsUsingCondition() {
            Builder builder = Criteria.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy(Filters.using("id")));
        }

        @Test
        void testOrderByThreeColumns() {
            Criteria criteria = Criteria.builder().orderBy("name", SortDirection.ASC, "age", SortDirection.DESC, "email", SortDirection.ASC).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByTwoColumns() {
            Criteria criteria = Criteria.builder().orderBy("name", SortDirection.ASC, "age", SortDirection.DESC).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByVarargs() {
            Criteria criteria = Criteria.builder().orderBy("name", "age", "email").build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByWithDirection() {
            Criteria criteria = Criteria.builder().orderBy("name", SortDirection.ASC).build();
            assertNotNull(criteria);
        }

        @Test
        void testOrderByWithNullCondition() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy((Condition) null));
        }

        @Test
        void testOrderByWithOrderByOperator() {
            com.landawn.abacus.query.condition.OrderBy orderBy = new com.landawn.abacus.query.condition.OrderBy(Filters.expr("name ASC"));
            Criteria criteria = Criteria.builder().orderBy(orderBy).build();
            assertNotNull(criteria.orderBy());
        }

        @Test
        void testBuilderOrderByCollection_Empty_ThrowsIAE() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(java.util.Collections.<String> emptyList()));
        }

        @Test
        void testBuilderOrderByCollection_Null_ThrowsIAE() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy((List<String>) null));
        }

        @Test
        void testKeywordNamedSortExpressionsAllowDirectionsAndRejectNestedClauses() {
            assertEquals("ORDER BY offset NULLS LAST", Filters.orderBy(Filters.expr("offset NULLS LAST")).toString());
            for (final String key : List.of("offset", "offset DESC", "limit ASC", "minus, total", "offset + 1", "offset + 1 DESC", "offset * 2", "offset::int",
                    "offset.val DESC", "offset AT TIME ZONE 'UTC'", "limit(a, b) DESC", "minus(a, b)", "limit(a, b), id", "limit(a, b), offset DESC",
                    "offset + 1, rows DESC")) {
                final SqlExpression expression = Filters.expr(key);
                assertEquals("ORDER BY " + key, Filters.orderBy(expression).toString());
                assertEquals("GROUP BY " + key, Filters.groupBy(expression).toString());
                assertEquals(" GROUP BY " + key + " ORDER BY " + key, Criteria.builder().groupBy(expression).orderBy(expression).build().toString());
            }

            for (final String clause : List.of("OFFSET 2", "OFFSET ? ROWS", "OFFSET (5) ROWS", "OFFSET +5 LIMIT 10", "LIMIT (5) OFFSET 1",
                    "MINUS ((SELECT id, b FROM t))", "LIMIT 3", "ORDER BY id", "GROUP BY id", "JOIN t", "ON a.id = b.id")) {
                final SqlExpression expression = Filters.expr(clause);
                assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(expression), clause);
                assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(expression), clause);
                assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(expression), clause);
                assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(expression), clause);
            }
            assertThrows(IllegalArgumentException.class, () -> Filters.where(Filters.expr("offset DESC")));
            assertThrows(IllegalArgumentException.class, () -> Filters.eq("id", Filters.expr("offset DESC")));
        }

        @Test
        void testMultipleOrderBy() {
            Criteria criteria = Criteria.builder().orderBy("priority", SortDirection.DESC, "date", SortDirection.ASC, "id", SortDirection.ASC).build();

            Clause orderBy = criteria.orderBy();
            assertNotNull(orderBy);
        }

        @Test
        void testPairOverloadsRejectDuplicatePropertyName() {
            final String expectedFragment = "Duplicate property name";

            assertTrue(
                    assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("a", SortDirection.DESC, "a", SortDirection.ASC)).getMessage()
                            .contains(expectedFragment));
            assertTrue(
                    assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy("a", SortDirection.DESC, "a", SortDirection.ASC)).getMessage()
                            .contains(expectedFragment));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> Criteria.builder().orderBy("a", SortDirection.ASC, "b", SortDirection.ASC, "a", SortDirection.DESC)).getMessage()
                            .contains(expectedFragment));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> Criteria.builder().groupBy("a", SortDirection.ASC, "b", SortDirection.ASC, "b", SortDirection.DESC)).getMessage()
                            .contains(expectedFragment));

            // Distinct names keep working, in call order.
            assertEquals(" ORDER BY a DESC, b ASC",
                    Criteria.builder().orderBy("a", SortDirection.DESC, "b", SortDirection.ASC).build().toSql(NamingPolicy.NO_CHANGE));
            assertEquals(" GROUP BY a ASC, b ASC, c DESC",
                    Criteria.builder().groupBy("a", SortDirection.ASC, "b", SortDirection.ASC, "c", SortDirection.DESC).build().toSql(NamingPolicy.NO_CHANGE));

            // The varargs and collection siblings reject repeated names the same way.
            assertEquals("Duplicate property name: a", assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("a", "a")).getMessage());
            assertEquals("Duplicate property name: a",
                    assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(List.of("a", "a"), SortDirection.ASC)).getMessage());
        }

        @Test
        void testCriteriaChecksSortPairsInSignatureOrder() {
            final String firstDirectionError = "SortDirection for 'firstName' must not be null";

            assertEquals(firstDirectionError,
                    assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("firstName", null, "", SortDirection.ASC)).getMessage());
            assertEquals(firstDirectionError, assertThrows(IllegalArgumentException.class,
                    () -> Criteria.builder().groupBy("firstName", null, "firstName", SortDirection.DESC, "thirdName", SortDirection.ASC)).getMessage());

            assertEquals(" ORDER BY firstName ASC, lastName DESC",
                    Criteria.builder().orderBy("firstName", SortDirection.ASC, "lastName", SortDirection.DESC).build().toString());
        }
    }

    @Nested
    class Limits {
        @Test
        void testLimit() {
            Criteria criteria = Criteria.builder().limit(10).build();

            Limit limit = criteria.limit();
            assertNotNull(limit);
            assertEquals(10, limit.count());
        }

        @Test
        void testLimitCondition() {
            Limit limit = new Limit(10);
            Criteria criteria = Criteria.builder().limit(limit).build();
            assertNotNull(criteria);
            assertEquals(limit, criteria.limit());
        }

        @Test
        void testLimitInt() {
            Criteria criteria = Criteria.builder().limit(20).build();
            assertNotNull(criteria);
            assertNotNull(criteria.limit());
        }

        @Test
        void testLimitNullConditionThrows() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().limit((Limit) null));
        }

        @Test
        void testLimitNullMessageNamesLimit() {
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().limit((Limit) null));

            assertTrue(error.getMessage().contains("limit"), error.getMessage());
        }

        @Test
        void testLimitString() {
            Criteria criteria = Criteria.builder().limit("10 OFFSET 20").build();
            assertNotNull(criteria);
            assertNotNull(criteria.limit());
        }

        @Test
        void testLimitWithOffset() {
            Criteria criteria = Criteria.builder().limit(50, 10).build();
            assertNotNull(criteria);
        }

        @Test
        void testMissingLimitCountDoesNotReplaceExistingClause() {
            final Limit missingCount = new Limit(10) {
                @Override
                public String countLiteral() {
                    return null;
                }
            };
            final Criteria.Builder builder = Criteria.builder().limit(5);
            assertThrows(IllegalArgumentException.class, () -> builder.limit(missingCount));
            assertThrows(IllegalArgumentException.class, () -> builder.add(missingCount));
            assertEquals(" LIMIT 5", builder.build().toSql(NamingPolicy.NO_CHANGE));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id"), missingCount));
        }
    }

    @Nested
    class SetOperations {
        @Test
        void testSetOperationBuilderRejectsConflictingSqlOrBindingsButAcceptsEqualSubQueries() {
            final String sql = "SELECT id FROM archive WHERE tenant_id = ?";
            final SubQuery wrapped = new SubQuery(sql, List.of(44));
            final SubQuery[] exposed = { new SubQuery(sql, List.of(53)) };
            final Union operation = new Union(wrapped) {
                @Override
                public SubQuery subQuery() {
                    return exposed[0];
                }
            };

            final Builder builder = Criteria.builder().where(Filters.eq("tenantId", 1));
            final IllegalArgumentException wrongBindings = assertThrows(IllegalArgumentException.class, () -> builder.add(operation));
            assertTrue(wrongBindings.getMessage().contains("condition() and subQuery()"));
            assertTrue(builder.build().setOperations().isEmpty());

            exposed[0] = new SubQuery(sql, List.of(44));
            builder.add(operation);
            exposed[0] = new SubQuery("SELECT id FROM other WHERE tenant_id = ?", List.of(44));
            assertThrows(IllegalArgumentException.class, builder::build);

            exposed[0] = new SubQuery(sql, List.of(44));
            final var result = Dsl.PSC.select("id").from("users").append(builder.build()).build();
            assertEquals("SELECT id FROM users WHERE tenant_id = ? UNION " + sql, result.query());
            assertEquals(List.of(1, 44), result.parameters());
        }

        @Test
        void testUnion() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM archived_users");
            Criteria criteria = Criteria.builder().union(subQuery).build();
            assertNotNull(criteria);
            assertTrue(criteria.setOperations().size() > 0);
        }

        @Test
        void testUnionAll() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM archived_users");
            Criteria criteria = Criteria.builder().unionAll(subQuery).build();
            assertNotNull(criteria);
            assertTrue(criteria.setOperations().size() > 0);
        }

        @Test
        void testIntersect() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM premium_users");
            Criteria criteria = Criteria.builder().intersect(subQuery).build();
            assertNotNull(criteria);
            assertTrue(criteria.setOperations().size() > 0);
        }

        @Test
        void testExcept() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM blocked_users");
            Criteria criteria = Criteria.builder().except(subQuery).build();
            assertNotNull(criteria);
            assertTrue(criteria.setOperations().size() > 0);
        }

        @Test
        void testMinus() {
            com.landawn.abacus.query.condition.SubQuery subQuery = Filters.subQuery("SELECT * FROM inactive_users");
            Criteria criteria = Criteria.builder().minus(subQuery).build();
            assertNotNull(criteria);
            assertTrue(criteria.setOperations().size() > 0);
        }

        @Test
        void testSetOperationBuilderChecksEachCustomAccessorRead() {
            final SubQuery query = new SubQuery("SELECT id FROM t");
            final Union union = new Union(query) {
                private int reads;

                @Override
                public Condition condition() {
                    return reads++ % 2 == 0 ? query : Filters.eq("id", 1);
                }
            };
            assertSame(query, union.subQuery());
            assertThrows(IllegalArgumentException.class, union::subQuery);
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(union));
        }

        @Test
        void testSetOperationBuilderRevalidatesCustomOperandsBeforePublishing() {
            final SubQuery query = new SubQuery("SELECT id FROM t");
            final Condition[] operand = { query };
            final Union union = new Union(query) {
                @Override
                public Condition condition() {
                    return operand[0];
                }
            };
            final Builder builder = Criteria.builder().add(union);
            for (final Condition invalid : Arrays.asList(null, Filters.eq("id", 1), new SubQuery())) {
                operand[0] = invalid;
                assertThrows(IllegalArgumentException.class, builder::build);
                assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(union));
            }
            operand[0] = query;
            assertEquals(" UNION SELECT id FROM t", builder.build().toString());

            final SubQuery[] exposed = { query };
            final Builder other = Criteria.builder().add(new Except(query) {
                @Override
                public SubQuery subQuery() {
                    return exposed[0];
                }
            });
            exposed[0] = null;
            assertThrows(IllegalArgumentException.class, other::build);
        }

        @Test
        void testSetOperationLineCommentsDoNotConsumeFollowingClauses() {
            final Criteria criteria = Criteria.builder().union(new SubQuery("SELECT id FROM archived_users -- trailing comment")).orderBy("id").build();

            assertEquals(" UNION SELECT id FROM archived_users -- trailing comment\n ORDER BY id", criteria.toString());
        }

        @Test
        void testSetOperationsRejectNullOrUninitializedSubQueryOnBuilderAndViaAdd() {
            final SubQuery uninitialized = new SubQuery();
            final SubQuery valid = Filters.subQuery("SELECT 1");
            final Builder builder = Criteria.builder().where(Filters.eq("a", 1));

            // Direct builder set-op methods reject null and uninitialized SubQuery.
            for (final Runnable call : List.<Runnable> of(() -> builder.union(null), () -> builder.unionAll(null), () -> builder.intersect(null),
                    () -> builder.except(null), () -> builder.minus(null))) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, call::run);
                assertTrue(ex.getMessage().contains("subQuery"), ex.getMessage());
            }
            for (final Runnable call : List.<Runnable> of(() -> builder.union(uninitialized), () -> builder.unionAll(uninitialized),
                    () -> builder.intersect(uninitialized), () -> builder.except(uninitialized), () -> builder.minus(uninitialized))) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, call::run);
                assertEquals("subQuery operator must not be null", ex.getMessage());
            }

            // add(setOp) rejects set-op clauses whose subQuery() returns null or an uninitialized SubQuery.
            final List<Clause> nullSubQuerySetOps = List.of(new Union(valid) {
                @Override
                public SubQuery subQuery() {
                    return null;
                }
            }, new UnionAll(valid) {
                @Override
                public SubQuery subQuery() {
                    return null;
                }
            }, new Intersect(valid) {
                @Override
                public SubQuery subQuery() {
                    return null;
                }
            }, new Except(valid) {
                @Override
                public SubQuery subQuery() {
                    return null;
                }
            }, new Minus(valid) {
                @Override
                public SubQuery subQuery() {
                    return null;
                }
            });
            for (final Clause setOp : nullSubQuerySetOps) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> builder.add(setOp), setOp.operator().toString());
                assertTrue(ex.getMessage().contains("subQuery"), ex.getMessage());
            }

            final List<Clause> uninitSubQuerySetOps = List.of(new Union(valid) {
                @Override
                public SubQuery subQuery() {
                    return uninitialized;
                }
            }, new UnionAll(valid) {
                @Override
                public SubQuery subQuery() {
                    return uninitialized;
                }
            }, new Intersect(valid) {
                @Override
                public SubQuery subQuery() {
                    return uninitialized;
                }
            }, new Except(valid) {
                @Override
                public SubQuery subQuery() {
                    return uninitialized;
                }
            }, new Minus(valid) {
                @Override
                public SubQuery subQuery() {
                    return uninitialized;
                }
            });
            for (final Clause setOp : uninitSubQuerySetOps) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> builder.add(setOp), setOp.operator().toString());
                assertEquals("subQuery operator must not be null", ex.getMessage());
            }

            // Uninitialized set-op clauses (null operator) are also rejected by add().
            for (final Clause uninitClause : List.of(new Union(), new UnionAll(), new Intersect(), new Except(), new Minus())) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> builder.add(uninitClause));
                assertEquals("Invalid condition for Criteria: operator must not be null", ex.getMessage());
            }

            // Rejected set operations leave the builder untouched.
            final Criteria built = builder.build();
            assertTrue(built.setOperations().isEmpty());
            assertEquals(" WHERE a = 1", built.toSql(NamingPolicy.NO_CHANGE));
        }
    }

    @Nested
    class AddingConditions {
        @Test
        void testBuilderAddRejectsOperatorTypeMismatchWithActionableException() {
            for (Operator operator : Arrays.asList(Operator.LIMIT, Operator.UNION, Operator.UNION_ALL, Operator.INTERSECT, Operator.EXCEPT, Operator.MINUS)) {
                IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(new FakeClauseCondition(operator)));

                assertTrue(error.getMessage().contains(operator.toString()), error.getMessage());
                assertTrue(error.getMessage().contains("FakeClauseCondition"), error.getMessage());
            }
        }

        @Test
        void testRepeatedAddsStayFlatAndBuilderReusePreservesPublishedSnapshots() {
            final Builder builder = Criteria.builder().where(Filters.eq("tenantId", 7));
            for (int i = 0; i < 10_000; i++) {
                builder.add(Filters.eq("n", i));
            }

            assertThrows(IllegalArgumentException.class, () -> builder.add(new SubQuery("SELECT 1")));
            final Criteria first = builder.orderBy("n").build();
            final And original = (And) first.where().condition();
            final List<Condition> view = original.conditions();
            assertEquals(10_001, view.size());
            assertEquals(7, first.parameters().getFirst());
            assertEquals(9_999, first.parameters().getLast());
            assertEquals(first, builder.build());

            final Criteria extended = builder.add(Filters.eq("n", 10_000)).build();
            assertEquals(10_002, extended.parameters().size());
            assertEquals(10_000, extended.parameters().getLast());
            assertEquals(10_001, view.size());
            assertEquals(9_999, first.parameters().getLast());

            builder.add(Filters.eq("discarded", 1)).add(new Where(Filters.eq("replacement", 3)));
            assertEquals(" WHERE replacement = 3 ORDER BY n", builder.build().toString());
        }

        @Test
        void testAddEmptyPredicateThrows() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.expr("   ")));
        }

        @Test
        void testAddGroupByRoutesToGroupBy() {
            Criteria c = Criteria.builder().add(new GroupBy("department")).build();

            assertNotNull(c.groupBy());
            assertTrue(c.toSql(NamingPolicy.NO_CHANGE).contains("GROUP BY department"), c.toString());
        }

        @Test
        void testAddHavingRoutesToHaving() {
            // Previously threw/recursed because the switch had no HAVING case (fell through to where()).
            Criteria c = Criteria.builder().add(new Having(Filters.gt("COUNT(*)", 5))).build();

            assertNotNull(c.having());
            assertNull(c.where());
            assertTrue(c.toSql(NamingPolicy.NO_CHANGE).contains("HAVING COUNT(*) > 5"), c.toString());
        }

        @Test
        void testAddJoinRoutesToJoinAndAccumulates() {
            Criteria c = Criteria.builder().add(new Join("orders", Filters.on("a", "b"))).add(new Join("payments", Filters.on("c", "d"))).build();

            // Joins accumulate; they are not replaced.
            assertEquals(2, c.joins().size());
        }

        @Test
        void testAddLimitRoutesToLimit() {
            Criteria c = Criteria.builder().add(new Limit(10)).build();

            assertNotNull(c.limit());
            assertEquals(10, c.limit().count());
        }

        @Test
        void testAddNestedCriteriaThrows() {
            Criteria nested = Criteria.builder().where(Filters.eq("a", 1)).build();
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(nested));
        }

        @Test
        void testAddNullThrows() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(null));
        }

        @Test
        void testAddOnOrUsingThrows() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.expr("ON a.id = b.id")));
        }

        @Test
        void testAddOrderByRoutesToOrderBy() {
            Criteria c = Criteria.builder().add(new OrderBy("createdDate")).build();

            assertNotNull(c.orderBy());
            assertNull(c.where());
            assertTrue(c.toSql(NamingPolicy.NO_CHANGE).contains("ORDER BY createdDate"), c.toString());
        }

        // --- Routing by operator. ---
        @Test
        void testAddPlainPredicateRoutesToWhere() {
            Criteria c = Criteria.builder().add(Filters.equal("status", "active")).build();

            assertNotNull(c.where());
            assertTrue(c.toSql(NamingPolicy.NO_CHANGE).contains("WHERE status = 'active'"), c.toString());
        }

        @Test
        void testAddQuantifiedOperandThrows() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.any(Filters.subQuery("SELECT 1"))));
        }

        // --- Replacement semantics for singleton clauses. ---
        @Test
        void testAddReplacesExistingSingletonClause() {
            Criteria c = Criteria.builder().add(new Limit(10)).add(new Limit(20)).build();
            assertEquals(20, c.limit().count());

            Criteria c2 = Criteria.builder().add(new OrderBy("colA")).add(new OrderBy("colB")).build();
            String sql = c2.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(sql.contains("colB"), sql);
            assertFalse(sql.contains("colA"), sql);

            // An explicit Where clause object still replaces the WHERE clause (only plain predicates are ANDed in).
            Criteria c3 = Criteria.builder().add(Filters.eq("a", 1)).add(new Where(Filters.eq("b", 2))).build();
            assertEquals(" WHERE b = 2", c3.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(2), c3.parameters());
        }

        // A second add(predicate) must AND into the existing WHERE clause, not silently drop the first predicate.
        @Test
        void testAddPlainPredicatesAreAndedIntoWhere() {
            final Criteria c = Criteria.builder().add(Filters.eq("tenantId", 7)).add(Filters.eq("id", 42)).build();

            assertEquals(" WHERE ((tenantId = 7) AND (id = 42))", c.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(7, 42), c.parameters());
            assertEquals(1, c.findConditions(Operator.WHERE).size());

            // Further adds extend the same AND instead of nesting it.
            final Criteria c3 = Criteria.builder().add(Filters.eq("a", 1)).add(Filters.eq("b", 2)).add(Filters.eq("c", 3)).build();
            assertEquals(" WHERE ((a = 1) AND (b = 2) AND (c = 3))", c3.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1, 2, 3), c3.parameters());

            // A predicate that cannot be a WHERE operand is rejected with the same message whether or not a WHERE exists,
            // and the existing WHERE clause is left unchanged.
            final String withoutWhere = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.subQuery("SELECT 1"))).getMessage();
            final Builder builder = Criteria.builder().add(Filters.eq("a", 1));
            final String withWhere = assertThrows(IllegalArgumentException.class, () -> builder.add(Filters.subQuery("SELECT 1"))).getMessage();
            assertEquals(withoutWhere, withWhere);
            assertEquals(" WHERE a = 1", builder.build().toSql(NamingPolicy.NO_CHANGE));
        }

        // Add(predicate) after where(...) ANDs into that WHERE clause too, including a raw where(String) and a user And.
        @Test
        void testAddPlainPredicateAfterWhereCombines() {
            final Criteria c = Criteria.builder().where(Filters.eq("a", 1)).orderBy("x").add(Filters.eq("b", 2)).build();
            assertEquals(" WHERE ((a = 1) AND (b = 2)) ORDER BY x", c.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1, 2), c.parameters());

            final Criteria raw = Criteria.builder().where("a > 1 OR b < 2").add(Filters.eq("c", 3)).build();
            assertEquals(" WHERE ((a > 1 OR b < 2) AND (c = 3))", raw.toSql(NamingPolicy.NO_CHANGE));

            final And userAnd = Filters.and(Filters.eq("a", 1), Filters.eq("b", 2));
            final Criteria extended = Criteria.builder().where(userAnd).add(Filters.or(Filters.eq("c", 3), Filters.eq("d", 4))).build();
            assertEquals(" WHERE ((a = 1) AND (b = 2) AND (((c = 3) OR (d = 4))))", extended.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1, 2, 3, 4), extended.parameters());
            // the caller's And is not modified
            assertEquals("((a = 1) AND (b = 2))", userAnd.toSql(NamingPolicy.NO_CHANGE));

            // where(...) after add(...) still replaces.
            final Criteria replaced = Criteria.builder().add(Filters.eq("a", 1)).add(Filters.eq("b", 2)).where(Filters.eq("c", 3)).build();
            assertEquals(" WHERE c = 3", replaced.toSql(NamingPolicy.NO_CHANGE));
        }

        // --- Chaining and validation. ---
        @Test
        void testAddReturnsBuilderForChaining() {
            Builder builder = Criteria.builder();
            assertTrue(builder == builder.add(Filters.equal("a", 1)));
        }

        @Test
        void testAddSetOperationsRouteCorrectly() {
            assertTrue(Criteria.builder().add(new Union(Filters.subQuery("SELECT 1"))).build().toString().contains("UNION"));
            assertTrue(Criteria.builder().add(new UnionAll(Filters.subQuery("SELECT 1"))).build().toString().contains("UNION ALL"));
            assertTrue(Criteria.builder().add(new Intersect(Filters.subQuery("SELECT 1"))).build().toString().contains("INTERSECT"));
            assertTrue(Criteria.builder().add(new Except(Filters.subQuery("SELECT 1"))).build().toString().contains("EXCEPT"));
            assertTrue(Criteria.builder().add(new Minus(Filters.subQuery("SELECT 1"))).build().toString().contains("MINUS"));
        }

        @Test
        void testAddStandaloneSubQueryThrows() {
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(Filters.subQuery("SELECT 1")));
        }

        @Test
        void testAddWhereClauseRoutesToWhere() {
            Criteria c = Criteria.builder().add(new Where(Filters.eq("id", 1))).build();

            assertNotNull(c.where());
            assertTrue(c.toSql(NamingPolicy.NO_CHANGE).contains("WHERE id = 1"), c.toString());
        }

        @Test
        void testAddRejectsChangedWhereOperatorWithoutReplacingEarlierPredicate() {
            final Operator[] role = { Operator.WHERE };
            final Where where = new Where(Filters.eq("tenant", 7)) {
                @Override
                public Operator operator() {
                    return role[0];
                }
            };
            final Builder builder = Criteria.builder().where(where);
            role[0] = Operator.ORDER_BY;
            assertThrows(IllegalArgumentException.class, () -> builder.add(Filters.eq("discarded", 1)));
            role[0] = Operator.WHERE;
            assertSame(where, builder.build().where());

            final Criteria result = builder.add(Filters.eq("active", 2)).build();
            assertEquals(List.of(7, 2), result.parameters());
            assertEquals(" WHERE ((tenant = 7) AND (active = 2))", result.toString());
        }

        @Test
        void testAddAnonymousConditionReportsItsClassName() {
            final Map<Operator, String> routed = new java.util.LinkedHashMap<>();
            routed.put(Operator.WHERE, "Where");
            routed.put(Operator.GROUP_BY, "GroupBy");
            routed.put(Operator.HAVING, "Having");
            routed.put(Operator.ORDER_BY, "OrderBy");
            routed.put(Operator.LIMIT, "Limit");
            routed.put(Operator.UNION, "Union");
            routed.put(Operator.JOIN, "Join");

            for (final Map.Entry<Operator, String> entry : routed.entrySet()) {
                final Operator op = entry.getKey();
                final Condition anonymousCondition = new AbstractCondition(op) {
                    @Override
                    public ImmutableList<Object> parameters() {
                        return ImmutableList.empty();
                    }

                    @Override
                    public String toSql(final NamingPolicy namingPolicy) {
                        return "1 = 1";
                    }
                };
                assertTrue(anonymousCondition.getClass().getSimpleName().isEmpty());

                final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(anonymousCondition));
                assertEquals("Condition with operator '" + op + "' must be an instance of " + entry.getValue() + ", but was: "
                        + anonymousCondition.getClass().getName(), error.getMessage());
            }
        }

        @Test
        void testAddLimitMatchesLimitOverload() {
            final Limit limit = new Limit(10);
            assertEquals(Criteria.builder().limit(limit).build(), Criteria.builder().add(limit).build());
            assertEquals(" LIMIT 10", Criteria.builder().add(limit).build().toSql(NamingPolicy.NO_CHANGE));
            // A second LIMIT replaces the first, as for limit(Limit).
            assertEquals(" LIMIT 5", Criteria.builder().add(limit).add(new Limit(5)).build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testAddReadsTheOperatorOnceAndBuildRechecksIt() {
            final int[] opReads = { 0 };
            final Limit flippingLimit = new Limit(5) {
                @Override
                public Operator operator() {
                    return ++opReads[0] == 1 ? Operator.LIMIT : Operator.WHERE;
                }
            };
            final Criteria.Builder flipBuilder = Criteria.builder().where(Filters.eq("tenant", 3)).add(flippingLimit);
            assertEquals(1, opReads[0]);
            assertThrows(IllegalArgumentException.class, flipBuilder::build);
        }

        @Test
        void testAddConditionWithNullOperatorThrowsIllegalArgumentException() {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().add(new NullOperatorCondition()));

            assertTrue(error.getMessage().contains("operator"));
        }

        @Test
        void testReplacingSingletonClauseKeepsPositionAndEquality() {
            final Criteria c1 = Criteria.builder().where(Filters.eq("a", 1)).orderBy("b").build();
            final Criteria c2 = Criteria.builder().where(Filters.eq("a", 1)).orderBy("b").where(Filters.eq("a", 1)).build();

            assertEquals(c1.toSql(NamingPolicy.NO_CHANGE), c2.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(c1, c2);
            assertEquals(c1.hashCode(), c2.hashCode());
            assertEquals(Operator.WHERE, c2.conditions().get(0).operator());

            final Criteria c3 = Criteria.builder().where(Filters.eq("a", 1)).orderBy("b").where(Filters.eq("a", 2)).build();
            assertEquals(" WHERE a = 2 ORDER BY b", c3.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(Operator.WHERE, c3.conditions().get(0).operator());
            assertEquals(2, c3.conditions().size());
        }

        @Test
        void testAddingAPredicateDoesNotCastAnotherClauseToWhere() {
            final Operator[] role = { Operator.CROSS_JOIN };
            final CrossJoin changing = new CrossJoin("items") {
                @Override
                public Operator operator() {
                    return role[0];
                }
            };

            final Builder builder = Criteria.builder().join(changing);
            role[0] = Operator.WHERE;
            builder.add(Filters.eq("tenant", 3));
            assertThrows(IllegalArgumentException.class, builder::build);
            role[0] = Operator.CROSS_JOIN;
            final Criteria result = builder.build();
            assertEquals(" CROSS JOIN items WHERE tenant = 3", result.toString());
            assertSame(changing, result.joins().getFirst());
        }

        @Test
        void testAddingToCustomPredicatesChecksTheirCurrentRoleBeforeChangingTheBuilder() {
            final String[] text = { "id > 0" };
            final SqlExpression custom = new SqlExpression(text[0]) {
                @Override
                public String literal() {
                    return text[0];
                }
            };
            final Builder first = Criteria.builder().where(custom);
            final Builder pending = Criteria.builder().add(Filters.eq("tenant", 1)).add(custom);
            final Builder flattened = Criteria.builder().where(Filters.and(custom, Filters.eq("base", 3))).add(custom);
            flattened.add(Filters.eq("visible", 4));
            text[0] = "WHERE id > 0";
            assertThrows(IllegalArgumentException.class, () -> first.add(Filters.eq("other", 2)));
            assertThrows(IllegalArgumentException.class, () -> pending.add(Filters.eq("other", 2)));
            assertThrows(IllegalArgumentException.class, () -> flattened.add(Filters.eq("other", 2)));
            // Replacing WHERE discards the retired custom predicate and its revalidation check.
            assertEquals(List.of(5, 6), pending.where(Filters.eq("fresh", 5)).add(Filters.eq("visible", 6)).build().parameters());
            text[0] = "id > 0";
            assertEquals(List.of(), first.build().parameters());
            assertEquals(List.of(3, 4), flattened.build().parameters());
            assertEquals(List.of(7), first.add(Filters.eq("ok", 7)).build().parameters());
        }

        /**
         * Second-pass locking test: addCondition's dedup logic must replace an existing WHERE/ORDER_BY/etc.,
         * but only those (joins and set ops accumulate).
         */
        @Test
        void testBuilderDedupesSingletonClausesButAccumulatesJoinsAndSetOps() {
            final SubQuery sub1 = new SubQuery("a", Arrays.asList("id"), null);
            final SubQuery sub2 = new SubQuery("b", Arrays.asList("id"), null);
            final Criteria c = Criteria.builder()
                    .where(Filters.eq("a", 1))
                    .where(Filters.eq("b", 2)) // replaces first WHERE
                    .leftJoin("t1", Filters.on("users.id", "t1.user_id"))
                    .leftJoin("t2", Filters.on("users.id", "t2.user_id")) // accumulates
                    .union(sub1)
                    .union(sub2) // accumulates
                    .orderBy("x")
                    .orderBy("y") // replaces first ORDER BY
                    .build();

            // Only the last WHERE should survive
            final String str = c.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("b ="), "should contain second where: " + str);
            assertFalse(str.contains("a ="), "should not contain replaced where: " + str);
            // Both joins should be present
            assertEquals(2, c.joins().size());
            // Both unions should be present
            assertEquals(2, c.setOperations().size());
            // Only one ORDER BY (the last)
            assertTrue(str.contains("ORDER BY y"));
            assertFalse(str.contains("ORDER BY x"));
        }

        @Test
        void testCustomConjunctionStillReceivesAndCalls() {
            final And custom = new And(Filters.eq("ignored", 0)) {
                @Override
                public And and(final Condition condition) {
                    return new And(Filters.eq("custom", 1), condition);
                }
            };
            final Criteria criteria = Criteria.builder().where(custom).add(Filters.eq("b", 2)).add(Filters.eq("c", 3)).build();
            assertEquals(" WHERE ((custom = 1) AND (b = 2) AND (c = 3))", criteria.toString());
        }

        @Test
        void testPendingPredicatesPreserveGroupingAndExplicitReplacements() {
            final Builder builder = Criteria.builder().add(Filters.eq("a", 1)).add(Filters.eq("b", 2));
            assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.on("bad", "join")));
            builder.orderBy("a").add(Filters.or(Filters.eq("c", 3), Filters.eq("d", 4)));
            final Criteria first = builder.build();
            assertEquals(" WHERE ((a = 1) AND (b = 2) AND (((c = 3) OR (d = 4)))) ORDER BY a", first.toString());
            assertEquals(List.of(1, 2, 3, 4), first.parameters());

            final Criteria second = first.toBuilder().add(Filters.eq("e", 5)).build();
            assertEquals(List.of(1, 2, 3, 4, 5), second.parameters());
            assertEquals(List.of(1, 2, 3, 4), first.parameters());
            assertEquals(" WHERE x > 2 ORDER BY a", builder.add(Filters.eq("z", 6)).where("x > 2").build().toString());
        }

        @Test
        void testReplacingLimitPreservesWhereEvenIfItsOperatorChangesAfterValidation() {
            final Limit replacement = new Limit(7) {
                private int reads;

                @Override
                public Operator operator() {
                    return ++reads == 2 ? Operator.WHERE : Operator.LIMIT;
                }
            };
            final Builder builder = Criteria.builder().where(Filters.eq("tenant", 3));
            builder.limit(replacement);
            // build() rechecks the override before exposing the clauses.
            assertThrows(IllegalArgumentException.class, builder::build);
            final Criteria result = builder.build();
            assertEquals(" WHERE tenant = 3 LIMIT 7", result.toString());
            assertEquals(List.of(3), result.parameters());
            assertSame(replacement, result.limit());
        }

        @Test
        void testReplacingWhereDoesNotDiscardAJoinWithAChangedOperator() {
            final Operator[] role = { Operator.CROSS_JOIN };
            final CrossJoin changing = new CrossJoin("items") {
                @Override
                public Operator operator() {
                    return role[0];
                }
            };
            final Builder builder = Criteria.builder().join(changing).where(Filters.eq("tenant", 1));
            role[0] = Operator.WHERE;
            builder.where(Filters.eq("tenant", 2));
            role[0] = Operator.CROSS_JOIN;
            final Criteria result = builder.build();
            assertEquals(" CROSS JOIN items WHERE tenant = 2", result.toString());
            assertSame(changing, result.joins().getFirst());
        }

        @Test
        void testReplaceClause() {
            Criteria criteria = Criteria.builder().where(Filters.eq("id", 1)).where(Filters.eq("id", 2)).build(); // Should replace the first where

            Clause where = criteria.where();
            Equal eq = (Equal) where.condition();
            assertEquals(2, (Integer) eq.propValue());
        }

        @Test
        void testReplaceClauses() {
            // Build with the final (replaced) values
            Criteria criteria = Criteria.builder()
                    .where(Filters.equal("status", "active"))
                    .groupBy("department")
                    .having("COUNT(*) > 5")
                    .orderBy("name")
                    .limit(10)
                    .where(Filters.equal("status", "inactive"))
                    .groupBy("location")
                    .having("COUNT(*) > 10")
                    .orderBy("age")
                    .limit(20)
                    .build();

            // Only latest values should exist
            assertEquals(5, criteria.conditions().size());
        }
    }

    @Nested
    class ClearingClauses {
        @Test
        void testClearWhereAlsoRemovesPendingPredicates() {
            final Criteria clearedPending = Criteria.builder().add(Filters.eq("a", 1)).add(Filters.eq("b", 2)).clearWhere().build();
            assertTrue(clearedPending.conditions().isEmpty());
        }

        @Test
        void testClearClausesAfterToBuilderPreservesTheOriginalCriteria() {
            final Criteria full = Criteria.builder()
                    .distinct()
                    .leftJoin("orders o", Filters.on("u.id", "o.user_id"))
                    .add(Filters.eq("a", 1))
                    .add(Filters.eq("b", 2))
                    .groupBy("dept")
                    .having("COUNT(*) > 1")
                    .union(Filters.subQuery("SELECT id FROM archive"))
                    .orderBy("id", SortDirection.DESC)
                    .limit(20, 10)
                    .build();
            final Criteria countCriteria = full.toBuilder().clearOrderBy().clearLimit().build();
            assertNull(countCriteria.orderBy());
            assertNull(countCriteria.limit());
            assertEquals("DISTINCT", countCriteria.selectModifier());
            assertEquals(1, countCriteria.joins().size());
            assertNotNull(countCriteria.where());
            assertNotNull(countCriteria.groupBy());
            assertNotNull(countCriteria.having());
            assertEquals(1, countCriteria.setOperations().size());
            assertNotNull(full.orderBy());
            assertNotNull(full.limit());

            final Criteria clearedAll = full.toBuilder()
                    .clearSelectModifier()
                    .clearJoins()
                    .clearWhere()
                    .clearGroupBy()
                    .clearHaving()
                    .clearSetOperations()
                    .clearOrderBy()
                    .clearLimit()
                    .build();
            assertTrue(clearedAll.conditions().isEmpty());
            assertNull(clearedAll.selectModifier());
        }
    }

    @Nested
    class Building {
        @Test
        void testBuildRevalidatesSingleAndPreviouslyCombinedCustomOperands() {
            final String[] text = { "status = 1" };
            final SqlExpression custom = new SqlExpression(text[0]) {
                @Override
                public String literal() {
                    return text[0];
                }
            };

            final List<Builder> builders = List.of(Criteria.builder().where(custom), Criteria.builder().having(custom), Criteria.builder().groupBy(custom),
                    Criteria.builder().orderBy(custom), Criteria.builder().add(custom).add(Filters.eq("tenant", 42)));
            for (final Builder builder : builders) {
                final Criteria valid = builder.build();
                text[0] = "ORDER BY id";
                assertThrows(IllegalArgumentException.class, builder::build);
                assertThrows(IllegalArgumentException.class, builder::build);
                text[0] = "status = 1";
                assertEquals(valid, builder.build());
            }

            final Condition[] exposed = { Filters.eq("x", 1) };
            final Builder replacing = Criteria.builder().where(new Where(exposed[0]) {
                @Override
                public Condition condition() {
                    return exposed[0];
                }
            });
            assertEquals(List.of(1), replacing.build().parameters());
            exposed[0] = SqlExpression.of("ON a.id = b.id");
            assertThrows(IllegalArgumentException.class, replacing::build);
            assertEquals(List.of(2), replacing.where(Filters.eq("x", 2)).build().parameters());
        }

        @Test
        void testBuildAtomicallyRejectsMutatedPendingPredicateChecks() {
            final String[] text = { "id > 0" };
            final SqlExpression mutable = new SqlExpression(text[0]) {
                @Override
                public String literal() {
                    return text[0];
                }
            };

            // Mutable predicate added first via where(), then combined into pendingWherePredicates via add().
            final Builder firstMutable = Criteria.builder().where(mutable).add(Filters.eq("b", 2));
            text[0] = "WHERE id > 0";
            assertThrows(IllegalArgumentException.class, firstMutable::build);
            // Atomic rollback: pending state is preserved, so a second build() still rejects it.
            assertThrows(IllegalArgumentException.class, firstMutable::build);
            text[0] = "id > 0";
            final Criteria builtFirst = firstMutable.build();
            assertEquals(" WHERE ((id > 0) AND (b = 2))", builtFirst.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(2), builtFirst.parameters());
            assertFalse(((And) builtFirst.where().condition()).hasValidatedOperands());

            // Mutable predicate added as a later pending predicate.
            final Builder middleMutable = Criteria.builder().where(Filters.eq("a", 1)).add(mutable).add(Filters.eq("c", 3));
            text[0] = "   ";
            assertThrows(IllegalArgumentException.class, middleMutable::build);
            assertThrows(IllegalArgumentException.class, middleMutable::build);
            text[0] = "id > 0";
            final Criteria builtMiddle = middleMutable.build();
            assertEquals(" WHERE ((a = 1) AND (id > 0) AND (c = 3))", builtMiddle.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1, 3), builtMiddle.parameters());

            // Mutable predicate flattened from an unvalidated And into pendingPredicateChecks.
            final Builder flattenedMutable = Criteria.builder().where(new And(mutable, Filters.eq("a", 1))).add(Filters.eq("b", 2));
            text[0] = "id > 0 /* open";
            assertThrows(IllegalArgumentException.class, flattenedMutable::build);
            text[0] = "id > 0";
            assertEquals(" WHERE ((id > 0) AND (a = 1) AND (b = 2))", flattenedMutable.build().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testBuildAndToBuilderRecheckMutableJoinPredicates() {
            final String[] joinSql = { "u.id = o.user_id" };
            final SqlExpression mutableJoinPred = new SqlExpression(joinSql[0]) {
                @Override
                public String literal() {
                    return joinSql[0];
                }
            };
            final Criteria.Builder joinBuilder = Criteria.builder().join("orders o", mutableJoinPred);
            final Criteria validJoinCriteria = joinBuilder.build();
            joinSql[0] = "WHERE 1 = 1";
            assertThrows(IllegalArgumentException.class, joinBuilder::build);
            assertThrows(IllegalArgumentException.class, validJoinCriteria::toBuilder);
        }

        @Test
        void testBuildValidatesEachPendingCustomPredicateOncePerCall() {
            final int[] litCalls = { 0 };
            final String[] exprText = { "x > 0" };
            final SqlExpression countingExpr = new SqlExpression(exprText[0]) {
                @Override
                public String literal() {
                    litCalls[0]++;
                    return exprText[0];
                }
            };
            final Criteria.Builder pendingBuilder = Criteria.builder();
            for (int i = 0; i < 20; i++) {
                pendingBuilder.add(Filters.eq("c" + i, i));
            }
            pendingBuilder.add(countingExpr);
            litCalls[0] = 0;
            pendingBuilder.build();
            assertEquals(1, litCalls[0], "custom pending WHERE predicate should be validated once during build()");
            exprText[0] = "WHERE 1 = 1";
            assertThrows(IllegalArgumentException.class, pendingBuilder::build);
        }

        @Test
        void testBuildMarksStableConjunctionsValidated() {
            final Criteria allStableCriteria = Criteria.builder().add(Filters.eq("a", 1)).add(Filters.eq("b", 2)).build();
            assertTrue(((And) allStableCriteria.where().condition()).hasValidatedOperands());
        }
    }

    private static void invokeCheckCondition(final Criteria.Builder builder, final Condition condition) {
        try {
            // The builder validates each stored clause with Criteria's own private validator.
            java.lang.reflect.Method method = Criteria.class.getDeclaredMethod("validateCriteriaCondition", Condition.class);
            method.setAccessible(true);
            method.invoke(null, condition);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw (RuntimeException) e.getCause();
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static final class FakeClauseCondition extends AbstractCondition {
        FakeClauseCondition(final Operator operator) {
            super(operator);
        }

        @Override
        public com.landawn.abacus.util.ImmutableList<Object> parameters() {
            return com.landawn.abacus.util.ImmutableList.empty();
        }

        @Override
        public String toSql(final NamingPolicy namingPolicy) {
            return operator().toString();
        }
    }

    private static final class NullOperatorCondition implements Condition {
        @Override
        public Operator operator() {
            return null;
        }

        @Override
        public com.landawn.abacus.util.ImmutableList<Object> parameters() {
            return com.landawn.abacus.util.ImmutableList.empty();
        }

        @Override
        public String toSql(final NamingPolicy namingPolicy) {
            return "invalid";
        }
    }

    private static final class WrongConcreteClause extends Clause {
        WrongConcreteClause(final Operator operator) {
            super(operator, Filters.expr("x"));
        }
    }

    private static final class CustomWhereClause extends Clause {
        CustomWhereClause() {
            super(Operator.WHERE, Filters.eq("id", 1));
        }
    }

    private static final class CustomGroupByClause extends Clause {
        CustomGroupByClause() {
            super(Operator.GROUP_BY, Filters.expr("department"));
        }
    }

    private static final class CustomHavingClause extends Clause {
        CustomHavingClause() {
            super(Operator.HAVING, Filters.gt("COUNT(*)", 1));
        }
    }

    private static final class CustomOrderByClause extends Clause {
        CustomOrderByClause() {
            super(Operator.ORDER_BY, Filters.expr("name"));
        }
    }
}
