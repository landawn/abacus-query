package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SortDirection;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

public class AbstractConditionTest extends TestBase {

    @Nested
    class Composition {
        @Test
        void testAnd() {
            Equal cond1 = new Equal("status", "active");
            Equal cond2 = new Equal("age", 18);

            And result = cond1.and(cond2);
            assertNotNull(result);
            assertEquals(Operator.AND, result.operator());
            assertEquals(Integer.valueOf(2), result.conditions().size());
        }

        @Test
        void testAnd_NullCondition() {
            Equal cond = new Equal("status", "active");
            assertThrows(IllegalArgumentException.class, () -> cond.and(null));
        }

        @Test
        void testChainedOperations() {
            Equal cond1 = new Equal("a", 1);
            Equal cond2 = new Equal("b", 2);
            Equal cond3 = new Equal("c", 3);

            And and = cond1.and(cond2).and(cond3);
            assertEquals(3, and.conditions().size());
        }

        @Test
        void testComplexConditionChaining() {
            TestCondition cond1 = new TestCondition(Operator.EQUAL, "val1");
            TestCondition cond2 = new TestCondition(Operator.NOT_EQUAL, "val2");
            TestCondition cond3 = new TestCondition(Operator.GREATER_THAN, "val3");
            TestCondition cond4 = new TestCondition(Operator.LESS_THAN, "val4");

            // Test complex chaining: (cond1 AND cond2) OR (cond3 AND cond4)
            And and1 = cond1.and(cond2);
            And and2 = cond3.and(cond4);
            Or complex = and1.or(and2);

            assertNotNull(complex);
            assertEquals(2, complex.conditions().size());

            // Test NOT of complex condition
            Not notComplex = complex.not();
            assertNotNull(notComplex);
            assertEquals(complex, notComplex.condition());
        }

        @Test
        void testMixedComposableOperations() {
            Equal cond1 = new Equal("a", 1);
            Equal cond2 = new Equal("b", 2);

            And and = cond1.and(cond2);
            Not not = and.not();

            assertNotNull(not);
            assertEquals(Operator.NOT, not.operator());
        }

        @Test
        void testNot() {
            Equal cond = new Equal("status", "active");
            Not result = cond.not();

            assertNotNull(result);
            assertEquals(Operator.NOT, result.operator());
            assertSame(cond, result.condition());
        }

        @Test
        void testOr() {
            Equal cond1 = new Equal("status", "active");
            Equal cond2 = new Equal("status", "pending");

            Or result = cond1.or(cond2);
            assertNotNull(result);
            assertEquals(Operator.OR, result.operator());
            assertEquals(Integer.valueOf(2), result.conditions().size());
        }

        @Test
        void testOr_NullCondition() {
            Equal cond = new Equal("status", "active");
            assertThrows(IllegalArgumentException.class, () -> cond.or(null));
        }
    }

    @Nested
    class OperandValidation {
        // The clause-keyword prefilters only skip work: every spelling decides exactly as the full check does.
        @Test
        void testClauseKeywordPrefiltersKeepClassification() {
            for (final String clause : Arrays.asList("order by x", "ORDER/* c */BY x", "left outer join t", "Left  Join t", "union all select 1", "for update",
                    "where x = 1", "offset 5", "group\tby a")) {
                assertTrue(AbstractCondition.isClause(Filters.expr(clause)), clause);
            }

            for (final String predicate : Arrays.asList("status = 1", "firstName", "left = 1", "orderly = 1", "order_by = 1", "\u017Frder by x", "offset > 5",
                    "left outer = 1", "unionx all")) {
                assertFalse(AbstractCondition.isClause(Filters.expr(predicate)), predicate);
            }

            assertTrue(AbstractCondition.isClause("ORDER BY"));
            assertFalse(AbstractCondition.isClause("ORDER"));
            assertFalse(AbstractCondition.isClause("firstName"));
        }

        @Test
        void testClauseDetectionDoesNotTreatEnumNamesAsSqlKeywords() {
            for (final String column : Arrays.asList("order_by", "group_by", "left_join", "right_join", "full_join", "cross_join", "inner_join", "natural_join",
                    "union_all", "for_update", "ORDER_BY")) {
                final SqlExpression predicate = Filters.expr(column + " = 1");
                assertFalse(AbstractCondition.isClause(predicate), column);
                assertEquals("WHERE " + column + " = 1", new Where(predicate).toString());
                assertEquals("ORDER BY " + column, new OrderBy(column).toString());
                assertEquals("((" + column + " = 1) AND (enabled = true))", predicate.and(new Equal("enabled", true)).toString());
            }

            // Operator lookup still supports enum aliases; only SQL-text clause detection differs.
            assertEquals(Operator.ORDER_BY, Operator.of("order_by"));
            assertTrue(AbstractCondition.isClause(Filters.expr("order by id")));
            assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("ORDER BY id")));

            // The String overload applies the same rule, so both entry points agree on every spelling.
            for (final String alias : Arrays.asList("order_by", "group_by", "left_join", "union_all", "for_update", "ORDER_BY")) {
                assertFalse(AbstractCondition.isClause(alias), alias);
                assertNotNull(Operator.of(alias), alias);
            }

            for (final String sqlToken : Arrays.asList("WHERE", "ORDER BY", "group by", "Left Join", "UNION ALL", "FOR UPDATE")) {
                assertTrue(AbstractCondition.isClause(sqlToken), sqlToken);
            }

            assertFalse(AbstractCondition.isClause("="));
            assertFalse(AbstractCondition.isClause("AND"));
            assertFalse(AbstractCondition.isClause((String) null));
            assertFalse(AbstractCondition.isClause(""));
        }

        @Test
        void testClauseKeywordColumnFollowedByExtendedPredicateOperatorIsNotAClause() {
            for (final String predicate : new String[] { "offset <=> 5", "offset == 5", "offset ^= 5", "offset !< 5", "offset !> 5", "offset ~ 'x'",
                    "minus ~'x'", "offset !~ 'x'", "offset ~* 'x'", "offset !~* 'x'", "offset REGEXP 'x'", "offset rlike 'x'", "minus GLOB 'x*'",
                    "offset REGEXP col2", "offset REGEXP patternColumn", "offset SIMILAR TO 'x'", "offset similar to'x'", "offset NOT REGEXP 'x'",
                    "offset NOT RLIKE 'x'", "offset NOT GLOB 'x'", "offset NOT SIMILAR TO 'x'", "offset LIKE'x%'", "offset ILIKE'x%'", "offset REGEXP'x'",
                    "offset BETWEEN'1' AND '2'", "offset NOT LIKE'x%'", "offset IN(1, 2)", "offset /* c */ <=> 5" }) {
                assertFalse(AbstractCondition.isClause(Filters.expr(predicate)), predicate);
            }

            assertEquals("SELECT a FROM t WHERE offset <=> 5", Dsl.PSC.select("a").from("t").where(Filters.expr("offset <=> 5")).build().query());
            assertEquals("((a = 1) AND (offset REGEXP 'x'))", Filters.eq("a", 1).and(Filters.expr("offset REGEXP 'x'")).toString());
            assertEquals("WHERE offset LIKE'x%'", Filters.where(Filters.expr("offset LIKE'x%'")).toString());
        }

        @Test
        void testClauseKeywordColumnFollowedByPredicateOperatorIsNotAClause() {
            // OFFSET/MINUS are non-reserved in several databases, so they can be unquoted column names.
            assertEquals("WHERE offset > 5", Filters.where(Filters.expr("offset > 5")).toString());
            assertEquals("((minus = 1) AND (a = 1))", Filters.and(Filters.expr("minus = 1"), Filters.eq("a", 1)).toString());
            assertEquals("NOT (offset IS NULL)", Filters.not(Filters.expr("offset IS NULL")).toString());
            assertEquals("WHERE offset NOT IN (1, 2)", Filters.where(Filters.expr("offset NOT IN (1, 2)")).toString());
            assertEquals("SELECT a FROM t WHERE offset > 5", Dsl.PSC.select("a").from("t").where(Filters.expr("offset > 5")).build().query());

            // Real clause fragments are still rejected.
            assertThrows(IllegalArgumentException.class, () -> Filters.where(Filters.expr("OFFSET 5")));
            assertThrows(IllegalArgumentException.class, () -> Filters.where(Filters.expr("WHERE NOT a = 1")));
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.expr("LIMIT 10"), Filters.eq("a", 1)));
        }

        @Test
        void testClauseKeywordGluedToQuotedIdentifierIsStillAClause() {
            // Regression: SqlParser.nextToken keeps a quoted region glued to the preceding word ("BY\"id\"" is one token),
            // so these clauses were classified as predicates: subQuery wrapped them in WHERE and junctions accepted them.
            assertEquals("SELECT id FROM t ORDER BY\"id\"", Filters.subQuery("t", Arrays.asList("id"), Filters.expr("ORDER BY\"id\"")).toString());
            assertEquals("SELECT id FROM t GROUP BY`id`", Filters.subQuery("t", Arrays.asList("id"), Filters.expr("GROUP BY`id`")).toString());
            assertEquals("SELECT id FROM t WHERE\"x\" = 1", Filters.subQuery("t", Arrays.asList("id"), Filters.expr("WHERE\"x\" = 1")).toString());

            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("ORDER BY\"id\"")));
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("LEFT JOIN[t] ON 1 = 1")));
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("ON\"a\" = \"b\"")));

            // A non-reserved keyword used as a column with a subscript is still a predicate.
            assertEquals("((a = 1) AND (offset[1] > 5))", Filters.and(Filters.eq("a", 1), Filters.expr("offset[1] > 5")).toString());
        }

        @Test
        void testComposableOperandRejectionNamesTheConditionType() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Not(Filters.subQuery("SELECT 1")));
            assertTrue(e.getMessage().contains("SubQuery"), e.getMessage());
        }

        @Test
        void testGluedClauseKeywordsConnectorsAndPredicateNearMisses() {
            // Covers clause detection for a glued third keyword and a glued bracket, ON/USING connectors glued to a quoted or
            // bracketed name inside a Join, and identifier near misses that must stay predicates.
            assertTrue(AbstractCondition.isClause(Filters.expr("LEFT OUTER JOIN\"t\" ON 1=1")));
            assertEquals("SELECT id FROM t LEFT OUTER JOIN\"t\" ON 1=1",
                    Filters.subQuery("t", Arrays.asList("id"), Filters.expr("LEFT OUTER JOIN\"t\" ON 1=1")).toString());
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("LEFT OUTER JOIN\"t\" ON 1=1")));
            assertEquals("SELECT id FROM t ORDER BY[id]", Filters.subQuery("t", Arrays.asList("id"), Filters.expr("ORDER BY[id]")).toString());
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("ORDER BY[id]")));

            assertThrows(IllegalArgumentException.class, () -> new Join("t", Filters.expr("USING\"a\"")));
            assertThrows(IllegalArgumentException.class, () -> new Join("t", Filters.expr("ON\"a\" = \"b\"")));
            assertThrows(IllegalArgumentException.class, () -> new Join("t", Filters.expr("USING[a]")));

            assertEquals("((a = 1) AND (offset[1] LIKE'x%'))", Filters.and(Filters.eq("a", 1), Filters.expr("offset[1] LIKE'x%'")).toString());
            assertEquals("((a = 1) AND (\"where\" = 1))", Filters.and(Filters.eq("a", 1), Filters.expr("\"where\" = 1")).toString());
            assertEquals("((a = 1) AND (group\"x\" = 1))", Filters.and(Filters.eq("a", 1), Filters.expr("group\"x\" = 1")).toString());
        }

        @Test
        void testIsClause_LeadingCommentContainingClauseToken() {
            // Regression: the second-token scan must locate the token boundary via the comment-aware
            // nextTokenEndIndex. A raw indexOf(firstToken) would bind to the token's earlier occurrence
            // inside the leading comment and misread the second token, so these would return false.
            assertTrue(AbstractCondition.isClause(Filters.expr("/* GROUP */ GROUP BY x")));
            assertTrue(AbstractCondition.isClause(Filters.expr("/* ORDER */ ORDER BY name")));
        }

        @Test
        void testIsClause_StringEdgeCases() {
            assertFalse(AbstractCondition.isClause((String) null));
            assertTrue(AbstractCondition.isClause("WHERE"));
        }

        @Test
        void testNonReservedClauseKeywordWithGluedSubscriptIsAPredicate() {
            // Regression: "minus[1] + 2 > 0" (legal PostgreSQL; MINUS is not a PostgreSQL keyword) was classified as a clause, so
            // junctions rejected it and subQuery dropped the WHERE before "offset[1]::int > 5".
            assertFalse(AbstractCondition.isClause(Filters.expr("minus[1] + 2 > 0")));
            assertEquals("((a = 1) AND (minus[1] + 2 > 0))", Filters.and(Filters.eq("a", 1), Filters.expr("minus[1] + 2 > 0")).toString());
            assertEquals("SELECT id FROM t WHERE offset[1]::int > 5",
                    Filters.subQuery("t", Arrays.asList("id"), Filters.expr("offset[1]::int > 5")).toString());
            assertEquals("SELECT id FROM t WHERE limit[1] > 0", Filters.subQuery("t", Arrays.asList("id"), Filters.expr("limit[1] > 0")).toString());
            assertEquals("SELECT id FROM t WHERE minus[1] + 2 > 0", Dsl.PSC.select("id").from("t").where(Filters.expr("minus[1] + 2 > 0")).build().query());

            // Keywords reserved everywhere, and the unglued form, are still clauses.
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("where[1] > 0")));
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("union[1] > 0")));
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.eq("a", 1), Filters.expr("minus + 2 > 0")));
            assertEquals("SELECT id FROM t OFFSET 5", Filters.subQuery("t", Arrays.asList("id"), Filters.expr("OFFSET 5")).toString());
        }

        @Test
        void testOffsetAndForUpdateCannotBeComposedAsPredicates() {
            TestCondition offset = new TestCondition(Operator.OFFSET, "10");
            TestCondition forUpdate = new TestCondition(Operator.FOR_UPDATE, "");

            assertThrows(IllegalArgumentException.class, () -> offset.and(Filters.eq("id", 1)));
            assertThrows(IllegalArgumentException.class, () -> forUpdate.or(Filters.eq("id", 1)));
        }

        @Test
        void testOuterJoinExpressionsAreRecognizedAsClauses() {
            assertTrue(AbstractCondition.isClause(Filters.expr("LEFT OUTER JOIN orders o ON o.user_id = u.id")));
            assertTrue(AbstractCondition.isClause(Filters.expr("right /* hint */ outer join orders o on o.user_id = u.id")));
            assertTrue(AbstractCondition.isClause(Filters.expr("FULL OUTER JOIN orders o ON o.user_id = u.id")));

            assertThrows(IllegalArgumentException.class, () -> Filters.eq("active", true).and(Filters.expr("LEFT OUTER JOIN orders o ON o.user_id = u.id")));
        }

        @Test
        void testNaturalJoinVariantsAndGuardedOuterKeyword() {
            for (final String clause : Arrays.asList("NATURAL JOIN orders", "NATURAL INNER JOIN orders", "NATURAL LEFT JOIN orders",
                    "NATURAL LEFT OUTER JOIN orders", "NATURAL RIGHT JOIN orders", "NATURAL RIGHT OUTER JOIN orders", "NATURAL FULL JOIN orders",
                    "NATURAL FULL OUTER JOIN orders", "natural /* c */ left /* c */ outer /* c */ join\"orders\"")) {
                assertTrue(AbstractCondition.isClause(Filters.expr(clause)), clause);
                assertThrows(IllegalArgumentException.class, () -> Filters.eq("active", true).and(Filters.expr(clause)), clause);
            }

            for (final String nonClause : Arrays.asList("ORDER OUTER BY x", "GROUP OUTER BY x", "FOR OUTER UPDATE", "INNER OUTER JOIN t", "CROSS OUTER JOIN t",
                    "NATURAL OUTER JOIN t", "NATURAL INNER OUTER JOIN t", "NATURAL CROSS JOIN t", "NATURAL LEFT", "NATURAL LEFT OUTER", "NATURAL INNER")) {
                assertFalse(AbstractCondition.isClause(Filters.expr(nonClause)), nonClause);
            }

            // ASCII-only matching rejects non-ASCII Unicode foldings just like Operator.of(Locale.ROOT).
            assertFalse(AbstractCondition.isClause("L\u0130MIT"));
            assertFalse(AbstractCondition.isClause("L\u0131MIT"));
            assertFalse(AbstractCondition.isClause("ORDER B\u017F"));
        }

        @Test
        void testPredicateKeywordLookaheadIsStackSafeAndAsciiOnly() {
            // Each ambiguous operator requires looking ahead to decide if it is a column name.
            final String sequence = "offset " + "glob ".repeat(20_000);
            assertTrue(AbstractCondition.isClause(Filters.expr(sequence + "value")));
            assertFalse(AbstractCondition.isClause(Filters.expr(sequence + "not rlike 'abc'")));
            assertTrue(AbstractCondition.isClause(Filters.expr("offset l\u0131ke 'abc'")));
            assertTrue(AbstractCondition.isClause(Filters.expr("offset \u0131s null")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset LiKe 'abc'")));

            // A quote in a skipped comment must not conceal the non-ASCII space that separates ORDER from BY.
            assertTrue(AbstractCondition.isClause(Filters.expr("/* ' */ ORDER\u00a0BY id")));
        }

        @Test
        void testPropertyLineCommentsDoNotConsumePredicateSyntax() {
            final String propName = "id -- trailing comment";
            final String prefix = propName + "\n ";

            assertEquals(prefix + "= 1", new Equal(propName, 1).toString());
            assertEquals(prefix + "IS NULL", new Equal(propName, null).toString());
            assertEquals(prefix + "BETWEEN 1 AND 2", new Between(propName, 1, 2).toString());
            assertEquals(prefix + "IN (1, 2)", new In(propName, List.of(1, 2)).toString());
            assertEquals(prefix + "IN (SELECT id FROM users)", new InSubQuery(propName, new SubQuery("SELECT id FROM users")).toString());
            assertEquals("(" + propName + "\n, tenantId) IN ((1, 2))", new In(List.of(propName, "tenantId"), List.of(List.of(1, 2))).toString());
            assertEquals("\"id--tail\" = 1", new Equal("\"id--tail\"", 1).toString());
            assertEquals(prefix + "= 1", new Equal(propName + "\n", 1).toString());
        }

        @Test
        void testRealClausesStillClassifiedAsClausesAfterOperatorWidening() {
            for (final String clause : new String[] { "OFFSET 5 ROWS", "OFFSET 5", "WHERE a = 1", "LIMIT 10", "UNION SELECT 1", "ORDER BY x", "GROUP BY x",
                    "WHERE ~flags & 4 = 0", "WHERE glob = 1", "WHERE regexp IS NULL", "WHERE rlike NOT IN (1)", "WHERE NOT regexp = 1", "WHERE similar = 1",
                    "WHERE glob", "HAVING COUNT(*) > 1", "EXCEPT SELECT 1", "MINUS SELECT 1" }) {
                assertTrue(AbstractCondition.isClause(Filters.expr(clause)), clause);
            }

            assertThrows(IllegalArgumentException.class, () -> Filters.where(Filters.expr("OFFSET 5 ROWS")));
            assertThrows(IllegalArgumentException.class, () -> Filters.where(Filters.expr("WHERE glob = 1")));
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.expr("WHERE ~flags = 0"), Filters.eq("a", 1)));
        }

        @Test
        void testReservedClauseKeywordFollowedBySpacedUnaryTildeIsAClause() {
            // WHERE/HAVING/UNION/JOIN are reserved everywhere, so "~ " after them is unary bitwise NOT, not a regex match
            // on a column named "where" (previously Filters.where rendered "WHERE WHERE ~ flags & 4 = 0").
            for (final String clause : new String[] { "WHERE ~ flags & 4 = 0", "HAVING ~ flags = 0", "where = 1", "UNION ~ x", "JOIN ~ x" }) {
                assertTrue(AbstractCondition.isClause(Filters.expr(clause)), clause);
            }

            assertThrows(IllegalArgumentException.class, () -> Filters.where("WHERE ~ flags & 4 = 0"));
            assertThrows(IllegalArgumentException.class, () -> Filters.where("HAVING ~ flags = 0"));

            // Keywords that are non-reserved somewhere keep the identifier carve-out.
            assertFalse(AbstractCondition.isClause(Filters.expr("offset ~ 'x'")));
            assertFalse(AbstractCondition.isClause(Filters.expr("minus IS NULL")));
        }
    }

    @Nested
    class PropertiesAndSorting {
        @Test
        void testConcatPropNames_CollectionFourOrMore() {
            OrderBy orderBy = new OrderBy("col1", "col2", "col3", "col4", "col5");
            String str = orderBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("col1"));
            assertTrue(str.contains("col2"));
            assertTrue(str.contains("col3"));
            assertTrue(str.contains("col4"));
            assertTrue(str.contains("col5"));
        }

        @Test
        void testConcatPropNames_CollectionSingleItem() {
            OrderBy orderBy = new OrderBy("single");
            String str = orderBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("single"));
        }

        @Test
        void testConcatPropNames_CollectionThreeItems() {
            OrderBy orderBy = new OrderBy("a", "b", "c");
            String str = orderBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("a"));
            assertTrue(str.contains("b"));
            assertTrue(str.contains("c"));
        }

        @Test
        void testConcatPropNames_CollectionTwoItems() {
            OrderBy orderBy = new OrderBy("first", "second");
            String str = orderBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("first"));
            assertTrue(str.contains("second"));
        }

        @Test
        void testConcatPropNames_EmptyArray() {
            // Testing through GroupBy with no props - just verify it can be created
            GroupBy groupBy = new GroupBy();
            assertNotNull(groupBy);
            // Note: toString() on empty GroupBy throws NPE, this is expected behavior
        }

        @Test
        void testConcatPropNames_FourNames() {
            GroupBy groupBy = new GroupBy("col1", "col2", "col3", "col4");
            String str = groupBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("col1"));
            assertTrue(str.contains("col2"));
            assertTrue(str.contains("col3"));
            assertTrue(str.contains("col4"));
        }

        @Test
        void testConcatPropNames_SingleName() {
            // Tested indirectly through other condition classes
            Equal condition = new Equal("name", "value");
            assertNotNull(condition.propName());
        }

        @Test
        void testConcatPropNames_ThreeNames() {
            GroupBy groupBy = new GroupBy("col1", "col2", "col3");
            String str = groupBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("col1"));
            assertTrue(str.contains("col2"));
            assertTrue(str.contains("col3"));
        }

        @Test
        void testConcatPropNames_TwoNames() {
            GroupBy groupBy = new GroupBy("col1", "col2");
            String str = groupBy.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("col1"));
            assertTrue(str.contains("col2"));
        }

        @Test
        void testCreateSortExpression_CollectionRejectsEmptyProperty() {
            assertThrows(IllegalArgumentException.class,
                    () -> AbstractCondition.createSortSpec(Arrays.asList("id", ""), com.landawn.abacus.query.SortDirection.ASC));
        }

        @Test
        void testCreateSortExpression_CollectionRejectsNullDirection() {
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(Arrays.asList("id"), null));
        }

        @Test
        void testCreateSortExpression_MapRejectsEmptyProperty() {
            java.util.Map<String, com.landawn.abacus.query.SortDirection> orders = new java.util.LinkedHashMap<>();
            orders.put("", com.landawn.abacus.query.SortDirection.ASC);

            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(orders));
        }

        @Test
        void testCreateSortExpression_MapRejectsNullDirection() {
            java.util.Map<String, com.landawn.abacus.query.SortDirection> orders = new java.util.LinkedHashMap<>();
            orders.put("id", null);

            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(orders));
        }

        @Test
        void testCreateSortExpression_SinglePropertyRejectsNullDirection() {
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec("id", null));
        }

        @Test
        void testCreateSortExpression_StringArrayRejectsEmptyProperty() {
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec("id", ""));
        }

        @Test
        void testCreateSortSpecRejectsBlankPropertyNames() {
            Map<String, SortDirection> orders = new LinkedHashMap<>();
            orders.put("   ", SortDirection.ASC);

            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec("   "));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec("   ", SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(Arrays.asList("name", "   "), SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(orders));
        }

        @Test
        void testCreateSortSpecThreeNamedColumns() {
            String result = AbstractCondition.createSortSpec("a", "b", "c");

            assertEquals("a, b, c", result);
        }

        @Test
        void testCreateSortSpecWithCollectionAndDirection() {
            List<String> props = Arrays.asList("year", "month", "day");
            String result = AbstractCondition.createSortSpec(props, SortDirection.ASC);
            assertEquals("year ASC, month ASC, day ASC", result);
        }

        @Test
        void testCreateSortSpecWithDescendingFirstColumn() {
            Map<String, SortDirection> orders = new LinkedHashMap<>();
            orders.put("first", SortDirection.DESC);
            orders.put("second", SortDirection.ASC);

            String result = AbstractCondition.createSortSpec(orders);

            assertEquals("first DESC, second ASC", result);
        }

        @Test
        void testCreateSortSpecWithDirection() {
            String result = AbstractCondition.createSortSpec("price", SortDirection.DESC);

            assertEquals("price DESC", result);
        }

        @Test
        void testCreateSortSpecWithEmptyCollection() {
            List<String> emptyList = Arrays.asList();
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(emptyList, SortDirection.ASC));
        }

        @Test
        void testCreateSortSpecWithEmptyMap() {
            Map<String, SortDirection> emptyMap = new LinkedHashMap<>();
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(emptyMap));
        }

        @Test
        void testCreateSortSpecWithEmptyVarArgs() {
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec());
        }

        @Test
        void testCreateSortSpecWithMap() {
            Map<String, SortDirection> orders = new LinkedHashMap<>();
            orders.put("col1", SortDirection.ASC);
            orders.put("col2", SortDirection.DESC);

            String result = AbstractCondition.createSortSpec(orders);
            assertEquals("col1 ASC, col2 DESC", result);
        }

        @Test
        void testCreateSortSpecWithSingleProperty() {
            String result = AbstractCondition.createSortSpec("name");

            assertEquals("name", result);
        }

        @Test
        void testCreateSortSpecWithSinglePropertyAndDirection() {
            String result = AbstractCondition.createSortSpec("salary", SortDirection.DESC);
            assertEquals("salary DESC", result);
        }

        @Test
        void testCreateSortSpecWithStrings() {
            String result = AbstractCondition.createSortSpec("name", "age", "city");

            assertEquals("name, age, city", result);
        }

        @Test
        void testCreateSortSpecWithTwoColumnCollection() {
            List<String> props = Arrays.asList("col1", "col2");
            String result = AbstractCondition.createSortSpec(props, SortDirection.ASC);

            assertEquals("col1 ASC, col2 ASC", result);
        }

        @Test
        void testCreateSortSpecWithVarArgs() {
            String result = AbstractCondition.createSortSpec("col1", "col2", "col3");
            assertEquals("col1, col2, col3", result);
        }

        @Test
        void testSortKeyWithUnterminatedBlockCommentIsRejected() {
            // Regression: an unclosed "/*" swallowed the key's direction and every later key, and the renderer silently
            // dropped the comment ("ORDER BY name " instead of "ORDER BY name DESC").
            assertThrows(IllegalArgumentException.class, () -> new OrderBy("name /*", SortDirection.DESC));
            assertThrows(IllegalArgumentException.class, () -> new OrderBy("a /* x", "b"));
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(Arrays.asList("dept /* x", "team"), SortDirection.DESC));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy("dept /* x", "team"));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("name /*/", SortDirection.DESC));

            // Closed block comments and comment openers inside literals are still accepted.
            assertTrue(new OrderBy("name /* c */", SortDirection.DESC).toString().endsWith("DESC"));
            assertTrue(new OrderBy("COALESCE(name, '/*')", SortDirection.DESC).toString().endsWith("DESC"));
            assertTrue(new OrderBy("name -- /*\n", SortDirection.DESC).toString().endsWith("DESC"));
        }

        @Test
        void testSortLineCommentsDoNotConsumeDirectionsOrLaterColumns() {
            final String propName = "firstName -- trailing comment";
            assertEquals(propName + "\n, lastName", AbstractCondition.createSortSpec(propName, "lastName"));
            assertEquals(propName + "\n DESC", AbstractCondition.createSortSpec(propName, SortDirection.DESC));
            assertEquals(propName + "\n DESC, lastName DESC", AbstractCondition.createSortSpec(List.of(propName, "lastName"), SortDirection.DESC));
            assertEquals(propName + "\n DESC", AbstractCondition.createSortSpec(java.util.Map.of(propName, SortDirection.DESC)));
            assertEquals("ORDER BY first_name DESC, last_name DESC",
                    new OrderBy(List.of(propName, "lastName"), SortDirection.DESC).toSql(NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class RenderingAndMetadata {
        @Test
        void testConstructor() {
            TestCondition condition = new TestCondition(Operator.EQUAL, "test");

            assertNotNull(condition);
            assertEquals(Operator.EQUAL, condition.operator());
            assertEquals("test", condition.value);
        }

        @Test
        void testConstructor_NullOperatorThrowsIllegalArgumentException() {
            // AbstractCondition(Operator) via ComposableCondition(Operator): a null operator is an
            // IllegalArgumentException (previously threw NullPointerException).
            assertThrows(IllegalArgumentException.class, () -> new TestCondition(null, "value"));
        }

        @Test
        void testCustomRendererLineCommentsDoNotConsumeWrapperParentheses() {
            final SqlExpression condition = new SqlExpression("active = 1") {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "active = 1 -- trailing comment";
                }
            };

            assertEquals("NOT (active = 1 -- trailing comment\n)", new Not(condition).toString());
            assertEquals("((active = 1 -- trailing comment\n) AND (id = 1))", new And(condition, new Equal("id", 1)).toString());
            assertEquals("score BETWEEN active = 1 -- trailing comment\n AND 10", new Between("score", condition, 10).toString());
        }

        @Test
        void testExpressionRenderingSurvivesMissingOptionalMethodDependency() throws Exception {
            final Class<?> type = defineWithoutOptionalDependency(OptionalDependencyPublicAnd.class);
            final Condition isolated = (Condition) type.getConstructor(Condition[].class).newInstance((Object) new Condition[] { Filters.eq("id", 7) });
            assertThrows(NoClassDefFoundError.class, () -> type.getMethod("toSql", NamingPolicy.class));
            assertEquals("flag = (((id = 7)))", SqlExpression.eq("flag", isolated));
        }

        @Test
        void testGetOperator() {
            AbstractCondition condition = new Equal("name", "John");
            assertEquals(Operator.EQUAL, condition.operator());

            AbstractCondition and = new And(new Equal("a", 1));
            assertEquals(Operator.AND, and.operator());
        }

        @Test
        void testJunctionConstructorRejectionOmitsEmptyOperator() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> Filters.and(Filters.eq("a", 1), Filters.subQuery("select 1")));
            assertTrue(e.getMessage().contains("SubQuery"), e.getMessage());
            assertFalse(e.getMessage().contains("operator ''"), e.getMessage());

            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> Filters.or(Filters.eq("a", 1), Filters.expr("WHERE b = 1")));
            assertTrue(e2.getMessage().contains("SqlExpression \"WHERE b = 1\""), e2.getMessage());

            final IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class, () -> Filters.eq("a", 1).and(Filters.subQuery("select 1")));
            assertFalse(e3.getMessage().contains("operator ''"), e3.getMessage());
        }

        @Test
        void testNullOperatorHandling() {
            // Test condition with null operator (through default constructor)
            AbstractCondition condition = new AbstractCondition() {
                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.empty();
                }

                @Override
                public String toSql(NamingPolicy namingPolicy) {
                    return "NULL_OP";
                }
            };

            assertNull(condition.operator());
        }

        @Test
        void testParametersSurviveSubclassWhoseMethodSignatureNamesAClassMissingAtRuntime() throws Exception {
            // the per-class hook memo reflects over the condition's class; a NoClassDefFoundError from a signature that
            // names an absent optional dependency must fall back to parameters() instead of breaking the enclosing call
            final Condition and = (Condition) defineWithoutOptionalDependency(OptionalDependencyAnd.class).getConstructor(Condition[].class)
                    .newInstance((Object) new Condition[] { Filters.eq("a", 1) });
            final Condition leaf = (Condition) defineWithoutOptionalDependency(OptionalDependencyEqual.class).getConstructor(String.class, Object.class)
                    .newInstance("a", 1);
            // A public signature breaks the very first lookup, getMethod("parameters"), not just the per-superclass hook search.
            final Class<?> publicIsolated = defineWithoutOptionalDependency(OptionalDependencyPublicAnd.class);
            assertThrows(NoClassDefFoundError.class, () -> publicIsolated.getMethod("parameters"));
            final Condition publicAnd = (Condition) publicIsolated.getConstructor(Condition[].class)
                    .newInstance((Object) new Condition[] { Filters.eq("a", 1) });

            for (final Condition condition : List.of(and, leaf, publicAnd)) {
                for (int i = 0; i < 2; i++) { // the fallback answer is cached: repeated calls keep working
                    assertEquals(List.of(1), condition.parameters());
                    assertEquals(List.of(1, 2), Filters.and(condition, Filters.eq("b", 2)).parameters());
                    assertEquals(List.of(0, 1), Filters.or(Filters.eq("z", 0), condition).parameters());
                    assertEquals(List.of(1), Filters.not(condition).parameters());
                    assertEquals(List.of(1, 2), Filters.where(Filters.and(Filters.not(condition), Filters.eq("b", 2))).parameters());
                    assertEquals(List.of(1), Criteria.builder().where(condition).build().parameters());
                    assertEquals(List.of(1, 3), Criteria.builder().where(Filters.or(condition, Filters.eq("c", 3))).build().parameters());
                }
            }
        }

        @Test
        void testProtectedHelpers_NullArgumentsThrowIllegalArgumentException() {
            // previously threw NullPointerException
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(null));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateScalarExpression(null, "values"));

            assertEquals("42", AbstractCondition.formatNumberLiteral(42));
        }

        @Test
        void testToString() {
            TestCondition condition = new TestCondition(Operator.IN, "list");

            String result = condition.toString();
            assertEquals("IN list", result);
        }

        @Test
        void testToString_DefaultNamingPolicy() {
            Equal condition = new Equal("userName", "John");
            String result = condition.toString();
            assertTrue(result.contains("userName"));
            assertTrue(result.contains("John"));
        }

        @Test
        void testToString_WithNamingPolicy() {
            Equal condition = new Equal("userName", "John");
            String result = condition.toSql(NamingPolicy.SNAKE_CASE);
            assertTrue(result.contains("user_name"));
            assertTrue(result.contains("John"));
        }

        @Test
        void testToString_WithNoChangePolicy() {
            Equal condition = new Equal("firstName", "Jane");
            String result = condition.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(result.contains("firstName"));
            assertTrue(result.contains("Jane"));
        }
    }

    @Nested
    class Snapshots {
        @Test
        void testArrayBindingsUseJavaDeepContentSemanticsAcrossComponentTypes() {
            final Object[] a = { new String[] { "x" }, new Object[0], new int[][] { { 1 }, { 2 } }, null, new double[] { Double.NaN } };
            final Object[] b = { new Object[] { "x" }, new Integer[0], new Object[] { new int[] { 1 }, new int[] { 2 } }, null, new double[] { Double.NaN } };
            assertEquals(Arrays.deepHashCode(a), ConditionValues.hash(a, 0, false));
            assertEquals(new Equal("x", a), new Equal("x", b));
            assertEquals(new Equal("x", a).hashCode(), new Equal("x", b).hashCode());
            b[1] = new Integer[] { 1 };
            assertFalse(new Equal("x", a).equals(new Equal("x", b)));
        }

        @Test
        void testArraySnapshotsRejectDirectAndIndirectCycles() {
            final Object[] direct = new Object[1];
            direct[0] = direct;
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotMutableValue(direct));

            final Object[] first = new Object[1];
            final Object[] second = { first };
            first[0] = second;
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotMutableValue(first));

            assertArrayEquals(new Object[] { "still usable" }, (Object[]) AbstractCondition.snapshotMutableValue(new Object[] { "still usable" }));
        }

        // Regression: Using.columnNames, AbstractBetween.minValue/maxValue, AbstractIn.values, AbstractInSubQuery.subQuery and
        // SubQuery.propNames/condition were not final, so a condition published through a data race could expose them unset
        // (Using.columnNames() returned an empty list while toSql() still rendered the columns). Conditions are immutable
        // and shared freely; the Java memory model guarantees safe publication only for final fields.
        @Test
        void testConditionStateFieldsAreFinalForSafePublication() {
            for (final Class<?> cls : List.of(AbstractCondition.class, AbstractBetween.class, AbstractIn.class, AbstractInSubQuery.class, Binary.class,
                    Cell.class, ComposableCell.class, Junction.class, Join.class, Limit.class, On.class, Using.class, SubQuery.class, SqlExpression.class,
                    Criteria.class, GroupBy.class, OrderBy.class)) {
                for (final java.lang.reflect.Field field : cls.getDeclaredFields()) {
                    final int modifiers = field.getModifiers();

                    if (!java.lang.reflect.Modifier.isStatic(modifiers) && !java.lang.reflect.Modifier.isTransient(modifiers)) {
                        assertTrue(java.lang.reflect.Modifier.isFinal(modifiers), cls.getSimpleName() + "." + field.getName());
                    }
                }
            }
        }

        @Test
        void testDateAndTimestampBindingsCompareSymmetrically() {
            final Date date = new Date(1_000L);
            final Timestamp timestamp = new Timestamp(date.getTime());

            for (final boolean array : new boolean[] { false, true }) {
                final List<Condition> dates = bindingPredicates(array ? new Date[] { date } : date);
                final List<Condition> timestamps = bindingPredicates(array ? new Timestamp[] { timestamp } : timestamp);

                for (int i = 0; i < dates.size(); i++) {
                    assertNotEquals(dates.get(i), timestamps.get(i));
                    assertNotEquals(timestamps.get(i), dates.get(i));
                }
            }

            final Equal first = new Equal("data", timestamp);
            final Equal copy = new Equal("data", new Timestamp(date.getTime()));
            assertEquals(first, copy);
            assertEquals(first.hashCode(), copy.hashCode());
            timestamp.setNanos(1);
            assertNotEquals(first, new Equal("data", timestamp));
        }

        @Test
        void testDeepArrayBindingsStayIsolatedAndComparableAcrossPredicates() {
            final int depth = 10_000;
            final byte[] leaf = { 1, 2 };
            Object[] first = { leaf, null };
            Object[] copy = { new byte[] { 1, 2 }, null };
            for (int i = 0; i < depth; i++) {
                first = new Object[] { first, i };
                copy = new Object[] { copy, i };
            }

            final List<Condition> predicates = bindingPredicates(first);
            final List<Condition> equivalent = bindingPredicates(copy);
            leaf[0] = 9;
            final List<Condition> different = bindingPredicates(first);

            for (int i = 0; i < predicates.size(); i++) {
                final Condition predicate = predicates.get(i);
                final int hash = predicate.hashCode();
                Object[] binding = (Object[]) predicate.parameters().get(0);
                for (int level = depth; level > 0; level--) {
                    binding = (Object[]) binding[0];
                }
                assertArrayEquals(new byte[] { 1, 2 }, (byte[]) binding[0]);
                ((byte[]) binding[0])[0] = 3;
                assertEquals(equivalent.get(i), predicate);
                assertEquals(hash, equivalent.get(i).hashCode());
                assertEquals(hash, predicate.hashCode());
                assertFalse(predicate.equals(different.get(i)));
            }
        }

        @Test
        void testDeepArrayCycleIsReportedAsAnInvalidValue() {
            final Object[] root = new Object[1];
            Object[] tail = root;
            for (int i = 0; i < 10_000; i++) {
                final Object[] next = new Object[1];
                tail[0] = next;
                tail = next;
            }
            tail[0] = root;
            assertThrows(IllegalArgumentException.class, () -> new Equal("data", root));
        }

        @Test
        void testPrimitiveArraySnapshotsKeepTheirTypeAndStorageIsolated() {
            for (final Object value : List.of(new boolean[] { true, false }, new byte[] { 1, 2 }, new short[] { 1, 2 }, new char[] { 'a', 'b' },
                    new int[] { 1, 2 }, new long[] { 1, 2 }, new float[] { 1, 2 }, new double[] { 1, 2 })) {
                final Object copy = AbstractCondition.snapshotMutableValue(value);
                assertNotSame(value, copy);
                assertEquals(value.getClass(), copy.getClass());
                assertEquals(Array.get(value, 0), Array.get(copy, 0));
                assertEquals(Array.get(value, 1), Array.get(copy, 1));

                final Object firstValue = Array.get(value, 0);
                Array.set(copy, 0, Array.get(copy, 1));
                assertEquals(Array.get(value, 1), Array.get(copy, 0));
                assertEquals(firstValue, Array.get(value, 0));
                assertEquals(2, Array.getLength(value));
            }
        }

        @Test
        void testReferenceArraySnapshotsCopyMutableLeavesAndPreserveRepeatedReferences() {
            final Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            calendar.setTimeInMillis(1_000L);
            final Date date = new Date(2_000L);
            final Object[] shared = { new byte[] { 1, 2 }, date, calendar, null };
            final Object[][] input = { shared, shared };

            final Object[][] copy = (Object[][]) AbstractCondition.snapshotMutableValue(input);
            assertNotSame(input, copy);
            assertNotSame(shared, copy[0]);
            // A repeated (shared) sub-array is copied once, so the snapshot mirrors the input's aliasing and
            // stays linear in size for DAG-shaped input.
            assertSame(copy[0], copy[1]);
            assertEquals(input.getClass(), copy.getClass());
            assertNull(copy[0][3]);

            ((byte[]) copy[0][0])[0] = 9;
            ((Date) copy[0][1]).setTime(9_000L);
            ((Calendar) copy[0][2]).setTimeInMillis(9_000L);

            // The caller's arrays and mutable leaves are never shared with the snapshot.
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) shared[0]);
            assertEquals(2_000L, ((Date) shared[1]).getTime());
            assertEquals(1_000L, ((Calendar) shared[2]).getTimeInMillis());
        }

        @Test
        void testScalarSnapshotsRetainTheirIdentity() {
            assertNull(AbstractCondition.snapshotMutableValue(null));

            for (final Object value : List.of("literal", 42, Boolean.TRUE, new Object())) {
                assertSame(value, AbstractCondition.snapshotMutableValue(value));
            }
        }

        @Test
        void testSortCollectionReadsNamesInIteratorOrderWhenSizeIsStale() {
            final List<String> names = List.of("id -- tie breaker", "name");
            final Collection<String> growing = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return names.iterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertEquals("id -- tie breaker\n", AbstractCondition.createSortSpec(List.of(names.getFirst())));
            assertEquals("id -- tie breaker\n, name", AbstractCondition.createSortSpec(growing));
        }

        @Test
        void testSortCollectionRejectsAnEmptySnapshot() {
            final Collection<String> propNames = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return List.<String> of().iterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertEquals("propNames must not be empty",
                    assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(propNames)).getMessage());

            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(propNames, SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(propNames, SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(propNames, SortDirection.ASC));

            // Property-name / empty-snapshot validation still precedes direction == null.
            final IllegalArgumentException blankFirst = assertThrows(IllegalArgumentException.class,
                    () -> AbstractCondition.createSortSpec(Arrays.asList("   "), null));
            assertTrue(blankFirst.getMessage().contains("Property name"), blankFirst.getMessage());

            final IllegalArgumentException emptyFirst = assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(propNames, null));
            assertFalse(emptyFirst.getMessage().contains("direction"), emptyFirst.getMessage());

            // Regression: direction == null was reported right after the FIRST name, hiding an invalid later name.
            for (final List<String> names : Arrays.asList(Arrays.asList("a", " "), Arrays.asList("a", null), Arrays.asList("a", "b", "-- c"))) {
                final IllegalArgumentException laterNameFirst = assertThrows(IllegalArgumentException.class,
                        () -> AbstractCondition.createSortSpec(names, null));
                assertFalse(laterNameFirst.getMessage().contains("direction"), laterNameFirst.getMessage());
                assertThrows(IllegalArgumentException.class, () -> new OrderBy(names, null));
            }

            final IllegalArgumentException directionLast = assertThrows(IllegalArgumentException.class,
                    () -> AbstractCondition.createSortSpec(Arrays.asList("a", "b"), null));
            assertEquals("direction must not be null", directionLast.getMessage());
            assertEquals("a ASC, b ASC", AbstractCondition.createSortSpec(Arrays.asList("a", "b"), SortDirection.ASC));
        }

        @Test
        void testSortMapReadsOnlyTheFirstEntryViewWhenSizeIsInherited() {
            final class LiveSortMap extends AbstractMap<String, SortDirection> {
                private int reads;

                @Override
                public Set<Entry<String, SortDirection>> entrySet() {
                    return Set.of(Map.entry("column" + ++reads, SortDirection.ASC));
                }
            }

            assertEquals("ORDER BY column1 ASC", Filters.orderBy(new LiveSortMap()).toString());
            assertEquals("GROUP BY column1 ASC", Filters.groupBy(new LiveSortMap()).toString());
            assertEquals(" GROUP BY column1 ASC ORDER BY column1 ASC",
                    Criteria.builder().groupBy(new LiveSortMap()).orderBy(new LiveSortMap()).build().toString());
        }

        @Test
        void testSortMapRejectsAnEmptySnapshot() {
            final Map<String, SortDirection> orders = new AbstractMap<>() {
                @Override
                public Set<Entry<String, SortDirection>> entrySet() {
                    return Collections.emptySet();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(orders));
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(orders));
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(orders));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(orders));

            // The reported problem is the empty snapshot itself (an earlier release surfaced a misleading
            // 'Condition SqlExpression "" cannot be nested inside a clause' from rendering the empty spec).
            assertEquals("orders must not be empty", assertThrows(IllegalArgumentException.class, () -> new OrderBy(orders)).getMessage());
            assertEquals("orders must not be empty", assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(orders)).getMessage());
        }

        @Test
        void testSortCollectionEmptySnapshotMessageNamesTheArgument() {
            final Collection<String> propNames = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return List.<String> of().iterator();
                }

                @Override
                public int size() {
                    return 2;
                }
            };

            assertEquals("propNames must not be empty",
                    assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(propNames)).getMessage());

            assertEquals("propNames must not be empty",
                    assertThrows(IllegalArgumentException.class, () -> new OrderBy(propNames, SortDirection.DESC)).getMessage());
            assertEquals("propNames must not be empty",
                    assertThrows(IllegalArgumentException.class, () -> new GroupBy(propNames, SortDirection.ASC)).getMessage());
        }

        private static List<Condition> bindingPredicates(final Object value) {
            final List<?> values = List.of(value);
            return List.of(new Equal("data", value), new Between("data", value, 7), new In("data", values), new Binary("data", Operator.NOT_IN, values),
                    new In(List.of("data", "id"), List.of(List.of(value, 7))), new SubQuery("SELECT ?", values),
                    Dsl.PSC.select("id").from("items").where(new Equal("data", value)).toSubQuery());
        }

        @Test
        void testSharedAndDistinctArrayOperandsHaveTheSameValueSemantics() {
            final int[] leaf = new int[100];
            final Object[] shared = { leaf, new Object[] { leaf } };
            final Object[] distinct = { leaf.clone(), new Object[] { leaf.clone() } };
            assertTrue(ConditionValues.copyArray(shared).shared());
            assertFalse(ConditionValues.copyArray(distinct).shared());
            final List<Condition> a = bindingPredicates(shared);
            final List<Condition> b = bindingPredicates(distinct);
            assertEquals(a, b);
            assertEquals(b, a);
            assertEquals(a.hashCode(), b.hashCode());

            // Either bound or row can contain sharing. Copying the next operand must
            // preserve the result of the earlier one in both orders.
            final List<Condition> mixed = List.of(new Between("x", shared, distinct), new In("x", List.of(distinct, shared)),
                    new In(List.of("x", "y"), List.of(List.of(shared, distinct))), new SubQuery("SELECT ?, ?", List.of(distinct, shared)));
            final List<Condition> separate = List.of(new Between("x", distinct, distinct), new In("x", List.of(distinct, distinct)),
                    new In(List.of("x", "y"), List.of(List.of(distinct, distinct))), new SubQuery("SELECT ?, ?", List.of(distinct, distinct)));
            assertEquals(mixed, separate);
            assertEquals(separate, mixed);
            assertEquals(mixed.hashCode(), separate.hashCode());
        }

        @Test
        void testSnapshotMutableValueHandlesFinalComponentAndNestedArrays() {
            // Final non-Date/Calendar component types (String[], Integer[]) are shallow-cloned into an isolated array.
            final String[] strings = { "a", "b" };
            final String[] stringCopy = (String[]) AbstractCondition.snapshotMutableValue(strings);
            assertNotSame(strings, stringCopy);
            assertEquals(String[].class, stringCopy.getClass());
            assertArrayEquals(strings, stringCopy);
            stringCopy[0] = "changed";
            assertEquals("a", strings[0]);

            // Empty reference arrays are cloned and keep their runtime component type.
            final Date[] emptyDates = new Date[0];
            final Date[] emptyDatesCopy = (Date[]) AbstractCondition.snapshotMutableValue(emptyDates);
            assertNotSame(emptyDates, emptyDatesCopy);
            assertEquals(Date[].class, emptyDatesCopy.getClass());

            // Nested primitive arrays (int[][]) have a final array component type and must still be deep-copied.
            final int[][] matrix = { { 1, 2 }, { 3, 4 } };
            final int[][] matrixCopy = (int[][]) AbstractCondition.snapshotMutableValue(matrix);
            assertNotSame(matrix, matrixCopy);
            assertNotSame(matrix[0], matrixCopy[0]);
            matrixCopy[0][0] = 99;
            assertEquals(1, matrix[0][0]);

            // A final Date subclass array must still clone each Date element rather than taking the shallow-clone fast path.
            final FinalDate[] finalDates = { new FinalDate(1_000L) };
            final FinalDate[] finalDatesCopy = (FinalDate[]) AbstractCondition.snapshotMutableValue(finalDates);
            assertNotSame(finalDates, finalDatesCopy);
            assertNotSame(finalDates[0], finalDatesCopy[0]);
            finalDatesCopy[0].setTime(9_000L);
            assertEquals(1_000L, finalDates[0].getTime());
        }

        @Test
        void testSortCollectionRendersTheValidatedSnapshot() {
            for (final boolean grouping : new boolean[] { false, true }) {
                final Collection<String> propNames = new AbstractCollection<>() {
                    private int traversal;

                    @Override
                    public Iterator<String> iterator() {
                        return (traversal++ == 0 ? List.of("firstName", "lastName") : List.of(" ")).iterator();
                    }

                    @Override
                    public int size() {
                        return 2;
                    }
                };

                final Condition condition = grouping ? new GroupBy(propNames, SortDirection.DESC) : new OrderBy(propNames, SortDirection.DESC);
                assertEquals((grouping ? "GROUP BY" : "ORDER BY") + " first_name DESC, last_name DESC", condition.toSql(NamingPolicy.SNAKE_CASE));
            }
        }
    }

    @Nested
    class SubqueryOperands {
        @Test
        void testClauseAliasesRemainPredicatesInStructuredSubqueries() {
            // Misclassifying an enum alias here omits WHERE entirely from the structured SELECT.
            for (final String prefix : Arrays.asList("/* ORDER BY id */ ", "-- ORDER BY id\n")) {
                for (final String column : Arrays.asList("order_by", "union_all", "left_join")) {
                    final String predicate = prefix + column + " = 1";
                    final SubQuery subQuery = new SubQuery("accounts", "id", Filters.expr(predicate));
                    assertTrue(subQuery.condition() instanceof Where, predicate);
                    assertEquals("SELECT id FROM accounts WHERE " + column + " = 1", subQuery.toString().replaceAll("\\s+", " ").trim());
                }
            }

            // Actual clause keywords still bypass WHERE, even when separated by a comment.
            final String clauseSql = "/* order_by = 1 */ ORDER /* gap */ BY id";
            final SqlExpression clause = Filters.expr(clauseSql);
            final SubQuery subQuery = new SubQuery("accounts", "id", clause);
            assertSame(clause, subQuery.condition());
            assertEquals("SELECT id FROM accounts ORDER BY id", subQuery.toString().replaceAll("\\s+", " ").trim());
        }

        // Regression: the projection arity check counted selected properties, not columns, so a property holding a
        // comma-separated list ("id, name") was accepted as a scalar operand and rejected as a matching two-column tuple.
        @Test
        void testCommaSeparatedSelectItemCountsEachTopLevelColumn() {
            final SubQuery twoColumns = new SubQuery("t", List.of("id, name"), null);
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", twoColumns));
            assertThrows(IllegalArgumentException.class, () -> new Any(twoColumns));
            assertDoesNotThrow(() -> new InSubQuery(List.of("a", "b"), twoColumns));
            assertDoesNotThrow(() -> new NotInSubQuery(List.of("a", "b"), twoColumns));
            assertEquals("SELECT x FROM u WHERE (a, b) IN (SELECT id, name FROM t)",
                    Dsl.PSC.select("x").from("u").where(Filters.in(List.of("a", "b"), twoColumns)).build().query());

            // Commas inside parentheses, quotes, brackets and comments do not add columns.
            for (final String item : List.of("COUNT(a, b)", "'a,b'", "\"a,b\"", "[a,b]", "ARRAY[1, 2]", "id -- x, y", "COALESCE(a, b) AS c")) {
                final SubQuery oneColumn = new SubQuery("t", List.of(item), null);
                assertDoesNotThrow(() -> new Equal("x", oneColumn), item);
                assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("a", "b"), oneColumn), item);
            }

            // A list the tokenizer may misread (a dollar-quoted string) has an unknown width and is left to the database.
            assertDoesNotThrow(() -> new Equal("x", new SubQuery("t", List.of("$$a, b$$"), null)));
        }

        // The wildcard arity decision ignores comments, but SqlBuilder still rejects a comment token in a select item when the
        // query is built. A #temp qualifier is a hash comment there too, except under a SQL Server dialect, which renders it.
        @Test
        void testCommentedWildcardProjectionsAreRejectedWhenBuilt() {
            final Dsl sqlServer = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("Microsoft SQL Server")).build());

            for (final String projection : List.of("users /* table */ . *", "* /* all columns */", "users.* -- all columns", "\"some table\" . /* columns */ *",
                    "/* columns */ *")) {
                final InSubQuery in = new InSubQuery(List.of("id", "name"), new SubQuery("users", List.of(projection), new Equal("active", true)));

                assertThrows(IllegalArgumentException.class, () -> Dsl.PSC.select("id").from("accounts").where(in).build(), projection);
                assertThrows(IllegalArgumentException.class, () -> sqlServer.select("id").from("accounts").where(in).build(), projection);
            }

            for (final String projection : List.of("#users.*", "#users. *")) {
                final InSubQuery in = new InSubQuery(List.of("id", "name"), new SubQuery("users", List.of(projection), new Equal("active", true)));

                assertThrows(IllegalArgumentException.class, () -> Dsl.PSC.select("id").from("accounts").where(in).build(), projection);
                assertEquals("SELECT id FROM accounts WHERE (id, name) IN (SELECT " + projection + " FROM users WHERE active = ?)",
                        sqlServer.select("id").from("accounts").where(in).build().query());
            }

            final InSubQuery spaced = new InSubQuery(List.of("id", "name"), new SubQuery("users", List.of("users.\n\t*"), new Equal("active", true)));
            assertEquals("SELECT id FROM accounts WHERE (id, name) IN (SELECT users. * FROM users WHERE active = ?)",
                    Dsl.PSC.select("id").from("accounts").where(spaced).build().query());
        }

        // Regression: every token ending in '.' was read as a wildcard qualifier, so the decimal point of the numeric literal
        // in "1. * 2" made the multiplication look like a wildcard and disabled tuple arity validation.
        @Test
        void testDecimalPointBeforeMultiplicationIsNotAWildcardQualifier() {
            for (final String projection : List.of("1. * 2", "1.*2", "10. * price")) {
                final SubQuery subQuery = new SubQuery("t", List.of(projection), null);

                assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("a", "b"), subQuery), projection);
                assertDoesNotThrow(() -> new Equal("a", subQuery), projection);
            }

            // Qualified wildcards are unaffected.
            for (final String projection : List.of("t.*", "t. *", "t1.*", "\"t\".*", "[t].*")) {
                final SubQuery subQuery = new SubQuery("t", List.of(projection), null);

                assertDoesNotThrow(() -> new InSubQuery(List.of("a", "b"), subQuery), projection);
            }
        }

        @Test
        void testMultiColumnSubqueriesRemainValidForTupleMembershipAndExistence() {
            final SubQuery multiColumn = new SubQuery("accounts", Arrays.asList("id", "tenantId"), new Equal("active", true));
            final InSubQuery in = new InSubQuery(Arrays.asList("accountId", "tenantId"), multiColumn);
            final NotInSubQuery notIn = new NotInSubQuery(Arrays.asList("accountId", "tenantId"), multiColumn);
            final Exists exists = new Exists(multiColumn);
            final NotExists notExists = new NotExists(multiColumn);

            assertEquals("(accountId, tenantId) IN (SELECT id, tenantId FROM accounts WHERE active = true)", in.toString());
            assertEquals("(accountId, tenantId) NOT IN (SELECT id, tenantId FROM accounts WHERE active = true)", notIn.toString());
            assertEquals("EXISTS (SELECT id, tenantId FROM accounts WHERE active = true)", exists.toString());
            assertEquals("NOT EXISTS (SELECT id, tenantId FROM accounts WHERE active = true)", notExists.toString());

            for (final Condition condition : Arrays.asList(in, notIn, exists, notExists)) {
                assertEquals(Arrays.asList(true), condition.parameters());
            }

            assertThrows(IllegalArgumentException.class, () -> new InSubQuery("accountId", multiColumn));
            assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery("accountId", multiColumn));
        }

        @Test
        void testMultiplicationByAnExcludeColumnHasKnownArity() {
            for (final String projection : List.of("amount * exclude", "amount * EXCLUDE AS total", "amount * exclude + tax", "amount * exclude, tax")) {
                final SubQuery twoColumns = new SubQuery("sales", List.of(projection, "id"), null);
                assertThrows(IllegalArgumentException.class, () -> new Equal("amount", twoColumns), projection);
                assertThrows(IllegalArgumentException.class, () -> new All(twoColumns), projection);
            }
            final SubQuery oneColumn = new SubQuery("sales", List.of("amount * exclude"), null);
            assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("amount", "id"), oneColumn));
            for (final String projection : List.of("TOP 10 * EXCLUDE id", "TOP 10 * EXCLUDE (id)", "TOP 10 * EXCEPT (id)")) {
                final SubQuery wildcard = new SubQuery("sales", List.of(projection), null);
                assertDoesNotThrow(() -> new InSubQuery(List.of("amount", "id"), wildcard), projection);
            }
        }

        // Same wildcard detection for scalar and quantified (ALL/ANY/SOME) operands.
        @Test
        void testScalarAndQuantifiedOperandsLeaveCommentedWildcardArityToTheDatabase() {
            final SubQuery unknownArity = new SubQuery("users", List.of("id", "users. /* columns */ *"), null);

            assertSame(unknownArity, assertDoesNotThrow(() -> new Equal("id", unknownArity)).propValue());
            assertSame(unknownArity, assertDoesNotThrow(() -> new All(unknownArity)).subQuery());
            assertSame(unknownArity, assertDoesNotThrow(() -> new Any(unknownArity)).subQuery());
            assertSame(unknownArity, assertDoesNotThrow(() -> new Some(unknownArity)).subQuery());
        }

        @Test
        void testScalarSubqueryOperandsAcceptSingleColumnsAndRetainBindings() {
            final SubQuery singleColumn = new SubQuery("accounts", "id", new Equal("active", true));
            assertEquals("accountId = (SELECT id FROM accounts WHERE active = true)", new Equal("accountId", singleColumn).toString());
            assertEquals(Arrays.asList(true, 10), new Between("accountId", singleColumn, 10).parameters());
            assertEquals(Arrays.asList(1, true), new NotBetween("accountId", 1, singleColumn).parameters());
            assertEquals(Arrays.asList(true), new In("accountId", Arrays.asList(singleColumn)).parameters());
            assertEquals(Arrays.asList(1, true), new NotIn("accountId", Arrays.asList(1, singleColumn)).parameters());
            assertEquals(Arrays.asList(true, 2), new In(Arrays.asList("accountId", "tenantId"), Arrays.asList(Arrays.asList(singleColumn, 2))).parameters());
            assertEquals(Arrays.asList(1, true), new NotIn(Arrays.asList("accountId", "tenantId"), Arrays.asList(Arrays.asList(1, singleColumn))).parameters());
        }

        @Test
        void testScalarSubqueryOperandsLeaveRawWildcardAndBuilderProjectionArityUnchecked() {
            // Builder snapshots retain SQL and bindings, but expose no projection metadata to this validator.
            final SubQuery builderSnapshot = Dsl.PSC.select("id", "tenantId").from("accounts").where(new Equal("active", true)).toSubQuery();
            assertNull(builderSnapshot.selectPropNames());

            // Raw text is not parsed for column count, and a wildcard can expand beyond its list entry.
            for (final SubQuery unknownArity : Arrays.asList(new SubQuery("SELECT id, tenantId FROM accounts WHERE active = ?", Arrays.asList(true)),
                    new SubQuery("accounts", "*", new Equal("active", true)), new SubQuery("accounts a", Arrays.asList("id", "a.*"), new Equal("active", true)),
                    builderSnapshot)) {
                assertSame(unknownArity, new Equal("accountId", unknownArity).propValue());
                assertSame(unknownArity, new Binary("accountId", Operator.IN, unknownArity).propValue());
                assertSame(unknownArity, new Binary("accountId", Operator.NOT_IN, unknownArity).propValue());
                assertSame(unknownArity, new Between("accountId", unknownArity, 10).minValue());
                assertSame(unknownArity, new NotBetween("accountId", 1, unknownArity).maxValue());
                assertSame(unknownArity, new In("accountId", Arrays.asList(unknownArity)).values().get(0));
                assertSame(unknownArity, new NotIn("accountId", Arrays.asList(unknownArity)).values().get(0));
                assertEquals(Arrays.asList(true), new Equal("accountId", unknownArity).parameters());
            }
        }

        @Test
        void testScalarSubqueryOperandsRejectKnownMultiColumnProjections() {
            final SubQuery multiColumn = new SubQuery("accounts", Arrays.asList("id", "tenantId"), null);

            for (final Operator operator : Arrays.asList(Operator.EQUAL, Operator.NOT_EQUAL, Operator.NOT_EQUAL_ANSI, Operator.GREATER_THAN,
                    Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN, Operator.LESS_THAN_OR_EQUAL, Operator.LIKE, Operator.NOT_LIKE)) {
                assertThrows(IllegalArgumentException.class, () -> new Binary("accountId", operator, multiColumn), operator.toString());
            }

            assertThrows(IllegalArgumentException.class, () -> new Equal("accountId", multiColumn));
            assertThrows(IllegalArgumentException.class, () -> new GreaterThan("accountId", multiColumn));

            for (final Operator operator : Arrays.asList(Operator.IN, Operator.NOT_IN)) {
                assertThrows(IllegalArgumentException.class, () -> new Binary("accountId", operator, multiColumn), operator.toString());
                assertThrows(IllegalArgumentException.class, () -> new Binary("accountId", operator, Arrays.asList(1, multiColumn)), operator.toString());
                assertThrows(IllegalArgumentException.class, () -> new Binary("accountId", operator, new Object[] { 1, multiColumn }), operator.toString());
            }

            assertThrows(IllegalArgumentException.class, () -> new Between("accountId", multiColumn, 10));
            assertThrows(IllegalArgumentException.class, () -> new Between("accountId", 1, multiColumn));
            assertThrows(IllegalArgumentException.class, () -> new NotBetween("accountId", multiColumn, 10));
            assertThrows(IllegalArgumentException.class, () -> new NotBetween("accountId", 1, multiColumn));
            assertThrows(IllegalArgumentException.class, () -> new In("accountId", Arrays.asList(1, multiColumn)));
            assertThrows(IllegalArgumentException.class, () -> new NotIn("accountId", Arrays.asList(1, multiColumn)));
            assertThrows(IllegalArgumentException.class, () -> new In(Arrays.asList("accountId", "tenantId"), Arrays.asList(Arrays.asList(multiColumn, 2))));
            assertThrows(IllegalArgumentException.class, () -> new NotIn(Arrays.asList("accountId", "tenantId"), Arrays.asList(Arrays.asList(1, multiColumn))));
        }

        @Test
        void testStandaloneSubQueryIsRejectedButExistsPredicateIsAllowed() {
            SubQuery subQuery = new SubQuery("SELECT id FROM users");
            Equal predicate = Filters.eq("active", true);

            assertThrows(IllegalArgumentException.class, () -> predicate.and(subQuery));
            assertThrows(IllegalArgumentException.class, () -> new Where(subQuery));
            assertThrows(IllegalArgumentException.class, () -> new On(subQuery));

            Exists exists = new Exists(subQuery);
            assertDoesNotThrow(() -> predicate.and(exists));
            assertDoesNotThrow(() -> new Where(exists));
            assertDoesNotThrow(() -> new On(exists));
            assertDoesNotThrow(() -> new Union(subQuery));
        }

        // Controls: a '*' in a literal, quoted identifier, expression or comment does not disable arity validation.
        @Test
        void testStarsInsideLiteralsIdentifiersAndExpressionsDoNotDisableArityValidation() {
            for (final String projection : List.of("COUNT(*) /* rows */", "'users.*'", "\"users.*\"", "users.id * 2 /* product */", "id /* users.* */",
                    "id -- ignored.*", "id # ignored.*")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), null);

                assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("id", "name"), subQuery), projection);
                assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery(List.of("id", "name"), subQuery), projection);
                assertDoesNotThrow(() -> new Equal("id", subQuery), projection);

                final SubQuery twoColumns = new SubQuery("users", List.of(projection, "id"), null);
                assertThrows(IllegalArgumentException.class, () -> new Equal("id", twoColumns), projection);
                assertThrows(IllegalArgumentException.class, () -> new Any(twoColumns), projection);
            }
        }

        // Regression: a '*' after a select modifier other than DISTINCT/ALL ("DISTINCTROW *", "DISTINCT ON (id) *", "TOP 10 *")
        // was counted as one known column, so tuple IN/NOT IN rejected these valid wildcard projections.
        @Test
        void testTupleMembershipAcceptsWildcardAfterAnySelectModifier() {
            for (final String projection : List.of("DISTINCTROW *", "distinctrow\t*", "DISTINCTROW users.*", "DISTINCT ON (id) *", "distinct on (a, b) *",
                    "DISTINCT ON (id) * EXCEPT (c)", "TOP 10 *", "TOP (10) *", "SQL_CALC_FOUND_ROWS *")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), new Equal("active", true));

                assertSame(subQuery, assertDoesNotThrow(() -> new InSubQuery(List.of("id", "name"), subQuery), projection).subQuery());
                assertSame(subQuery, assertDoesNotThrow(() -> new NotInSubQuery(List.of("id", "name"), subQuery), projection).subQuery());
            }

            // A '*' with a right operand is still a multiplication of known width.
            for (final String projection : List.of("TOP 10 price * 2", "DISTINCT ON (id) price * qty", "DISTINCTROW price * 2")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), null);

                assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("id", "name"), subQuery), projection);
            }
        }

        // Regression: arity validation recognized only "*" and a trailing ".*", so a wildcard split by whitespace or comments
        // ("users. *") failed tuple IN validation, while a comment ending in ".*" ("id -- x.*") disabled the check.
        @Test
        void testTupleMembershipAcceptsWildcardProjectionsWithWhitespaceAndComments() {
            for (final String projection : List.of("users. *", "users /* table */ . *", "* /* all columns */", "users.* -- all columns",
                    "\"some table\" . /* columns */ *", "users.\n\t*", "/* columns */ *", "#users.*", "#users. *", "##users . *")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), new Equal("active", true));

                assertSame(subQuery, assertDoesNotThrow(() -> new InSubQuery(List.of("id", "name"), subQuery), projection).subQuery());
                assertSame(subQuery, assertDoesNotThrow(() -> new NotInSubQuery(List.of("id", "name"), subQuery), projection).subQuery());
            }
        }

        // Regression: a wildcard after a set quantifier or followed by a column modifier ("DISTINCT *", "* EXCEPT (c)") was
        // counted as one known column, so tuple IN rejected it while "DISTINCT users.*" was accepted.
        @Test
        void testTupleMembershipAcceptsModifiedWildcardProjections() {
            for (final String projection : List.of("DISTINCT *", "distinct\t*", "ALL *", "DISTINCT users.*", "* EXCEPT (c)", "* EXCLUDE (c)",
                    "users.* EXCLUDE (c)", "* REPLACE (a + 1 AS a)", "[users].* EXCEPT (c)", "a, *")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), new Equal("active", true));

                assertSame(subQuery, assertDoesNotThrow(() -> new InSubQuery(List.of("id", "name"), subQuery), projection).subQuery());
                assertSame(subQuery, assertDoesNotThrow(() -> new NotInSubQuery(List.of("id", "name"), subQuery), projection).subQuery());
            }

            for (final String projection : List.of("DISTINCT COUNT(*)", "COUNT(*) EXCEPT", "price * 2", "DISTINCT price * qty")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), null);

                assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("id", "name"), subQuery), projection);
            }

            assertEquals("(a, b) IN (SELECT DISTINCT * FROM t WHERE z = 1)",
                    new InSubQuery(List.of("a", "b"), Filters.subQuery("t", List.of("DISTINCT *"), Filters.eq("z", 1))).toString());
        }

        // Regression: "price * REPLACE(name, 'a', 'b')" multiplies by the string function, but was read as the
        // "* REPLACE (expr AS col)" wildcard modifier, which skipped the projection-width check.
        @Test
        void testMultiplicationByReplaceFunctionIsNoWildcard() {
            final SubQuery oneColumn = new SubQuery("users", List.of("price * REPLACE(name, 'a', 'b')"), null);
            assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("a", "b"), oneColumn));

            final SubQuery twoColumns = new SubQuery("users", Arrays.asList("price * REPLACE(name, 'a', 'b')", "id"), null);
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", twoColumns));

            final SubQuery bareIdentifier = new SubQuery("users", List.of("price * replace + tax"), null);
            assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("a", "b"), bareIdentifier));

            // The modifier form keeps its unknown width.
            for (final String projection : List.of("* REPLACE (a + 1 AS a)", "t.* REPLACE (lower(n) AS n, x AS y)")) {
                final SubQuery subQuery = new SubQuery("users", List.of(projection), null);
                assertDoesNotThrow(() -> new InSubQuery(List.of("a", "b"), subQuery), projection);
            }
        }

        @Test
        void testReplaceModifierRequiresATopLevelAliasInItsList() throws Exception {
            final var scan = AbstractCondition.class.getDeclaredMethod("isReplaceColumnModifierList", List.class, int.class);
            scan.setAccessible(true);
            assertEquals(true, scan.invoke(null, List.of("(", "LOWER", "(", "name", ")", " ", "AS", " ", "label", ")"), 0));
            assertEquals(false, scan.invoke(null, List.of("+", "tax"), 0));
            assertEquals(false, scan.invoke(null, List.of("(", "CAST", "(", "id", "AS", "TEXT", ")", ")"), 0));
            assertEquals(false, scan.invoke(null, List.of("(", "tax"), 0));
        }

        // A whitespace-separated wildcard renders through the builder with its parameters.
        @Test
        void testWildcardMembershipRetainsParametersWhenRenderedThroughTheBuilder() {
            final SubQuery subQuery = new SubQuery("users", List.of("users. *"), new Equal("active", true));
            final InSubQuery in = assertDoesNotThrow(() -> new InSubQuery(List.of("id", "name"), subQuery));
            final NotInSubQuery notIn = assertDoesNotThrow(() -> new NotInSubQuery(List.of("id", "name"), subQuery));

            assertEquals(List.of(true), in.parameters());
            assertEquals(List.of(true), notIn.parameters());

            final var inSql = Dsl.PSC.select("id").from("accounts").where(in).build();
            final var notInSql = Dsl.PSC.select("id").from("accounts").where(notIn).build();

            assertEquals("SELECT id FROM accounts WHERE (id, name) IN (SELECT users. * FROM users WHERE active = ?)", inSql.query());
            assertEquals("SELECT id FROM accounts WHERE (id, name) NOT IN (SELECT users. * FROM users WHERE active = ?)", notInSql.query());
            assertEquals(List.of(true), inSql.parameters());
            assertEquals(List.of(true), notInSql.parameters());
        }
    }

    @Nested
    class ValueRendering {
        @Test
        void testCustomNumberMustRenderAsNumericLiteral() {
            assertEquals("amount = 1.25e+2", new Equal("amount", customNumber("1.25e+2")).toString());

            final Number unsafe = customNumber("0); DROP TABLE users; --");
            assertThrows(IllegalArgumentException.class, () -> new Equal("amount", unsafe).toString());
        }

        @Test
        void testDateFamilyValuesRenderAsLocalWallClockTextInConditions() {
            // Covers full Timestamp precision, IN/BETWEEN value lists of date-family values, and a Calendar rendered at its
            // instant in the JVM time zone (as it is bound), including a wall-clock time inside a JVM-zone DST gap.
            assertEquals("ts = '2020-01-02 03:04:05.123456789'", Filters.eq("ts", java.sql.Timestamp.valueOf("2020-01-02 03:04:05.123456789")).toString());
            assertEquals("d IN ('2020-01-02', '2020-01-03')",
                    Filters.in("d", Arrays.asList(java.sql.Date.valueOf("2020-01-02"), java.sql.Date.valueOf("2020-01-03"))).toString());
            assertEquals("d BETWEEN '2020-01-02' AND '2020-01-03'",
                    Filters.between("d", java.sql.Date.valueOf("2020-01-02"), java.sql.Date.valueOf("2020-01-03")).toString());
            assertEquals("d NOT BETWEEN '2020-01-02 03:04:05.0' AND '2020-01-03 00:00:00.0'",
                    Filters.notBetween("d", java.sql.Timestamp.valueOf("2020-01-02 03:04:05"), java.sql.Timestamp.valueOf("2020-01-03 00:00:00")).toString());

            final java.util.TimeZone defaultZone = java.util.TimeZone.getDefault();

            try {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));

                final java.util.Calendar tokyo = new java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
                tokyo.clear();
                tokyo.set(2020, java.util.Calendar.JANUARY, 2, 3, 4, 5);
                assertEquals("c = '2020-01-01 18:04:05.0'", Filters.eq("c", tokyo).toString());
                assertEquals("c IN ('2020-01-01 18:04:05.0')", Filters.in("c", Arrays.asList(tokyo)).toString());

                // 2020-03-08 02:30 is in New York's spring-forward gap; rendering the instant (12:30 the day before in New York)
                // avoids the one-hour shift the old wall-clock round trip produced ('2020-03-08 03:30:00.0').
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"));
                final java.util.Calendar gap = new java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
                gap.clear();
                gap.set(2020, java.util.Calendar.MARCH, 8, 2, 30, 0);
                assertEquals("c = '2020-03-07 12:30:00.0'", Filters.eq("c", gap).toString());
            } finally {
                java.util.TimeZone.setDefault(defaultZone);
            }
        }

        @Test
        void testFormatNumberLiteral_JdkIntegralTypesRenderToStringUnchangedAndSubclassesStillValidated() {
            // exact JDK integral types take the regex-free fast path and must render exactly their toString()
            assertEquals("42", AbstractCondition.formatNumberLiteral(42));
            assertEquals("-42", AbstractCondition.formatNumberLiteral(-42));
            assertEquals("7", AbstractCondition.formatNumberLiteral(7L));
            assertEquals("-9223372036854775808", AbstractCondition.formatNumberLiteral(Long.MIN_VALUE));
            assertEquals("-128", AbstractCondition.formatNumberLiteral((byte) -128));
            assertEquals("32767", AbstractCondition.formatNumberLiteral((short) 32767));
            assertEquals("123456789012345678901234567890", AbstractCondition.formatNumberLiteral(new BigInteger("123456789012345678901234567890")));
            assertEquals("-123456789012345678901234567890", AbstractCondition.formatNumberLiteral(new BigInteger("-123456789012345678901234567890")));
            assertEquals("3", AbstractCondition.formatNumberLiteral(new AtomicInteger(3)));
            assertEquals("-5", AbstractCondition.formatNumberLiteral(new AtomicLong(-5)));

            // floating / decimal types still go through the literal pattern
            assertEquals("1.5", AbstractCondition.formatNumberLiteral(1.5));
            assertEquals("-2.25", AbstractCondition.formatNumberLiteral(-2.25f));
            assertEquals("1E+3", AbstractCondition.formatNumberLiteral(new BigDecimal("1E+3")));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(Double.NaN));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(Float.POSITIVE_INFINITY));

            // a custom Number whose toString() is not a numeric literal is still rejected
            final Number smuggler = new Number() {
                private static final long serialVersionUID = 1L;

                @Override
                public int intValue() {
                    return 1;
                }

                @Override
                public long longValue() {
                    return 1;
                }

                @Override
                public float floatValue() {
                    return 1;
                }

                @Override
                public double doubleValue() {
                    return 1;
                }

                @Override
                public String toString() {
                    return "abc";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(smuggler));

            // a SUBCLASS of a fast-path type is not exempt: the exact-class check must not match it
            final BigInteger bigSmuggler = new BigInteger("1") {
                private static final long serialVersionUID = 1L;

                @Override
                public String toString() {
                    return "1; DROP TABLE t";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(bigSmuggler));

            final AtomicLong atomicSmuggler = new AtomicLong(1) {
                private static final long serialVersionUID = 1L;

                @Override
                public String toString() {
                    return "1 OR 1=1";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(atomicSmuggler));

            final BigDecimal bigDecimalSmuggler = new BigDecimal("1.5") {
                private static final long serialVersionUID = 1L;

                @Override
                public String toString() {
                    return "1.5 OR 1=1";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatNumberLiteral(bigDecimalSmuggler));

            // rendering through a real condition is unchanged
            assertEquals("id IN (1, 2, 10)", Filters.in("id", 1, 2L, BigInteger.TEN).toString());
            assertEquals("id = -3", Filters.eq("id", new AtomicLong(-3)).toString());
        }

        @Test
        void testFormatParameter_CharacterIsQuoted() {
            // BUG: Previously a Character was rendered via Character.toString(),
            // producing an unquoted bare letter. Worse, a single-quote character would
            // produce a bare "'" that breaks the surrounding SQL.
            String resultLetter = AbstractCondition.formatParameter('X', NamingPolicy.NO_CHANGE);
            assertEquals("'X'", resultLetter);

            String resultQuote = AbstractCondition.formatParameter('\'', NamingPolicy.NO_CHANGE);
            assertNotNull(resultQuote);
            assertTrue(resultQuote.startsWith("'") && resultQuote.endsWith("'"));
            // The escaped quote inside must be present so the literal stays balanced.
            assertTrue(resultQuote.contains("\\'") || resultQuote.contains("''"), "Embedded single-quote must be escaped, got: " + resultQuote);
        }

        // ---------------------------------------------------------------------
        // Third-pass review: SQL-escaping / injection-vector regression tests.
        // ---------------------------------------------------------------------

        @Test
        void testFormatParameter_DateProducesQuotedISOLiteral() {
            // BUG: Previously java.util.Date fell through to Date.toString(),
            // emitting an unquoted "Mon Jan 01 ... 1970" sequence that is not valid SQL.
            // After the fix, Date is rendered via N.stringOf and wrapped in single quotes.
            String result = AbstractCondition.formatParameter(new java.util.Date(0L), NamingPolicy.NO_CHANGE);
            assertNotNull(result);
            assertTrue(result.startsWith("'") && result.endsWith("'"), "Date literal must be single-quoted, got: " + result);
            assertFalse(result.contains("PST") || result.contains("PDT") || result.contains("UTC ") || result.contains("GMT "),
                    "Date literal must not use Java's Date.toString() form, got: " + result);
        }

        @Test
        void testFormatParameter_LocalDateTimeProducesQuotedLiteral() {
            java.time.LocalDateTime ldt = java.time.LocalDateTime.of(2024, 1, 2, 3, 4, 5);
            String result = AbstractCondition.formatParameter(ldt, NamingPolicy.NO_CHANGE);
            assertNotNull(result);
            assertTrue(result.startsWith("'") && result.endsWith("'"), "LocalDateTime literal must be single-quoted, got: " + result);
            assertTrue(result.contains("2024"), "LocalDateTime literal must include the date, got: " + result);
        }

        @Test
        void testFormatParameter_NaNAndInfinityRejected() {
            // BUG: Previously NaN / Infinity were emitted as bare "NaN" / "Infinity",
            // which most SQL dialects reject. Callers must use IsNaN / IsInfinite instead.
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatParameter(Double.NaN, NamingPolicy.NO_CHANGE));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatParameter(Double.POSITIVE_INFINITY, NamingPolicy.NO_CHANGE));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatParameter(Double.NEGATIVE_INFINITY, NamingPolicy.NO_CHANGE));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatParameter(Float.NaN, NamingPolicy.NO_CHANGE));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.formatParameter(Float.POSITIVE_INFINITY, NamingPolicy.NO_CHANGE));
        }

        @Test
        void testFormatParameter_NumberStillUnchanged() {
            // Regression guard: ordinary numeric values must keep their bare numeric form.
            assertEquals("123", AbstractCondition.formatParameter(123, NamingPolicy.NO_CHANGE));
            assertEquals("123.45", AbstractCondition.formatParameter(123.45, NamingPolicy.NO_CHANGE));
            assertEquals("true", AbstractCondition.formatParameter(Boolean.TRUE, NamingPolicy.NO_CHANGE));
        }

        @Test
        void testFormatParameter_TrailingBackslashIsPreserved() {
            // SQL-standard literals do not assign escape semantics to backslash. A renderer for a
            // non-standard backslash mode must be dialect-aware rather than changing the value here.
            String backslashAtEnd = "x" + (char) 92;
            String result = AbstractCondition.formatParameter(backslashAtEnd, NamingPolicy.NO_CHANGE);
            assertEquals("'x\\'", result);
        }

        @Test
        void testParameter2String_Null() {
            Equal condition = new Equal("name", null);
            List<Object> params = condition.parameters();
            assertEquals(0, params.size());
        }

        @Test
        void testParameter2String_PreservesDoubleQuotesAndBackslashes() {
            assertEquals("'a\"b\\c'", AbstractCondition.formatParameter("a\"b\\c", NamingPolicy.NO_CHANGE));
            assertEquals("'x'' OR 1=1 --'", AbstractCondition.formatParameter("x' OR 1=1 --", NamingPolicy.NO_CHANGE));
        }

        @Test
        void testParameter2String_StringUsesSqlStandardQuoteDoubling() {
            Equal condition = new Equal("name", "O'Brien");
            String str = condition.toSql(NamingPolicy.NO_CHANGE);
            assertEquals("name = 'O''Brien'", str);
        }

        @Test
        void testParameter2String_WithCondition() {
            Equal innerCondition = new Equal("id", 100);
            String str = AbstractCondition.formatParameter(innerCondition, NamingPolicy.NO_CHANGE);
            assertEquals("id = 100", str);
        }

        @Test
        void testParameter2String_WithIsNull() {
            Equal condition = new Equal("field", IsNull.NULL);
            String str = condition.toSql(NamingPolicy.NO_CHANGE);
            assertNotNull(str);
            assertTrue(str.contains("NULL"));
        }

        @Test
        void testParameter2String_WithSubQueryAddsParentheses() {
            SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
            Equal outerCondition = new Equal("userId", subQuery);
            String str = outerCondition.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(str.contains("= (SELECT id FROM users)"));
        }

        @Test
        void testParameter2StringWithCondition() {
            Equal eq = Filters.eq("name", "John");
            String result = AbstractCondition.formatParameter(eq, NamingPolicy.NO_CHANGE);
            assertEquals("name = 'John'", result);
        }

        @Test
        void testParameter2StringWithConditionAndNamingPolicy() {
            Equal eq = Filters.eq("firstName", "John");
            String result = AbstractCondition.formatParameter(eq, NamingPolicy.SNAKE_CASE);
            assertEquals("first_name = 'John'", result);
        }

        @Test
        void testParameter2StringWithNull() {
            String result = AbstractCondition.formatParameter(null, NamingPolicy.NO_CHANGE);
            assertNull(result);
        }

        @Test
        void testParameter2StringWithNumber() {
            String result = AbstractCondition.formatParameter(123, NamingPolicy.NO_CHANGE);
            assertEquals("123", result);
        }

        @Test
        void testParameter2StringWithString() {
            String result = AbstractCondition.formatParameter("test", NamingPolicy.NO_CHANGE);
            assertEquals("'test'", result);
        }
    }

    @Nested
    class ConditionTraversal {
        @Test
        void testClauseClassificationHandlesIncompleteAndAmbiguousPredicates() {
            assertFalse(AbstractCondition.isClause((Condition) null));
            assertFalse(AbstractCondition.isOnOrUsing((Condition) null));
            assertTrue(AbstractCondition.isEmptyLiteral(null));
            assertTrue(AbstractCondition.isEmptyLiteral(""));
            assertFalse(AbstractCondition.isOnOrUsing(new SqlExpression("")));
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(new SqlExpression("MINUS ((SELECT 1)")));
            assertFalse(AbstractCondition.isClause(new SqlExpression("LEFT OUTER")));
            for (final String expression : List.of("offset", "offset ~", "offset NOT = 1", "offset NOT ~ 'x'", "offset SIMILAR'x'", "offset REGEXP",
                    "offset REGEXP = 1", "offset NOT NOT IN (1)", "offset NOT'x'")) {
                assertTrue(AbstractCondition.isClause(new SqlExpression(expression)), expression);
            }
            assertFalse(AbstractCondition.isClause(new SqlExpression("offset ~'x'")));
            assertEquals("", AbstractCondition.escapeStringLiteral(null));
            assertEquals("", AbstractCondition.escapeStringLiteral(""));
        }

        @Test
        void testContainsNonPredicateComponentDescendsThroughCustomCells() {
            final Cell predicate = new Cell(Operator.NOT, Filters.eq("active", true)) {
            };
            final Cell connector = new Cell(Operator.NOT, new On("a.id", "b.id")) {
            };
            assertFalse(AbstractCondition.containsNonPredicateComponent(predicate));
            assertTrue(AbstractCondition.containsNonPredicateComponent(connector));
        }

        @Test
        void testContainsNonPredicateComponentFindsConnectorsInWrappersAndJunctions() {
            final Condition predicate = Filters.eq("active", true);
            final On on = new On("a.id", "b.id");
            final Using using = new Using("id");
            assertFalse(AbstractCondition.containsNonPredicateComponent(predicate));
            assertFalse(AbstractCondition.containsNonPredicateComponent(new And(predicate, Filters.eq("id", 1))));
            assertTrue(AbstractCondition.containsNonPredicateComponent(on));
            assertTrue(AbstractCondition.containsNonPredicateComponent(using));
            assertTrue(AbstractCondition.containsNonPredicateComponent(new Cell(Operator.NOT, on) {
            }));
            assertTrue(AbstractCondition.containsNonPredicateComponent(new ComposableCell(Operator.NOT, using) {
            }));

            // Exercise traversal on an internally assembled tree, before public predicate validation rejects connectors.
            final Junction nested = new Junction(Operator.AND, Arrays.asList(predicate, new Cell(Operator.NOT, using) {
            }), true);
            assertTrue(AbstractCondition.containsNonPredicateComponent(nested));
        }

        @Test
        void testDefaultParameterCollectorAppendsCustomConditionBindings() {
            final List<Object> parameters = new ArrayList<>(List.of("existing"));
            new TestCondition(Operator.EQUAL, "bound").appendParametersTo(parameters);
            assertEquals(List.of("existing", "bound"), parameters);
        }

        @Test
        void testSnapshotPredicateChecksSharedXorBranchesOncePerTraversal() {
            ComposableCondition predicate = new And(SqlExpression.of("enabled = 1"));
            for (int i = 0; i < 12; i++) {
                predicate = predicate.xor(Filters.eq("flag", i));
            }

            // A dialect still needs to check the expression even when ordinary validation is cached.
            final AtomicInteger checks = new AtomicInteger();
            final Condition tree = predicate;
            assertSame(tree, AbstractCondition.snapshotPredicate(tree, "WHERE", literal -> {
                checks.incrementAndGet();
                return literal;
            }));
            assertEquals(1, checks.get());
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(tree, "WHERE", literal -> "WHERE " + literal));
        }
    }

    @Nested
    class Validation {
        @Test
        void testCapacityFallsBackForEmptyAndOverflowingEstimates() {
            assertEquals(64, AbstractCondition.safeCapacity(0, 16, 64));
            assertEquals(64, AbstractCondition.safeCapacity(Integer.MAX_VALUE, 16, 64));
            assertEquals(48, AbstractCondition.safeCapacity(3, 16, 64));
        }

        @Test
        void testIndexedListElementValidatorAgreesWithTheSingleOperandValidator() {
            // the list/row validators skip non-Condition elements without building their name[index]; that is
            // only sound while every rejection of the single-operand validator is Condition-only, so a future
            // non-Condition check (e.g. NaN) must show up here as a disagreement
            final SubQuery subQuery = new SubQuery("users", List.of("id"), null);
            final List<Object> samples = Arrays.asList(null, 1, Double.NaN, Double.POSITIVE_INFINITY, Float.NaN, "s", "", new Object[] { 1 }, new int[] { 1 },
                    List.of(1), Collections.emptyList(), java.util.Optional.of(1), new Date(), Calendar.getInstance(), Operator.IN, Filters.eq("a", 1),
                    new And(), Filters.not(Filters.eq("a", 1)), new SqlExpression("x + 1"), new SqlExpression(" "), new SqlExpression("/* c */"), subQuery,
                    new SubQuery("users", List.of("id", "name"), null), Filters.any(subQuery));
            int rejected = 0;

            for (final Object sample : samples) {
                final String single = rejectionMessage(() -> AbstractCondition.validateNonQuantifiedValueOperand(sample, "x[0]"));
                final String indexed = rejectionMessage(() -> AbstractCondition.validateNonQuantifiedValueOperand(sample, "x", 0));
                final String rowSingle = rejectionMessage(() -> AbstractCondition.validateNonQuantifiedValueOperand(sample, "x[0][0]"));
                final String row = rejectionMessage(() -> AbstractCondition.validateNonQuantifiedValueOperand(sample, "x", 0, 0));

                assertEquals(single, indexed, String.valueOf(sample));
                assertEquals(rowSingle, row, String.valueOf(sample));
                rejected += single == null ? 0 : 1;
            }

            assertEquals(7, rejected); // eq, empty And, Not, blank / comment-only expressions, 2-column subquery, ANY
        }

        @Test
        void testNullSortEntriesAreRejectedBeforeDereference() {
            final Map<String, SortDirection> orders = new AbstractMap<>() {
                @Override
                public Set<Entry<String, SortDirection>> entrySet() {
                    return Collections.singleton(null);
                }
            };

            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.createSortSpec(orders));
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(orders));
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(orders));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy(orders));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(orders));
        }

        @Test
        void testSubqueryArityHelperRejectsNullAsAnArgumentError() {
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateSubQuerySelectArity(1, null));
            AbstractCondition.validateSubQuerySelectArity(1, new SubQuery("SELECT id FROM users"));
            AbstractCondition.validateSubQuerySelectArity(1, new SubQuery("users", List.of("id"), null));
        }

        private String rejectionMessage(final Runnable validation) {
            try {
                validation.run();
                return null;
            } catch (final IllegalArgumentException e) {
                return e.getMessage();
            }
        }
    }

    @Nested
    class UncoveredPaths {
        @Test
        void testCheckPropNameRejectsControlUnicodeSpaceAndComments() {
            for (final String invalid : List.of("\u00A0", "\u0000", "\u3000", "/* comment */", "-- comment", "# comment", "id /* unclosed",
                    "a /* outer */ /* open")) {
                assertThrows(IllegalArgumentException.class, () -> AbstractCondition.checkPropName(invalid), invalid);
                assertThrows(IllegalArgumentException.class, () -> new Equal(invalid, 1), invalid);
            }

            assertDoesNotThrow(() -> AbstractCondition.checkPropName("#temp"));
            assertDoesNotThrow(() -> AbstractCondition.checkPropName("##global_temp"));
            assertDoesNotThrow(() -> AbstractCondition.checkPropName("id /* closed */"));
        }

        @Test
        void testClauseClassificationNormalizesOnlyUnquotedUnicodeSpaces() {
            assertTrue(AbstractCondition.isClause(Filters.expr("ORDER BY\u3000note")));
            assertFalse(AbstractCondition.isClause(Filters.expr("ORDER")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset > 'a''b\\'c\u3000d'")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset > [a]]b\u3000c]")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset > $tag$a\u3000b$tag$")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset > $tag$a\u3000b")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset > $amount\u3000")));

            assertTrue(AbstractCondition.containsNonPredicateComponent(Filters.expr("ON\u3000left_id = right_id")));
            assertFalse(AbstractCondition.containsNonPredicateComponent(Filters.expr("id\u3000= 1")));
        }

        @Test
        void testEmptyLiteralAndClauseClassifiersHandleUnicodeSpacesAndComments() {
            assertTrue(AbstractCondition.isEmptyLiteral("-- Keep comments\n/* c */"));
            assertTrue(AbstractCondition.isEmptyLiteral("/* c */\u3000"));
            assertTrue(AbstractCondition.isEmptyLiteral("\u00A0"));
            assertTrue(AbstractCondition.isEmptyLiteral("#\u00A0"));
            assertFalse(AbstractCondition.isEmptyLiteral("\u00A0#temp"));
            assertTrue(AbstractCondition.isEmptyLiteral("-- Keep comments\n/* first */ /* second */"));
            assertFalse(AbstractCondition.isEmptyLiteral("-- Keep comments\n/* first */ /* second */ x = 1"));
            assertFalse(AbstractCondition.isEmptyLiteral("-- Keep comments\n/* c */ x = 1"));

            assertTrue(AbstractCondition.isClause(Filters.expr("ORDER\u3000BY id")));
            assertTrue(AbstractCondition.isClause(Filters.expr("WHERE\u00A01 = 1")));
            assertFalse(AbstractCondition.isClause(Filters.expr("offset\u3000> 5")));

            assertTrue(AbstractCondition.isOnOrUsing(Filters.expr("ON\u3000a = b")));
            assertTrue(AbstractCondition.isOnOrUsing(Filters.expr("USING\u00A0(id)")));
            assertFalse(AbstractCondition.isOnOrUsing(Filters.expr("us\u0131ng (id)")));
            assertFalse(AbstractCondition.isOnOrUsing(Filters.expr("US\u0130NG (id)")));
        }

        @Test
        void testGluedTildeAfterANonReservedKeywordIsNotAPredicateOperator() {
            assertTrue(AbstractCondition.isClause(Filters.expr("offset ~flags")));
        }

        @Test
        void testProjectionWidthAndQuantifiedOperandValidationEdgeCases() {
            // Commas inside MyBatis #{...} markers do not split projection columns.
            assertDoesNotThrow(() -> AbstractCondition.validateSubQuerySelectArity(1, new SubQuery("t", List.of("#{val, jdbcType=INTEGER}"), null)));
            assertThrows(IllegalArgumentException.class,
                    () -> AbstractCondition.validateSubQuerySelectArity(2, new SubQuery("t", List.of("#{val, jdbcType=INTEGER}"), null)));

            // Backslash-preceded quotes have dialect-dependent boundaries and defer arity checks (-1).
            assertDoesNotThrow(() -> AbstractCondition.validateSubQuerySelectArity(1, new SubQuery("t", List.of("'a\\' , b'"), null)));
            assertDoesNotThrow(() -> AbstractCondition.validateSubQuerySelectArity(2, new SubQuery("t", List.of("'a\\' , b'"), null)));

            final SubQuery oneCol = new SubQuery("SELECT 1");
            final IllegalArgumentException indexedArg = assertThrows(IllegalArgumentException.class,
                    () -> AbstractCondition.validateNonQuantifiedValueOperand(new Any(oneCol), "myArg", 2));
            assertTrue(indexedArg.getMessage().startsWith("myArg[2]"), indexedArg.getMessage());
        }

        @Test
        void testClauseLikeNamesInCaseAndSimilarToAreOperands() {
            for (final String text : List.of("offset + CASE WHEN rows > 0 THEN 1 ELSE 0 END", "limit + CASE WHEN flag THEN offset ELSE 0 END",
                    "offset + CASE rows WHEN 1 THEN 1 ELSE 0 END", "offset + CASE WHEN flag THEN 0 ELSE rows END",
                    "limit + case when flag then case offset when 1 then 2 else offset end else 0 end", "offset + 1 SIMILAR TO rows",
                    "limit + 1 similar to offset")) {
                final SqlExpression value = Filters.expr(text);
                assertEquals("x = " + text, SqlExpression.equal("x", value), text);
                assertEquals("x = " + text, Filters.eq("x", value).toString(), text);
                assertEquals("ORDER BY " + text, new OrderBy(value).toString(), text);
                assertEquals("GROUP BY " + text, new GroupBy(value).toString(), text);
            }
            final SqlExpression commented = Filters.expr("limit + 1 similar to /* pattern */ offset");
            assertEquals("x = limit + 1 similar to /* pattern */ offset", SqlExpression.equal("x", commented));
            assertEquals("x = limit + 1 similar to offset", Filters.eq("x", commented).toString());

            for (final String clause : List.of("OFFSET +1 ROWS", "OFFSET + CASE WHEN flag THEN 1 ELSE 2 END ROWS",
                    "LIMIT + CASE WHEN flag THEN 1 ELSE 2 END OFFSET 3")) {
                final SqlExpression value = Filters.expr(clause);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("x", value), clause);
                assertThrows(IllegalArgumentException.class, () -> new OrderBy(value), clause);
            }
        }

        @Test
        void testScalarExpressionsPreserveIdentifiersAndNonScalarClauseTails() {
            for (final String name : List.of("order", "offset", "limit", "CURRENT_TIMESTAMP", "offset + 1", "offset::int", "t.offset", "COALESCE(x, 0)",
                    "LEFT(firstName, 1)", "MINUS(a, b)", "MINUS (a, b)", "MINUS((SELECT 1), b)", "limit - (n + 1)", "offset + (rows + 1)", "offset + 1 & rows",
                    "limit(a, b) || offset", "CURRENT_TIMESTAMP(3)", "offset MOD 2", "offset DIV 2", "offset #>> '{x}'", "offset @> '[1]'",
                    "offset + 1 * limit", "offset + 1 * (SELECT 1 FROM t LIMIT 2)", "minus AND enabled", "minus OR enabled", "minus ISNULL", "minus NOTNULL",
                    "offset + 1 AND rows", "offset + 1 OR limit > 0", "limit + 1 OR offset > 0", "limit(a, b) AND offset > 0", "offset + 1 DIV rows",
                    "offset + 1 MOD rows", "offset + 1 BETWEEN rows AND limit", "MINUS((SELECT 1) + 2, b)", "MINUS((SELECT 1) + f(a, b), c)",
                    "MINUS(((SELECT 1) + 2), b)", "\"WHERE\"", "[ORDER BY]", "`ON`", "'WHERE id = 1'")) {
                final SqlExpression value = SqlExpression.of(name);
                assertEquals("x = " + name, new Equal("x", value).toString(), name);
                assertEquals("x = " + name, SqlExpression.equal("x", value), name);
                assertEquals("SELECT " + name, new SubQuery("SELECT ?", List.of(value)).rawSql(), name);
            }

            assertEquals("flag = offset ? 'key'", SqlExpression.equal("flag", SqlExpression.of("offset ? 'key'")));
            for (final String key : List.of("tag_key", "lower(tag_key)", "$tag$key$tag$", "'key'", "('k' || id)", ":key", "?", "first", "last", "next",
                    "rows")) {
                final SqlExpression value = Filters.expr("minus ? " + key);
                assertEquals("flag = minus ? " + key, SqlExpression.equal("flag", value));
                assertEquals("flag = minus ? " + key, Filters.eq("flag", value).toString());
            }
            final SqlExpression tail = SqlExpression.of("ORDER BY id");
            assertEquals("SELECT x FROM t ORDER BY id", new SubQuery("t", "x", tail).toString());
            assertEquals("ORDER BY id", tail.toString());
        }

        @Test
        void testScalarExpressionsRejectClausesAndInvalidOperators() {
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateScalarExpression(null, "value"));
            for (final String text : List.of("WHERE active = 1", "/* note */ ORDER BY id", "GROUP\u00A0BY id", "ON t.id = u.id", "USING (id)", "LIMIT 3",
                    "LIMIT'3'", "OFFSET\"amount\"", "LIMIT :count", "OFFSET ? ROWS", "LIMIT ?", "OFFSET ? ROW", "LIMIT ? OFFSET ?", "OFFSET (5) ROWS",
                    "OFFSET (? + 1) ROWS FETCH NEXT 5 ROWS ONLY", "offset -3 row", "LIMIT -1 OFFSET 3", "LIMIT (5) OFFSET 1", "OFFSET (5) LIMIT 10",
                    "OFFSET +5 LIMIT 10", "OFFSET ? LIMIT 10", "LIMIT (5) FOR UPDATE", "LIMIT (? + 1) FOR /* lock */ UPDATE", "OFFSET (5) FOR SHARE",
                    "LIMIT -1 FOR NO KEY UPDATE", "OFFSET (5) FOR KEY SHARE", "LIMIT -1, 5", "OFFSET +5 ROWS", "OFFSET +@count ROWS",
                    "EXCEPT (SELECT id FROM archive)", "EXCEPT (SELECT\"id\" FROM archive)", "INTERSECT (/* inner */ SELECT id FROM t)",
                    "INTERSECT (VALUES (1), (2))", "MINUS ((SELECT 1))")) {
                final SqlExpression value = SqlExpression.of(text);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("x", value), text);
                assertThrows(IllegalArgumentException.class, () -> new Equal("x", value), text);
                assertThrows(IllegalArgumentException.class, () -> new Between("x", 1, value), text);
                assertThrows(IllegalArgumentException.class, () -> new In("x", List.of(1, value)), text);
                assertThrows(IllegalArgumentException.class, () -> new NotIn(List.of("x", "y"), List.of(List.of(1, value))), text);
                assertThrows(IllegalArgumentException.class, () -> new Binary("x", Operator.NOT_IN, new Object[] { value }), text);
                assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT ?", List.of(value)), text);
            }

            for (final Operator op : Arrays.asList(null, Operator.WHERE, Operator.ON, Operator.ANY)) {
                final SqlExpression value = new SqlExpression("x") {
                    @Override
                    public Operator operator() {
                        return op;
                    }
                };
                assertThrows(IllegalArgumentException.class, () -> new Equal("x", value));
                assertThrows(IllegalArgumentException.class, () -> new Is("x", value));
                assertThrows(IllegalArgumentException.class, () -> new Where(value));
            }
        }

        @Test
        void testSnapshotMutableValueRejectsDirectAndIndirectObjectArrayCycles() {
            final Object[] direct = new Object[1];
            direct[0] = direct;
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotMutableValue(direct));

            final Object[] left = new Object[1];
            final Object[] right = new Object[1];
            left[0] = right;
            right[0] = left;
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotMutableValue(left));
        }
    }

    /** Stands in for an optional dependency; the child class loader below hides it, as if its jar were absent. */
    public static final class OptionalDependency {
    }

    /** An {@code And} subclass with a never-called method whose signature names {@link OptionalDependency}. */
    public static class OptionalDependencyAnd extends And {
        private static final long serialVersionUID = 1L;

        public OptionalDependencyAnd(final Condition... conditions) {
            super(conditions);
        }

        @SuppressWarnings("unused")
        private void integrate(final OptionalDependency dependency) {
            // never called: only its signature matters
        }
    }

    /** An {@code Equal} (leaf) subclass with a never-called method whose signature names {@link OptionalDependency}. */
    public static class OptionalDependencyEqual extends Equal {
        private static final long serialVersionUID = 1L;

        public OptionalDependencyEqual(final String propName, final Object propValue) {
            super(propName, propValue);
        }

        @SuppressWarnings("unused")
        private void integrate(final OptionalDependency dependency) {
            // never called: only its signature matters
        }
    }

    /**
     * An {@code And} subclass with a never-called <b>public</b> method whose signature names {@link OptionalDependency}:
     * unlike the private ones above, it makes {@code getMethod("parameters")} itself fail, before any per-superclass lookup.
     */
    public static class OptionalDependencyPublicAnd extends And {
        private static final long serialVersionUID = 1L;

        public OptionalDependencyPublicAnd(final Condition... conditions) {
            super(conditions);
        }

        public void integrate(final OptionalDependency dependency) {
            // never called: only its signature matters
        }
    }

    /**
     * Defines {@code subject} afresh in a child class loader that cannot load {@link OptionalDependency}, so the
     * class itself links and runs (lazy linking) but reflecting over its declared methods fails.
     */
    private static Class<?> defineWithoutOptionalDependency(final Class<?> subject) throws Exception {
        final String subjectName = subject.getName();
        final String hiddenName = OptionalDependency.class.getName();
        final byte[] bytes;

        try (java.io.InputStream in = subject.getResourceAsStream(subjectName.substring(subjectName.lastIndexOf('.') + 1) + ".class")) {
            assertNotNull(in, subjectName);
            bytes = in.readAllBytes();
        }

        final ClassLoader loader = new ClassLoader(AbstractConditionTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.equals(hiddenName)) {
                    throw new ClassNotFoundException(name);
                }

                if (name.equals(subjectName)) {
                    synchronized (getClassLoadingLock(name)) {
                        final Class<?> loaded = findLoadedClass(name);
                        return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
                    }
                }

                return super.loadClass(name, resolve);
            }
        };

        final Class<?> isolated = loader.loadClass(subjectName);
        assertNotSame(subject, isolated);
        // precondition: reflection resolves every declared method signature and fails on the hidden type
        assertThrows(NoClassDefFoundError.class, isolated::getDeclaredMethods);
        return isolated;
    }

    private static Number customNumber(final String literal) {
        return new Number() {
            @Override
            public int intValue() {
                return 0;
            }

            @Override
            public long longValue() {
                return 0;
            }

            @Override
            public float floatValue() {
                return 0;
            }

            @Override
            public double doubleValue() {
                return 0;
            }

            @Override
            public String toString() {
                return literal;
            }
        };
    }

    private static final class FinalDate extends Date {
        private static final long serialVersionUID = 1L;

        FinalDate(final long time) {
            super(time);
        }
    }

    // Create a concrete implementation for testing
    private static class TestCondition extends ComposableCondition {
        private String value;

        public TestCondition(Operator operator, String value) {
            super(operator);
            this.value = value;
        }

        @Override
        public ImmutableList<Object> parameters() {
            return value == null ? ImmutableList.empty() : ImmutableList.of(value);
        }

        @Override
        public String toSql(NamingPolicy namingPolicy) {
            return operator().toString() + " " + value;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof TestCondition)) {
                return false;
            }
            TestCondition other = (TestCondition) obj;
            return Objects.equals(operator, other.operator) && Objects.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Objects.hash(operator, value);
        }
    }

    @Test
    void testControlWhitespaceDoesNotBypassClauseOrConnectorDetection() {
        for (final char ctrl : new char[] { '\u000B', '\u001C', '\u001D', '\u001E', '\u001F' }) {
            assertThrows(IllegalArgumentException.class, () -> new Where(SqlExpression.of(ctrl + "WHERE id = 1")));
            assertThrows(IllegalArgumentException.class, () -> new Where(SqlExpression.of(ctrl + "ON a.id = b.id")));
            assertThrows(IllegalArgumentException.class, () -> new Where(SqlExpression.of(ctrl + "USING (id)")));
            assertThrows(IllegalArgumentException.class, () -> new On(SqlExpression.of(ctrl + "ORDER BY id")));
        }
    }

    @Test
    void testSqlExpressionSubclassOverridingOperatorDoesNotBypassPredicateChecks() {
        final SqlExpression disguisedWhere = new SqlExpression("id = 1") {
            @Override
            public Operator operator() {
                return Operator.WHERE;
            }
        };
        final SqlExpression disguisedOn = new SqlExpression("a.id = b.id") {
            @Override
            public Operator operator() {
                return Operator.ON;
            }
        };
        assertTrue(AbstractCondition.isClause(disguisedWhere));
        assertTrue(AbstractCondition.isOnOrUsing(disguisedOn));
        assertThrows(IllegalArgumentException.class, () -> new Where(disguisedWhere));
        assertThrows(IllegalArgumentException.class, () -> new On(disguisedOn));
    }

    @Test
    void testUnmatchedClosingParenthesisDoesNotUnderflowProjectionDepth() {
        final SubQuery twoCols = new SubQuery("t", "a), b", null);
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", twoCols));
        // An unmatched ')' must not underflow depth below 0 and hide a trailing top-level wildcard '*'.
        final SubQuery wildcardAfterExtraClose = new SubQuery("t", "a), *", null);
        assertDoesNotThrow(() -> new Equal("id", wildcardAfterExtraClose));
    }

    @Test
    void testNullArgumentNameInIndexedOperandValidation() {
        final IllegalArgumentException nullArgName = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.validateNonQuantifiedValueOperand(NamedProperty.of("x"), null, 0));
        assertTrue(nullArgName.getMessage().contains("values[0]"), nullArgName.getMessage());
    }

    @Test
    void testContainsWildcardTokenAndScanProjectionItemsClampDepthUnderflow() throws Exception {
        // Single item without commas bypasses projection splitting so containsWildcardToken inspects the unmatched ')'.
        final SubQuery qualifiedWildcardAfterClose = new SubQuery("t", List.of("a) t.*"), null);
        assertSame(qualifiedWildcardAfterClose, assertDoesNotThrow(() -> new InSubQuery(List.of("c1", "c2"), qualifiedWildcardAfterClose)).subQuery());
        assertSame(qualifiedWildcardAfterClose, assertDoesNotThrow(() -> new NotInSubQuery(List.of("c1", "c2"), qualifiedWildcardAfterClose)).subQuery());

        // Two-element projection where the first item contains an unmatched ')' before a qualified wildcard:
        // if depth underflowed below 0, containsWildcardToken would return false and Equal (arity 1) would reject arity 2.
        final SubQuery multiItemWildcardAfterClose = new SubQuery("t", List.of("a) t.*", "b"), null);
        assertSame(multiItemWildcardAfterClose, assertDoesNotThrow(() -> new Equal("id", multiItemWildcardAfterClose)).propValue());
        assertSame(multiItemWildcardAfterClose, assertDoesNotThrow(() -> new InSubQuery(List.of("c1", "c2", "c3"), multiItemWildcardAfterClose)).subQuery());

        // Bare '*' with no right operand after an unmatched ')' is also recognized as a top-level wildcard.
        final SubQuery bareWildcardAfterClose = new SubQuery("t", List.of("a) *"), null);
        assertSame(bareWildcardAfterClose, assertDoesNotThrow(() -> new InSubQuery(List.of("c1", "c2"), bareWildcardAfterClose)).subQuery());

        // Clamping at 0 also prevents a stray ')' from making a subsequent parenthesized '(t.*)' appear at depth 0.
        final SubQuery parenthesizedWildcardAfterClose = new SubQuery("t", List.of("a) (t.*)"), null);
        assertDoesNotThrow(() -> new Equal("id", parenthesizedWildcardAfterClose));
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("c1", "c2"), parenthesizedWildcardAfterClose));

        final var containsWildcard = AbstractCondition.class.getDeclaredMethod("containsWildcardToken", String.class);
        containsWildcard.setAccessible(true);
        assertEquals(true, containsWildcard.invoke(null, "a) t.*"));
        assertEquals(true, containsWildcard.invoke(null, "a) *"));
        assertEquals(false, containsWildcard.invoke(null, "a) (t.*)"));
        assertEquals(false, containsWildcard.invoke(null, "a) COUNT(*)"));

        // scanProjectionItems clamps depth at 0 both for top-level commas after ')' and parenthesized commas after ')'.
        final List<String> splitTopLevel = new ArrayList<>();
        assertEquals(2, AbstractCondition.scanProjectionItems("a), b", splitTopLevel));
        assertEquals(List.of("a)", "b"), splitTopLevel);

        final List<String> splitParenthesized = new ArrayList<>();
        assertEquals(1, AbstractCondition.scanProjectionItems("a) (b, c)", splitParenthesized));
        assertTrue(splitParenthesized.isEmpty());

        final SubQuery singleParenthesizedItem = new SubQuery("t", List.of("a) (b, c)"), null);
        assertEquals(List.of("a) (b, c)"), singleParenthesizedItem.selectPropNames());
        assertDoesNotThrow(() -> new Equal("id", singleParenthesizedItem));
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(List.of("c1", "c2"), singleParenthesizedItem));
    }

    @Test
    void testAsciiControlCharsInIsClauseAndIsOnOrUsing() {
        for (final char ctrl : new char[] { '\u0000', '\u0001', '\u007F', '\u000B' }) {
            final String label = String.format("U+%04X", (int) ctrl);

            assertTrue(AbstractCondition.isClause(SqlExpression.of(ctrl + "WHERE 1=1")), label);
            assertTrue(AbstractCondition.isClause(SqlExpression.of(ctrl + "ORDER" + ctrl + "BY id")), label);
            assertTrue(AbstractCondition.isClause(SqlExpression.of("ORDER" + ctrl + "BY id")), label);
            assertFalse(AbstractCondition.isClause(SqlExpression.of("offset" + ctrl + "> 5")), label);

            assertTrue(AbstractCondition.isOnOrUsing(SqlExpression.of(ctrl + "ON 1=1")), label);
            assertTrue(AbstractCondition.isOnOrUsing(SqlExpression.of(ctrl + "USING (id)")), label);
            assertTrue(AbstractCondition.isOnOrUsing(SqlExpression.of("ON" + ctrl + "a = b")), label);

            assertTrue(AbstractCondition.containsNonPredicateComponent(SqlExpression.of(ctrl + "WHERE 1=1")), label);
            assertTrue(AbstractCondition.containsNonPredicateComponent(SqlExpression.of(ctrl + "ON 1=1")), label);
            assertTrue(AbstractCondition.containsNonPredicateComponent(SqlExpression.of(ctrl + "USING (id)")), label);

            assertThrows(IllegalArgumentException.class, () -> new Where(SqlExpression.of(ctrl + "WHERE 1=1")), label);
            assertThrows(IllegalArgumentException.class, () -> new Where(SqlExpression.of(ctrl + "ON 1=1")), label);
            assertThrows(IllegalArgumentException.class, () -> new Where(SqlExpression.of(ctrl + "USING (id)")), label);

            assertFalse(AbstractCondition.isClause(SqlExpression.of(String.valueOf(ctrl))), label);
            assertFalse(AbstractCondition.isOnOrUsing(SqlExpression.of(String.valueOf(ctrl))), label);
            assertTrue(AbstractCondition.isEmptyLiteral(String.valueOf(ctrl)), label);
        }
    }

    @Test
    void testCustomSqlExpressionSubclassOverridingOperatorToUsing() {
        final SqlExpression disguisedUsing = new SqlExpression("id = 1") {
            @Override
            public Operator operator() {
                return Operator.USING;
            }
        };

        assertTrue(AbstractCondition.isOnOrUsing(disguisedUsing));
        assertFalse(AbstractCondition.isClause(disguisedUsing));
        assertTrue(AbstractCondition.containsNonPredicateComponent(disguisedUsing));
        assertEquals(AbstractCondition.SQL_EXPR_ON_OR_USING, AbstractCondition.classifySqlExpression(disguisedUsing, null));

        final IllegalArgumentException whereEx = assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(disguisedUsing));
        assertEquals("Condition " + disguisedUsing.getClass().getName() + " \"id = 1\" with operator 'USING' cannot be nested inside a clause",
                whereEx.getMessage());

        assertThrows(IllegalArgumentException.class, () -> Filters.and(disguisedUsing, Filters.eq("a", 1)));
        assertThrows(IllegalArgumentException.class, () -> new Not(disguisedUsing));
        assertThrows(IllegalArgumentException.class, () -> new Where(disguisedUsing));
    }

    @Test
    void testValidateNonQuantifiedValueOperandIndexedOverloadsWithNullArgumentName() {
        final IllegalArgumentException secondElementInRow = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.validateNonQuantifiedValueOperand(new Equal("a", 1), null, 2, 1));
        assertTrue(secondElementInRow.getMessage().contains("values[2][1]"), secondElementInRow.getMessage());

        final IllegalArgumentException indexedSingle = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.validateNonQuantifiedValueOperand(NamedProperty.of("x"), null, 2));
        assertTrue(indexedSingle.getMessage().contains("values[2]"), indexedSingle.getMessage());

        final IllegalArgumentException indexedRowElement = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.validateNonQuantifiedValueOperand(new Any(new SubQuery("SELECT 1")), null, 2, 0));
        assertTrue(indexedRowElement.getMessage().contains("values[2][0]"), indexedRowElement.getMessage());

        final SqlExpression validExpr = SqlExpression.of("x + 1");
        assertSame(validExpr, AbstractCondition.validateNonQuantifiedValueOperand(validExpr, null, 2));
        assertSame(validExpr, AbstractCondition.validateNonQuantifiedValueOperand(validExpr, null, 2, 0));
        assertEquals("ok", AbstractCondition.validateNonQuantifiedValueOperand("ok", null, 2));
        assertEquals("ok", AbstractCondition.validateNonQuantifiedValueOperand("ok", null, 2, 0));
    }

    @Test
    void testCreateSortSpecPairOverloads() {
        // 2-pair createSortSpec: normal, trailing "--" comments, and duplicate p1 == p2.
        assertEquals("a ASC, b DESC", AbstractCondition.createSortSpec("a", SortDirection.ASC, "b", SortDirection.DESC));
        assertEquals("a -- c1\n ASC, b -- c2\n DESC", AbstractCondition.createSortSpec("a -- c1", SortDirection.ASC, "b -- c2", SortDirection.DESC));
        final IllegalArgumentException dup2 = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.createSortSpec("a", SortDirection.ASC, "a", SortDirection.DESC));
        assertEquals("Duplicate property name: a", dup2.getMessage());

        // 3-pair createSortSpec: normal, trailing "--" comments, and duplicates p1 == p2, p1 == p3, p2 == p3.
        assertEquals("a ASC, b DESC, c ASC", AbstractCondition.createSortSpec("a", SortDirection.ASC, "b", SortDirection.DESC, "c", SortDirection.ASC));
        assertEquals("a -- c1\n ASC, b -- c2\n DESC, c -- c3\n ASC",
                AbstractCondition.createSortSpec("a -- c1", SortDirection.ASC, "b -- c2", SortDirection.DESC, "c -- c3", SortDirection.ASC));
        final IllegalArgumentException dup3FirstSecond = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.createSortSpec("a", SortDirection.ASC, "a", SortDirection.DESC, "c", SortDirection.ASC));
        assertEquals("Duplicate property name: a", dup3FirstSecond.getMessage());
        final IllegalArgumentException dup3FirstThird = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.createSortSpec("a", SortDirection.ASC, "b", SortDirection.DESC, "a", SortDirection.ASC));
        assertEquals("Duplicate property name: a", dup3FirstThird.getMessage());
        final IllegalArgumentException dup3SecondThird = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.createSortSpec("a", SortDirection.ASC, "b", SortDirection.DESC, "b", SortDirection.ASC));
        assertEquals("Duplicate property name: b", dup3SecondThird.getMessage());
    }

    @Test
    void testCreateSortSpecListFormsRejectDuplicatesLikePairForms() {
        for (final Runnable call : List.<Runnable> of(() -> AbstractCondition.createSortSpec("a", "a"), () -> AbstractCondition.createSortSpec("a", "b", "a"),
                () -> AbstractCondition.createSortSpec(List.of("a", "a")), () -> AbstractCondition.createSortSpec(List.of("b", "a", "a")),
                () -> AbstractCondition.createSortSpec(List.of("a", "a"), SortDirection.ASC),
                () -> AbstractCondition.createSortSpec(List.of("b", "a", "b"), SortDirection.DESC))) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, call::run);
            assertTrue(ex.getMessage().startsWith("Duplicate property name: "), ex.getMessage());
        }

        // Distinct names (including names differing only in case) are still accepted.
        assertEquals("a, A, b", AbstractCondition.createSortSpec("a", "A", "b"));
        assertEquals("a, b", AbstractCondition.createSortSpec(List.of("a", "b")));
        assertEquals("a ASC, b ASC", AbstractCondition.createSortSpec(List.of("a", "b"), SortDirection.ASC));
        assertEquals("a ASC", AbstractCondition.createSortSpec(List.of("a"), SortDirection.ASC));
    }

    @Test
    void testSnapshotOfCustomComposableCellKeepsItsParentheses() {
        final class MyNot extends ComposableCell {
            MyNot(final Condition c) {
                super(Operator.NOT, c);
            }
        }

        final Condition custom = new MyNot(Filters.expr("a = 1 OR b = 2"));
        assertEquals("NOT (a = 1 OR b = 2)", custom.toString());

        final Condition snapshot = AbstractCondition.snapshotPredicate(custom, "WHERE", null);
        assertEquals(custom.toString(), snapshot.toString());
        assertTrue(snapshot instanceof ComposableCell, snapshot.getClass().getName());

        final String rendered = SqlExpression.equal("x", Filters.and(custom, Filters.expr("z = 1")));
        assertTrue(rendered.contains("NOT (a = 1 OR b = 2)"), rendered);

        // A custom Cell keeps the unparenthesized Cell rendering.
        final Cell cell = new Cell(Operator.NOT, Filters.eq("a", 1)) {
        };
        assertEquals(cell.toString(), AbstractCondition.snapshotPredicate(cell, "WHERE", null).toString());
    }

    @Test
    void testValidateScalarExpressionNullUsesArgumentName() {
        final IllegalArgumentException named = assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateScalarExpression(null, "value"));
        assertTrue(named.getMessage().contains("value"), named.getMessage());
        assertFalse(named.getMessage().contains("'expr'"), named.getMessage());

        final IllegalArgumentException unnamed = assertThrows(IllegalArgumentException.class, () -> AbstractCondition.validateScalarExpression(null, null));
        assertTrue(unnamed.getMessage().contains("expr"), unnamed.getMessage());
    }

    @Test
    void testSqlExpressionSubclassIsParameterlessEverywhere() {
        final SqlExpression subclass = new SqlExpression("a = 1") {
        };
        final Condition and = Filters.and(subclass, Filters.eq("b", 2));
        assertEquals(List.of(2), and.parameters());
        final List<Object> appended = new ArrayList<>();
        AbstractCondition.appendParametersOf(subclass, appended);
        assertTrue(appended.isEmpty());
        assertEquals(List.of(), AbstractCondition.snapshotPredicate(subclass, "WHERE", null).parameters());
        assertEquals(List.of(2), AbstractCondition.snapshotPredicate(and, "WHERE", null).parameters());
    }

    @Test
    void testDeepReviewConditionCoreFixes() {
        // CC-F1: Exists/NotExists subclasses with cycles, non-SubQuery/uninitialized operands, or mismatched operators.
        final SubQuery validSq = new SubQuery("SELECT 1");
        final Exists cyclicExists = new Exists(validSq) {
            @Override
            public Condition condition() {
                return this;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.containsNonPredicateComponent(cyclicExists));
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(cyclicExists, "WHERE", null));

        final Exists badOperandExists = new Exists(validSq) {
            @Override
            public Condition condition() {
                return new Equal("a", 1);
            }
        };
        assertTrue(AbstractCondition.containsNonPredicateComponent(badOperandExists));
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(badOperandExists, "WHERE", null));

        final NotExists uninitSqNotExists = new NotExists(validSq) {
            @Override
            public Condition condition() {
                return new SubQuery();
            }
        };
        assertTrue(AbstractCondition.containsNonPredicateComponent(uninitSqNotExists));
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(uninitSqNotExists, "WHERE", null));

        final Exists wrongOpExists = new Exists(validSq) {
            @Override
            public Operator operator() {
                return Operator.EQUAL;
            }
        };
        assertTrue(AbstractCondition.containsNonPredicateComponent(wrongOpExists));
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(wrongOpExists, "WHERE", null));

        final SubQuery[] swapped = { validSq };
        final Exists dynamicExists = new Exists(validSq) {
            @Override
            public Condition condition() {
                return swapped[0];
            }
        };
        final Condition snapExists = AbstractCondition.snapshotPredicate(dynamicExists, "WHERE", null);
        swapped[0] = new SubQuery("SELECT 2");
        assertEquals("EXISTS (SELECT 1)", snapExists.toSql(NamingPolicy.NO_CHANGE));

        // CC-F2 & MCS-F2: OrderBy/GroupBy reject multi-token leading clauses and delimiter-hiding executable comments
        // while accepting bare keyword-named columns uniformly across explicit dialects.
        for (final String badSort : List.of("ORDER BY id", "WHERE x = 1", "LIMIT 10", "ON a = b", "USING (id)", "a /*!50000 '*/")) {
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(badSort), badSort);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(badSort, SortDirection.DESC), badSort);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(List.of(badSort)), badSort);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(Map.of(badSort, SortDirection.ASC)), badSort);
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(badSort), badSort);
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(badSort, SortDirection.ASC), badSort);
        }
        for (final String bareKeywordCol : List.of("where", "on", "offset", "limit")) {
            final OrderBy ob = new OrderBy(bareKeywordCol, SortDirection.DESC);
            assertEquals("ORDER BY " + bareKeywordCol + " DESC", ob.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT id FROM t ORDER BY " + bareKeywordCol + " DESC",
                    com.landawn.abacus.query.Dsl.PSC.select("id").from("t").append(ob).build().query());
            final com.landawn.abacus.query.Dsl pg = com.landawn.abacus.query.Dsl.forDialect(
                    com.landawn.abacus.query.SqlDialect.builder().productInfo(com.landawn.abacus.query.SqlDialect.ProductInfo.of("PostgreSQL")).build());
            assertEquals("SELECT id FROM t ORDER BY " + bareKeywordCol + " DESC", pg.select("id").from("t").append(ob).build().query());
        }

        // CC-F3: Junction subclass overriding operator() to non-AND/OR rejected.
        final Junction badJunction = new Junction(Operator.AND, Filters.eq("a", 1)) {
            @Override
            public Operator operator() {
                return Operator.EQUAL;
            }
        };
        assertTrue(AbstractCondition.containsNonPredicateComponent(badJunction));
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(badJunction, "WHERE", null));

        // CC-F4: hasClauseOperand depth clamp and ':' operator handling in scalar/sort-key positions.
        assertThrows(IllegalArgumentException.class, () -> Filters.eq("x", SqlExpression.of("OFFSET +5) ROWS")));
        assertThrows(IllegalArgumentException.class, () -> Filters.eq("x", SqlExpression.of("LIMIT (1)) OFFSET 10")));
        assertEquals("x = offset + a :: rows", Filters.eq("x", SqlExpression.of("offset + a :: rows")).toSql(NamingPolicy.NO_CHANGE));
        assertEquals("ORDER BY offset + a :: rows", new OrderBy("offset + a :: rows").toSql(NamingPolicy.NO_CHANGE));

        // CC-F5: validateScalarExpression with null argumentName and plain UnaryOperator preparer.
        final IllegalArgumentException nullNameBad = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.validateScalarExpression(SqlExpression.of("WHERE x = 1"), null));
        assertTrue(nullNameBad.getMessage().startsWith("expr"), nullNameBad.getMessage());
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotPredicate(SqlExpression.of("a /* open"), "WHERE", s -> s));

        // CC-F6: "/* unclosed" reports unterminated block comment (not comment-only) everywhere.
        final IllegalArgumentException propEx = assertThrows(IllegalArgumentException.class, () -> AbstractCondition.checkPropName("/* unclosed"));
        assertTrue(propEx.getMessage().contains("unterminated block comment"), propEx.getMessage());
        final IllegalArgumentException scalarEx = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.validateScalarExpression(SqlExpression.of("/* unclosed"), "value"));
        assertTrue(scalarEx.getMessage().contains("unterminated block comment"), scalarEx.getMessage());
        final IllegalArgumentException snapEx = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.snapshotPredicate(SqlExpression.of("/* unclosed"), "WHERE", null));
        assertTrue(snapEx.getMessage().contains("unterminated block comment"), snapEx.getMessage());

        // CC-F8 & CC-F10: 2/3-pair duplicate check reports propName2 after validating direction2; huge-size collection safely clamped.
        final IllegalArgumentException nullDirBeforeDup = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.createSortSpec("a", SortDirection.ASC, " a", null));
        assertTrue(nullDirBeforeDup.getMessage().contains("SortDirection"), nullDirBeforeDup.getMessage());
        final IllegalArgumentException dupPadded = assertThrows(IllegalArgumentException.class,
                () -> AbstractCondition.createSortSpec("a", SortDirection.ASC, " a", SortDirection.DESC));
        assertEquals("Duplicate property name:  a", dupPadded.getMessage());

        final java.util.AbstractCollection<String> hugeReportedSize = new java.util.AbstractCollection<>() {
            private final List<String> backing = List.of("a", "b");

            @Override
            public java.util.Iterator<String> iterator() {
                return backing.iterator();
            }

            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }
        };
        assertEquals("ORDER BY a, b", new OrderBy(hugeReportedSize).toSql(NamingPolicy.NO_CHANGE));
        assertEquals("a, b", AbstractCondition.createSortSpec("a", "b"));
        assertEquals("a DESC", AbstractCondition.createSortSpec(List.of("a"), SortDirection.DESC));
    }
}
