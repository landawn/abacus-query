package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertAll;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Comprehensive test class for SqlExpression.
 * Tests all public methods including constructors, factory methods, SQL functions, operators, and utilities.
 */
public class SqlExpressionTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testConstructor() {
            SqlExpression expr = new SqlExpression("price * 0.9");
            assertNotNull(expr);
            assertEquals("price * 0.9", expr.literal());
            assertEquals(Operator.EMPTY, expr.operator());
        }

        @Test
        void testDefaultConstructor_EmptyState() {
            SqlExpression expr = new SqlExpression();

            assertNull(expr.literal());
            assertEquals("null", expr.toString());
            assertEquals("null", SqlExpression.renderValue(expr));
        }

        @Test
        void testLiteral() {
            SqlExpression expr = new SqlExpression("price * 1.1");

            assertEquals("price * 1.1", expr.literal());
        }

        @Test
        void testOverriddenLiteralDrivesSqlAndEqualityAfterMutation() {
            final class DynamicExpr extends SqlExpression {
                private String dynamicLiteral;

                DynamicExpr(final String dynamicLiteral) {
                    super("placeholderCol");
                    this.dynamicLiteral = dynamicLiteral;
                }

                @Override
                public String literal() {
                    return dynamicLiteral;
                }
            }
            final DynamicExpr d1 = new DynamicExpr("firstName = 1");
            final DynamicExpr d2 = new DynamicExpr("firstName = 1");
            final DynamicExpr d3 = new DynamicExpr("lastName = 2");
            assertEquals("first_name = 1", d1.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("firstName = 1", d1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(d1, d2);
            assertEquals(d1.hashCode(), d2.hashCode());
            assertEquals("firstName = 1".hashCode(), d1.hashCode());
            assertNotEquals(d1, d3);
            assertEquals("last_name = 2", d3.toSql(NamingPolicy.SNAKE_CASE));
            d3.dynamicLiteral = "firstName = 3";
            assertEquals("first_name = 3", d3.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testOf() {
            SqlExpression expr1 = SqlExpression.of("CURRENT_TIMESTAMP");
            SqlExpression expr2 = SqlExpression.of("CURRENT_TIMESTAMP");

            assertNotSame(expr1, expr2, "Dynamic SQL text must not be retained in a global interning cache");
            assertEquals(expr1, expr2);
            assertEquals("CURRENT_TIMESTAMP", expr1.literal());
        }

        @Test
        void testOfMethodDifferentLiterals() {
            SqlExpression expr1 = SqlExpression.of("literal1");
            SqlExpression expr2 = SqlExpression.of("literal2");

            assertNotSame(expr1, expr2);
        }

        // The null-literal check uses the shared argument check, which names the parameter.
        @Test
        void testNullLiteralIsRejectedWithTheParameterName() {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new SqlExpression(null)).getMessage().contains("literal"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> SqlExpression.of(null)).getMessage().contains("literal"));
        }
    }

    @Nested
    class Comparisons {
        @ParameterizedTest(name = "{0}")
        @MethodSource("comparisonCases")
        void testComparisonOperators(final String label, final String actual, final String expected) {
            assertEquals(expected, actual);
        }

        static Stream<Arguments> comparisonCases() {
            return Stream.of(Arguments.of("equal", SqlExpression.equal("age", 25), "age = 25"),
                    Arguments.of("eq", SqlExpression.eq("status", "active"), "status = 'active'"),
                    Arguments.of("notEqual", SqlExpression.notEqual("status", "inactive"), "status != 'inactive'"),
                    Arguments.of("ne", SqlExpression.ne("count", 0), "count != 0"),
                    Arguments.of("greaterThan", SqlExpression.greaterThan("salary", 50000), "salary > 50000"),
                    Arguments.of("gt", SqlExpression.gt("age", 18), "age > 18"),
                    Arguments.of("greaterThanOrEqual", SqlExpression.greaterThanOrEqual("score", 60), "score >= 60"),
                    Arguments.of("ge", SqlExpression.ge("quantity", 1), "quantity >= 1"),
                    Arguments.of("lessThan", SqlExpression.lessThan("price", 100), "price < 100"),
                    Arguments.of("lt", SqlExpression.lt("stock", 10), "stock < 10"),
                    Arguments.of("lessThanOrEqual", SqlExpression.lessThanOrEqual("discount", 50), "discount <= 50"),
                    Arguments.of("le", SqlExpression.le("temperature", 32), "temperature <= 32"));
        }

        @Test
        void testEqualWithNull() {
            assertEquals("middleName IS NULL", SqlExpression.equal("middleName", null));
        }

        @Test
        void testEqualWithSubQueryCondition() {
            assertEquals("id = (SELECT id FROM users)", SqlExpression.equal("id", Filters.subQuery("SELECT id FROM users")));
        }

        @Test
        void testNotEqualWithNull() {
            assertEquals("deleted IS NOT NULL", SqlExpression.notEqual("deleted", null));
        }

        /**
         * Regression: operator-to-comparison method mapping is one-to-one and
         * uses the SQL token that matches the method name. Catches potential copy/paste
         * defects where {@code greaterThanOrEqual} could accidentally emit {@code <=}, etc.
         */
        @Test
        void testComparisonOperatorTokensAreCorrect() {
            assertEquals("age = 18", SqlExpression.equal("age", 18));
            assertEquals("age != 18", SqlExpression.notEqual("age", 18));
            assertEquals("age > 18", SqlExpression.greaterThan("age", 18));
            assertEquals("age >= 18", SqlExpression.greaterThanOrEqual("age", 18));
            assertEquals("age < 18", SqlExpression.lessThan("age", 18));
            assertEquals("age <= 18", SqlExpression.lessThanOrEqual("age", 18));
        }

        // The comparison and range helpers left a trailing line comment in the final rendered value open, so SQL appended to the
        // result was swallowed: equal("a", of("b -- c")) + " AND tenant_id = 1" lost the tenant predicate.
        @Test
        void testComparisonHelpersTerminateLineCommentInTheFinalValue() {
            assertEquals("a = b -- c\n", SqlExpression.equal("a", SqlExpression.of("b -- c")));
            assertEquals("a > b # c\n", SqlExpression.gt("a", SqlExpression.of("b # c")));
            assertEquals("a BETWEEN 1 AND b -- c\n", SqlExpression.between("a", 1, SqlExpression.of("b -- c")));
            assertEquals("a NOT BETWEEN b -- c\n AND d -- e\n", SqlExpression.notBetween("a", SqlExpression.of("b -- c"), SqlExpression.of("d -- e")));

            final String sql = com.landawn.abacus.query.Dsl.PSC.select("id")
                    .from("t")
                    .where(Filters.expr(SqlExpression.equal("a", SqlExpression.of("b -- c")) + " AND tenant_id = 1"))
                    .build()
                    .query();
            assertTrue(sql.endsWith("AND tenant_id = 1"), sql);

            // Values without an open line comment are unchanged, including a SQL Server temp-table reference.
            assertEquals("a = #tmp", SqlExpression.equal("a", SqlExpression.of("#tmp")));
            assertEquals("a = '-- x'", SqlExpression.equal("a", "-- x"));
            assertEquals("a BETWEEN 1 AND 2", SqlExpression.between("a", 1, 2));
        }
    }

    @Nested
    class RangesAndPatterns {
        @Test
        void testBetween() {
            String result = SqlExpression.between("age", 18, 65);

            assertTrue(result.contains("age"));
            assertTrue(result.contains("BETWEEN"));
            assertTrue(result.contains("18"));
            assertTrue(result.contains("65"));
        }

        /**
         * Regression: {@code SqlExpression.between(prop, min, max)} must emit
         * {@code prop BETWEEN min AND max} in that exact order regardless of value type,
         * not {@code prop BETWEEN max AND min}.
         */
        @Test
        void testBetweenArgumentOrder() {
            assertEquals("age BETWEEN 18 AND 65", SqlExpression.between("age", 18, 65));
            assertEquals("created BETWEEN '2024-01-01' AND '2024-12-31'", SqlExpression.between("created", "2024-01-01", "2024-12-31"));
        }

        @Test
        void testNotBetween() {
            assertEquals("age NOT BETWEEN 18 AND 65", SqlExpression.notBetween("age", 18, 65));
            assertEquals("created NOT BETWEEN '2024-01-01' AND '2024-12-31'", SqlExpression.notBetween("created", "2024-01-01", "2024-12-31"));
        }

        @Test
        void testLike() {
            String result = SqlExpression.like("name", "John%");

            assertTrue(result.contains("name"));
            assertTrue(result.contains("LIKE"));
            assertTrue(result.contains("'John%'"));
        }

        @Test
        void testLikeAndNotLikeObjectOverloadsNegativeCasesAndTrailingLineCommentHandling() {
            final SubQuery scalarSub = new SubQuery("patterns", "pat", null);
            final SubQuery multiColSub = new SubQuery("patterns", List.of("a", "b"), null);

            // Negative cases for like(String, Object) and notLike(String, Object).
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("name", (Object) null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.notLike("name", (Object) null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("   ", "a%"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.notLike("/* c */", "a%"));

            final List<Object> invalidPatternOperands = List.of(NamedProperty.of("patternCol"), SqlExpression.of("   "), SqlExpression.of("/* only comment */"),
                    SqlExpression.of("pat /* unclosed"), new SubQuery(), multiColSub, new All(scalarSub), new Any(scalarSub), new Some(scalarSub),
                    new Where(new Equal("a", 1)), Criteria.builder().build(), new Join("t", new On("a.id", "b.id")), new On("a.id", "b.id"), new Using("id"),
                    SqlExpression.of("ORDER BY x"), SqlExpression.of("WHERE 1 = 1"), SqlExpression.of("GROUP BY x"), SqlExpression.of("ON a.id = b.id"),
                    SqlExpression.of("USING (id)"), new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return null;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.WHERE;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.ON;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.USING;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.ANY;
                        }
                    }, Double.NaN, Double.POSITIVE_INFINITY);

            for (final Object invalid : invalidPatternOperands) {
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("name", invalid), "like: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.notLike("name", invalid), "notLike: " + invalid);
            }

            // Clause-shaped and non-EMPTY-operator SqlExpressions are also rejected across comparison, range, and arithmetic helpers.
            for (final SqlExpression badExpr : List.of(SqlExpression.of("ORDER BY x"), SqlExpression.of("WHERE 1 = 1"), SqlExpression.of("ON a.id = b.id"),
                    new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return null;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.WHERE;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.ON;
                        }
                    }, new SqlExpression("x") {
                        @Override
                        public Operator operator() {
                            return Operator.ANY;
                        }
                    })) {
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("a", badExpr), "equal: " + badExpr);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("a", badExpr, 10), "between: " + badExpr);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus("a", badExpr), "plus: " + badExpr);
            }

            // Trailing line comments on both expr and value operands must be newline-terminated.
            assertEquals("name -- col\n LIKE CONCAT(prefix, '%') -- pat\n", SqlExpression.like("name -- col", SqlExpression.of("CONCAT(prefix, '%') -- pat")));
            assertEquals("name -- col\n NOT LIKE CONCAT(prefix, '%') -- pat\n",
                    SqlExpression.notLike("name -- col", SqlExpression.of("CONCAT(prefix, '%') -- pat")));
            assertEquals("name -- col\n LIKE (SELECT pat FROM patterns -- tail\n)",
                    SqlExpression.like("name -- col", new SubQuery("SELECT pat FROM patterns -- tail")));
            assertEquals("name -- col\n NOT LIKE (SELECT pat FROM patterns -- tail\n)",
                    SqlExpression.notLike("name -- col", new SubQuery("SELECT pat FROM patterns -- tail")));
        }

        @Test
        void testNotLike() {
            String result = SqlExpression.notLike("name", "John%");

            assertTrue(result.contains("name"));
            assertTrue(result.contains("NOT LIKE"));
            assertTrue(result.contains("'John%'"));
        }
    }

    @Nested
    class NullPredicates {
        @Test
        void testIsNull() {
            String result = SqlExpression.isNull("middleName");

            assertTrue(result.contains("middleName"));
            assertTrue(result.contains("IS"));
            assertTrue(result.contains("NULL"));
        }

        @Test
        void testIsNotNull() {
            String result = SqlExpression.isNotNull("email");

            assertTrue(result.contains("email"));
            assertTrue(result.contains("IS NOT"));
            assertTrue(result.contains("NULL"));
        }

        @Test
        void testIsNullOrEmptyUsesExecutableSql() {
            assertEquals("(description IS NULL OR description = '')", SqlExpression.isNullOrEmpty("description"));

            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNullOrEmpty(null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNullOrEmpty(""));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNullOrEmpty(" \t"));
        }

        @Test
        void testIsNotNullAndNotEmptyUsesExecutableSql() {
            assertEquals("(name IS NOT NULL AND name != '')", SqlExpression.isNotNullAndNotEmpty("name"));

            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNotNullAndNotEmpty(null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNotNullAndNotEmpty(""));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNotNullAndNotEmpty(" \t"));
        }

        // IsNotNullAndNotEmpty emitted "<>" while notEqual and Filters.isNotNullAndNotEmpty emit "!=".
        @Test
        void testIsNotNullAndNotEmptyUsesTheSameNotEqualTokenAsNotEqual() {
            assertEquals("(email IS NOT NULL AND email != '')", SqlExpression.isNotNullAndNotEmpty("email"));
            assertEquals("email != ''", SqlExpression.notEqual("email", ""));
            assertTrue(Filters.isNotNullAndNotEmpty("email").toString().contains("email != ''"));
        }
    }

    @Nested
    class BooleanCombinations {
        // Composable operators
        @Test
        void testAnd() {
            assertEquals("(active = true) AND (age > 18)", SqlExpression.allOf("active = true", "age > 18"));
        }

        @Test
        void testAndWithMultipleExpressions() {
            assertEquals("(x > 0) AND (y > 0) AND (z > 0)", SqlExpression.allOf("x > 0", "y > 0", "z > 0"));
        }

        @Test
        void testOr() {
            assertEquals("(status = 'active') OR (status = 'pending')", SqlExpression.anyOf("status = 'active'", "status = 'pending'"));

            assertEquals("(a = 1 OR b = 2) AND (c = 3)", SqlExpression.allOf("a = 1 OR b = 2", "c = 3"));
            assertEquals("(a = 1 AND b = 2) OR (c = 3)", SqlExpression.anyOf("a = 1 AND b = 2", "c = 3"));
        }

        @Test
        void testOrWithMultipleExpressions() {
            assertEquals("(status = 'A') OR (status = 'B') OR (status = 'C')", SqlExpression.anyOf("status = 'A'", "status = 'B'", "status = 'C'"));
        }

        @Test
        void testBooleanCombinatorsRejectNullOrBlankOperands() {
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.allOf("a = 1", null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.allOf("a = 1", ""));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.anyOf("a = 1", " \t"));
            assertEquals("(a = 1)", SqlExpression.allOf("a = 1"));
            assertEquals("", SqlExpression.anyOf());
        }

        // The static String combinators were named and(String...)/or(String...), so Filters.expr("tenant_id = 1").and("deleted = 0")
        // compiled to the static call and returned "(deleted = 0)", silently dropping the receiver predicate. They are now allOf/anyOf.
        @Test
        void testStaticStringCombinatorsAreNamedAllOfAndAnyOf() {
            assertEquals("(active = true) AND (age > 18) AND (status = 'APPROVED')", SqlExpression.allOf("active = true", "age > 18", "status = 'APPROVED'"));
            assertEquals("(status = 'active') OR (status = 'pending') OR (priority = 1)",
                    SqlExpression.anyOf("status = 'active'", "status = 'pending'", "priority = 1"));
            assertEquals("(a = 1 OR b = 2) AND (c = 3)", SqlExpression.allOf("a = 1 OR b = 2", "c = 3"));
            assertEquals("(a = 1)", SqlExpression.anyOf("a = 1"));
            assertEquals("", SqlExpression.allOf());

            assertThrows(NoSuchMethodException.class, () -> SqlExpression.class.getMethod("and", String[].class));
            assertThrows(NoSuchMethodException.class, () -> SqlExpression.class.getMethod("or", String[].class));

            // An instance and/or now always resolves to the Condition overloads, which keep the receiver.
            assertEquals("((tenant_id = 1) AND (deleted = 0))", Filters.expr("tenant_id = 1").and(Filters.expr("deleted = 0")).toString());
        }
    }

    @Nested
    class ArithmeticAndBitwise {
        @ParameterizedTest(name = "{0}")
        @MethodSource("arithmeticAndBitwiseCases")
        void testArithmeticAndBitwiseOperators(final String label, final String actual, final String expected) {
            assertEquals(expected, actual);
        }

        @SuppressWarnings("deprecation")
        static Stream<Arguments> arithmeticAndBitwiseCases() {
            return Stream.of(Arguments.of("plus (3 values)", SqlExpression.plus("price", "tax", "shipping"), "'price' + 'tax' + 'shipping'"),
                    Arguments.of("plus (a, b, c)", SqlExpression.plus("a", "b", "c"), "'a' + 'b' + 'c'"),
                    Arguments.of("minus (2 values)", SqlExpression.minus("total", "discount"), "'total' - 'discount'"),
                    Arguments.of("minus (3 values)", SqlExpression.minus("total", "tax", "discount"), "'total' - 'tax' - 'discount'"),
                    Arguments.of("subtract (2 values)", SqlExpression.subtract("total", "discount"), "'total' - 'discount'"),
                    Arguments.of("multiply (2 values)", SqlExpression.multiply("price", "quantity"), "'price' * 'quantity'"),
                    Arguments.of("multiply (3 values)", SqlExpression.multiply("price", "quantity", "rate"), "'price' * 'quantity' * 'rate'"),
                    Arguments.of("divide (2 values)", SqlExpression.divide("total", "count"), "'total' / 'count'"),
                    Arguments.of("divide (3 values)", SqlExpression.divide("total", "count", "factor"), "'total' / 'count' / 'factor'"),
                    Arguments.of("modulus (2 values)", SqlExpression.modulus("value", 10), "'value' % 10"),
                    Arguments.of("modulus (3 values)", SqlExpression.modulus("value", "10", "3"), "'value' % '10' % '3'"),
                    Arguments.of("leftShift (2 values)", SqlExpression.leftShift("flags", 2), "'flags' << 2"),
                    Arguments.of("leftShift (3 values)", SqlExpression.leftShift("flags", "2", "1"), "'flags' << '2' << '1'"),
                    Arguments.of("rightShift (2 values)", SqlExpression.rightShift("value", 4), "'value' >> 4"),
                    Arguments.of("rightShift (3 values)", SqlExpression.rightShift("value", "4", "2"), "'value' >> '4' >> '2'"),
                    Arguments.of("bitwiseAnd (2 values)", SqlExpression.bitwiseAnd("flags", "mask"), "'flags' & 'mask'"),
                    Arguments.of("bitwiseAnd (3 values)", SqlExpression.bitwiseAnd("flags1", "flags2", "mask"), "'flags1' & 'flags2' & 'mask'"),
                    Arguments.of("bitwiseOr (2 values)", SqlExpression.bitwiseOr("flags1", "flags2"), "'flags1' | 'flags2'"),
                    Arguments.of("bitwiseOr (3 values)", SqlExpression.bitwiseOr("flags1", "flags2", "flags3"), "'flags1' | 'flags2' | 'flags3'"),
                    Arguments.of("bitwiseXor (2 values)", SqlExpression.bitwiseXor("value1", "value2"), "'value1' ^ 'value2'"),
                    Arguments.of("bitwiseXor (3 values)", SqlExpression.bitwiseXor("value1", "value2", "value3"), "'value1' ^ 'value2' ^ 'value3'"));
        }

        @SuppressWarnings("deprecation")
        @Test
        void testVariadicHelpersTreatNullArrayAsNoOperands() {
            assertEquals("", SqlExpression.allOf((String[]) null));
            assertEquals("", SqlExpression.anyOf((String[]) null));
            assertEquals("", SqlExpression.plus((Object[]) null));
            assertEquals("", SqlExpression.subtract((Object[]) null));
            assertEquals("", SqlExpression.minus((Object[]) null));
            assertEquals("", SqlExpression.multiply((Object[]) null));
            assertEquals("", SqlExpression.divide((Object[]) null));
            assertEquals("", SqlExpression.modulus((Object[]) null));
            assertEquals("", SqlExpression.leftShift((Object[]) null));
            assertEquals("", SqlExpression.rightShift((Object[]) null));
            assertEquals("", SqlExpression.bitwiseAnd((Object[]) null));
            assertEquals("", SqlExpression.bitwiseOr((Object[]) null));
            assertEquals("", SqlExpression.bitwiseXor((Object[]) null));
        }
    }

    @Nested
    class OperandValidation {
        @Test
        void testCommentOnlyExpressionsCannotBecomePredicatesOrScalarOperands() {
            for (final String literal : new String[] { "-- comment", "/* comment */", "# comment", " /* first */ -- second\n /* third */ ",
                    "-- Keep comments\n/* only comment */" }) {
                final SqlExpression expression = SqlExpression.of(literal);
                assertThrows(IllegalArgumentException.class, () -> new Where(expression));
                assertThrows(IllegalArgumentException.class, () -> new On(expression));
                assertThrows(IllegalArgumentException.class, () -> new And(expression));
                assertThrows(IllegalArgumentException.class, () -> new Not(expression));
                assertThrows(IllegalArgumentException.class, () -> new Equal("value", expression));
                assertThrows(IllegalArgumentException.class, () -> new Between("value", expression, 10));
                assertThrows(IllegalArgumentException.class, () -> new In("value", java.util.List.of(expression)));
                assertThrows(IllegalArgumentException.class, () -> new SubQuery("records", "id", expression));
            }

            assertEquals("WHERE '-- comment' = '-- comment'", new Where(SqlExpression.of("'-- comment' = '-- comment'")).toString());
            assertEquals("WHERE value = 1", new Where(SqlExpression.of("/* comment */value = 1")).toString());
            assertEquals("value = '/* comment */'", new Equal("value", SqlExpression.of("'/* comment */'")).toString());
        }

        @Test
        void testUnterminatedBlockCommentsAreRejectedBeforeComposingConditions() {
            final SqlExpression expression = SqlExpression.of("value /* open");
            assertThrows(IllegalArgumentException.class, () -> new Where(expression));
            assertThrows(IllegalArgumentException.class, () -> new Having(expression));
            assertThrows(IllegalArgumentException.class, () -> new On(expression));
            assertThrows(IllegalArgumentException.class, () -> new And(expression));
            assertThrows(IllegalArgumentException.class, () -> new Not(expression));
            assertThrows(IllegalArgumentException.class, () -> new Equal("id", expression));
            assertThrows(IllegalArgumentException.class, () -> new Between("id", expression, 2));
            assertThrows(IllegalArgumentException.class, () -> new In("id", List.of(expression)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("records", "id", Filters.expr("WHERE id = 1 /* open")));

            assertEquals("id = '/*'", new Equal("id", SqlExpression.of("'/*'")).toString());
            assertEquals("WHERE id = 1", new Where(Filters.expr("/* closed */id = 1")).toString());
        }

        @Test
        void testCheckOperandRejectsUninitializedConditionsAndSubQuery() {
            final List<Condition> uninitializedNullOp = List.of(new All(), new Any(), new Some(), new Join(), new On(), new Using());

            for (final Condition uninitialized : uninitializedNullOp) {
                final String label = uninitialized.getClass().getSimpleName();

                for (final IllegalArgumentException ex : List.of(
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("id", uninitialized), label + " equal"),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.greaterThan("id", uninitialized), label + " gt"),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("id", uninitialized, 10), label + " between min"),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("id", 1, uninitialized), label + " between max"),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("id", uninitialized), label + " like"),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.notLike("id", uninitialized), label + " notLike"),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(SqlExpression.of("a"), uninitialized), label + " plus"))) {
                    assertTrue(ex.getMessage().contains("uninitialized Condition with a null operator"), label + ": " + ex.getMessage());
                }
            }

            // Uninitialized SubQuery is rejected by validateSubQuerySelectArity -> checkSubQuery.
            final SubQuery uninitializedSubQuery = new SubQuery();
            for (final IllegalArgumentException ex : List.of(
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("id", uninitializedSubQuery)),
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.greaterThan("id", uninitializedSubQuery)),
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("id", uninitializedSubQuery, 10)),
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("id", uninitializedSubQuery)),
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.notLike("id", uninitializedSubQuery)),
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(SqlExpression.of("a"), uninitializedSubQuery)))) {
                assertEquals("subQuery operator must not be null", ex.getMessage());
            }
        }

        @Test
        void testQuantifiedOperandsAcceptedInComparisonsAndRejectedInNonComparisonExpressions() {
            final SubQuery scalarSub = new SubQuery("results", "score", null);
            final All all = new All(scalarSub);
            final Any any = new Any(scalarSub);
            final Some some = new Some(scalarSub);

            // Accepted in all comparison operators.
            assertEquals("score = ALL (SELECT score FROM results)", SqlExpression.equal("score", all));
            assertEquals("score != ANY (SELECT score FROM results)", SqlExpression.notEqual("score", any));
            assertEquals("score <> ANY (SELECT score FROM results)", SqlExpression.link(Operator.NOT_EQUAL_ANSI, "score", any));
            assertEquals("score > ALL (SELECT score FROM results)", SqlExpression.greaterThan("score", all));
            assertEquals("score >= SOME (SELECT score FROM results)", SqlExpression.greaterThanOrEqual("score", some));
            assertEquals("score < ANY (SELECT score FROM results)", SqlExpression.lessThan("score", any));
            assertEquals("score <= SOME (SELECT score FROM results)", SqlExpression.lessThanOrEqual("score", some));

            // Rejected in non-comparison expressions (between, notBetween, like, notLike, plus).
            for (final Condition quantified : List.of(all, any, some)) {
                for (final IllegalArgumentException ex : List.of(
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("score", quantified, 100)),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("score", 0, quantified)),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.notBetween("score", quantified, 100)),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("score", quantified)),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.notLike("score", quantified)),
                        assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(SqlExpression.of("score"), quantified)))) {
                    assertTrue(ex.getMessage().contains("must not be a quantified subquery operand in this expression"), ex.getMessage());
                }
            }

            // Custom quantified Condition that does not extend ComposableCell is rejected both in comparisons and non-comparisons.
            final Condition customQuantified = new Condition() {
                @Override
                public Operator operator() {
                    return Operator.ANY;
                }

                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "ANY (SELECT 1)";
                }
            };

            final IllegalArgumentException customCompEx = assertThrows(IllegalArgumentException.class,
                    () -> SqlExpression.greaterThan("score", customQuantified));
            assertTrue(customCompEx.getMessage().contains("must wrap an initialized scalar SubQuery"), customCompEx.getMessage());

            final IllegalArgumentException customNonCompEx = assertThrows(IllegalArgumentException.class,
                    () -> SqlExpression.plus(SqlExpression.of("score"), customQuantified));
            assertTrue(customNonCompEx.getMessage().contains("must not be a quantified subquery operand in this expression"), customNonCompEx.getMessage());

            final All wrongOperator = new All(scalarSub) {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("score", wrongOperator));
            assertThrows(IllegalArgumentException.class, () -> new Equal("score", wrongOperator));

            // Quantified subclass whose condition() returns a non-SubQuery or multi-column SubQuery is rejected in comparisons.
            final All nonSubQueryAll = new All(scalarSub) {
                @Override
                public Condition condition() {
                    return new Equal("a", 1);
                }
            };
            final IllegalArgumentException nonSubEx = assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("score", nonSubQueryAll));
            assertTrue(nonSubEx.getMessage().contains("must wrap an initialized scalar SubQuery"), nonSubEx.getMessage());

            final All multiColumnAll = new All(scalarSub) {
                @Override
                public Condition condition() {
                    return new SubQuery("results", List.of("a", "b"), null);
                }
            };
            final IllegalArgumentException multiColEx = assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("score", multiColumnAll));
            assertTrue(multiColEx.getMessage().contains("must match the required arity (1)"), multiColEx.getMessage());
        }

        @Test
        void testRenderOperandRejectsCyclicAndInvalidExistsConditions() {
            final Exists cyclicExists = new Exists(new SubQuery("SELECT 1")) {
                @Override
                public Condition condition() {
                    return this;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("flag", cyclicExists));

            final Exists badExists = new Exists(new SubQuery("SELECT 1")) {
                @Override
                public Condition condition() {
                    return new Equal("a", 1);
                }
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("flag", badExists));
        }

        @Test
        void testRenderOperandRejectsClausesAndOpenCommentsInsideCells() {
            final ComposableCell cellWithWhere = new ComposableCell(Operator.EQUAL, new Where(new Equal("a", 1))) {
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("flag", cellWithWhere));

            final Cell cellWithOpenComment = new Cell(Operator.EQUAL, SqlExpression.of("a /* open")) {
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("flag", cellWithOpenComment));
        }

        @Test
        void testRenderOperandValidatesNestedJunctionsBeforeCallingCustomRenderers() {
            final Junction junctionWithWhere = new Junction(Operator.AND, List.of(new Equal("a", 1))) {
                @Override
                public com.landawn.abacus.util.ImmutableList<Condition> conditions() {
                    return com.landawn.abacus.util.ImmutableList.of(new Where(new Equal("a", 1)));
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "a = 1";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("flag", junctionWithWhere));

            final Junction cyclicJunction = new Junction(Operator.AND, List.of(new Equal("a", 1))) {
                @Override
                public com.landawn.abacus.util.ImmutableList<Condition> conditions() {
                    return com.landawn.abacus.util.ImmutableList.of(this);
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "a = 1";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("flag", cyclicJunction));
        }

        @Test
        void testLinkGroupsPredicateObjectsUsedAsBooleanValues() {
            final Equal predicate = Filters.eq("approved", true);
            assertEquals("flag = (approved = true)", SqlExpression.equal("flag", predicate));
            assertEquals("(approved = true) + 1", SqlExpression.plus(predicate, 1));
            assertEquals("flag = (1 = 1)", SqlExpression.equal("flag", new And(List.of())));
            assertEquals("approved = true", SqlExpression.renderValue(predicate));
        }

        @Test
        void testLinkCapturesQuantifiedSubQueriesAndOperators() {
            final SubQuery scalar = new SubQuery("t", "a", null);
            final SubQuery multi = new SubQuery("t", List.of("a", "b"), null);
            final int[] reads = { 0 };
            final All all = new All(scalar) {
                @Override
                public Condition condition() {
                    return ++reads[0] == 1 ? scalar : multi;
                }
            };
            final Any any = new Any(scalar) {
                @Override
                public Condition condition() {
                    return ++reads[0] == 1 ? scalar : multi;
                }
            };
            final Some some = new Some(scalar) {
                @Override
                public Condition condition() {
                    return ++reads[0] == 1 ? scalar : multi;
                }
            };
            for (final Condition operand : List.of(all, any, some)) {
                reads[0] = 0;
                assertEquals("x = " + operand.operator() + " (SELECT a FROM t)", SqlExpression.equal("x", operand));
                assertEquals(1, reads[0]);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("x", operand));
            }
            final Any changingOperator = new Any(scalar) {
                private int calls;

                @Override
                public Operator operator() {
                    return ++calls == 1 ? Operator.ANY : Operator.WHERE;
                }
            };
            assertEquals("x = ANY (SELECT a FROM t)", SqlExpression.equal("x", changingOperator));
        }

        @Test
        void testLinkChecksTheRenderedSubQueryProjection() {
            final SubQuery misleading = new SubQuery("t", List.of("a", "b"), null) {
                @Override
                public ImmutableList<String> selectPropNames() {
                    return ImmutableList.of("a");
                }
            };
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("x", misleading));
            assertThrows(IllegalArgumentException.class, () -> new All(misleading));
            assertThrows(IllegalArgumentException.class, () -> new InSubQuery("x", misleading));
        }

        @Test
        void testLinkUsesCheckedOperatorsAcrossPredicateFamilies() {
            final SubQuery child = new SubQuery("SELECT id FROM t");
            final int[] reads = { 0 };
            final List<Condition> conditions = List.of(new Between("x", 1, 2) {
                @Override
                public Operator operator() {
                    return ++reads[0] == 1 ? Operator.BETWEEN : Operator.WHERE;
                }
            }, new In("x", List.of(1, 2)) {
                @Override
                public Operator operator() {
                    return ++reads[0] == 1 ? Operator.IN : Operator.WHERE;
                }
            }, new InSubQuery("x", child) {
                @Override
                public Operator operator() {
                    return ++reads[0] == 1 ? Operator.IN : Operator.WHERE;
                }
            }, new Exists(child) {
                @Override
                public Operator operator() {
                    return ++reads[0] == 1 ? Operator.EXISTS : Operator.WHERE;
                }
            });
            final List<String> expected = List.of("x BETWEEN 1 AND 2", "x IN (1, 2)", "x IN (SELECT id FROM t)", "EXISTS (SELECT id FROM t)");
            for (int i = 0; i < conditions.size(); i++) {
                reads[0] = 0;
                assertEquals("flag = (" + expected.get(i) + ")", SqlExpression.equal("flag", conditions.get(i)));
                assertEquals(1, reads[0]);
            }
        }

        @Test
        void testLinkUsesTheCapturedPredicateOperator() {
            final int[] reads = { 0 };
            final Equal predicate = new Equal("b", 2) {
                @Override
                public Operator operator() {
                    return ++reads[0] == 1 ? Operator.EQUAL : Operator.WHERE;
                }
            };
            assertEquals("x = (b = 2)", SqlExpression.equal("x", predicate));
            assertEquals(1, reads[0]);
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("x", predicate));

            final Junction junction = new Junction(Operator.AND, Filters.eq("a", 1), Filters.eq("b", 2)) {
                @Override
                public Operator operator() {
                    return ++reads[0] == 1 ? Operator.AND : Operator.UNION;
                }
            };
            reads[0] = 0;
            assertEquals("x = (((a = 1) AND (b = 2)))", SqlExpression.equal("x", junction));
            assertEquals(1, reads[0]);

            final Equal customSql = new Equal("b", 2) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "CUSTOM(b)";
                }
            };
            assertEquals("x = (CUSTOM(b))", SqlExpression.equal("x", customSql));
        }

        @Test
        void testLinkUsesTheValidatedLiteralWithoutReReadingCustomOperands() {
            final class ChangingExpression extends SqlExpression {
                private int reads;

                ChangingExpression() {
                    super("price");
                }

                @Override
                public String literal() {
                    return ++reads == 1 ? super.literal() : "ORDER BY id";
                }
            }

            assertEquals("x = price", SqlExpression.equal("x", new ChangingExpression()));
            assertEquals("x BETWEEN price AND price", SqlExpression.between("x", new ChangingExpression(), new ChangingExpression()));
            assertEquals("price + 1", SqlExpression.plus(new ChangingExpression(), 1));
            assertEquals("price", SqlExpression.plus(new ChangingExpression()));
            assertEquals("SELECT price", new SubQuery("SELECT ?", List.of(new ChangingExpression())).rawSql());
        }

        @Test
        void testLink_NotEqualAnsiWithNull() {
            assertEquals("deleted IS NOT NULL", SqlExpression.link(Operator.NOT_EQUAL_ANSI, "deleted", null));
        }

        @Test
        void testLinkTerminatesLineCommentOnEveryOperandIncludingTheLast() {
            assertEquals("a -- c\n + 1", SqlExpression.plus(SqlExpression.of("a -- c"), 1));
            // The final operand (and a lone operand) is terminated too: the result is extended by callers.
            assertEquals("1 + a -- c\n", SqlExpression.plus(1, SqlExpression.of("a -- c")));
            assertEquals("a -- c\n", SqlExpression.plus(SqlExpression.of("a -- c")));
            assertEquals("a -- c\n + b -- d\n + c -- e\n",
                    SqlExpression.plus(SqlExpression.of("a -- c"), SqlExpression.of("b -- d"), SqlExpression.of("c -- e")));
            assertEquals("flags & mask # m\n", SqlExpression.bitwiseAnd(SqlExpression.of("flags"), SqlExpression.of("mask # m")));
            // Fragments without a line comment are unchanged (no spurious newline).
            assertEquals("a + b", SqlExpression.plus(SqlExpression.of("a"), SqlExpression.of("b")));
            assertEquals("a", SqlExpression.plus(SqlExpression.of("a")));
        }

        @Test
        void testLinkResultExtendedByCallerKeepsAppendedPredicate() {
            // Regression: an unterminated final-operand comment swallowed the appended "> 10", rendering "WHERE a + b ".
            final String sum = SqlExpression.plus(SqlExpression.of("a"), SqlExpression.of("b -- note"));
            final String sql = com.landawn.abacus.query.Dsl.PSC.select("id").from("t").where(Filters.expr(sum + " > 10")).build().query();
            assertTrue(sql.endsWith("> 10"), sql);

            final String masked = SqlExpression.bitwiseAnd(SqlExpression.of("flags"), SqlExpression.of("mask -- m"));
            final String sql2 = com.landawn.abacus.query.Dsl.PSC.select("id").from("t").where(Filters.expr(masked + " = 4")).build().query();
            assertTrue(sql2.endsWith("= 4"), sql2);
        }

        @Test
        void testRenderValueRejectsNamedPropertyAndCheckOperandValidatesSubQueryAndClauses() {
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(NamedProperty.of("other_col")));

            final SubQuery twoColSub = new SubQuery("t", java.util.List.of("a", "b"), null);
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("id", twoColSub));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("id", new Where(new Equal("a", 1))));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("id", Criteria.builder().build()));
            final IllegalArgumentException nullOperatorEx = assertThrows(IllegalArgumentException.class, () -> SqlExpression.link((Operator) null, "a", "b"));
            assertTrue(nullOperatorEx.getMessage().contains("operator"), nullOperatorEx.getMessage());

            final IllegalArgumentException nullSymbolWithArgsEx = assertThrows(IllegalArgumentException.class,
                    () -> SqlExpression.link((String) null, "a", "b"));
            assertTrue(nullSymbolWithArgsEx.getMessage().contains("linkedSymbol"), nullSymbolWithArgsEx.getMessage());

            final IllegalArgumentException nullSymbolEmptyEx = assertThrows(IllegalArgumentException.class, () -> SqlExpression.link((String) null));
            assertTrue(nullSymbolEmptyEx.getMessage().contains("linkedSymbol"), nullSymbolEmptyEx.getMessage());

            // like(Object) / notLike(Object) accept SqlExpression and single-column SubQuery operands.
            assertEquals("name LIKE CONCAT(prefix, '%')", SqlExpression.like("name", SqlExpression.of("CONCAT(prefix, '%')")));
            assertEquals("name NOT LIKE (SELECT pat FROM patterns)", SqlExpression.notLike("name", new SubQuery("patterns", "pat", null)));
        }

        @Test
        void testHelperValidationMessagesNameThePublicParameter() {
            assertEquals("exprs[1] must not be null or blank", assertThrows(IllegalArgumentException.class, () -> SqlExpression.allOf("a", " ")).getMessage());
            assertEquals("exprs[0] must not be null or blank", assertThrows(IllegalArgumentException.class, () -> SqlExpression.anyOf(null, "b")).getMessage());
            assertEquals("expr must not be null or blank", assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull(null)).getMessage());
            assertEquals("expr must not be null or blank", assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNotNull(" ")).getMessage());
        }

        @Test
        void testQuantifiedSubQueryTerminatesCustomLineCommentInsideParentheses() {
            final SubQuery subQuery = new SubQuery("SELECT id FROM t") {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return super.toSql(namingPolicy) + " -- tail";
                }
            };
            for (final Condition operand : List.of(new All(subQuery), new Any(subQuery), new Some(subQuery))) {
                assertEquals("id = " + operand.operator().sqlToken() + " (SELECT id FROM t -- tail\n)", SqlExpression.equal("id", operand));
            }
        }

        // Regression: the String helpers accepted a comment-only expr and a blank or comment-only SqlExpression operand,
        // rendering truncated SQL ("a = ", " + 1", "COUNT(-- c\n)") that the equivalent condition constructors reject.
        @Test
        void testStaticHelpersRejectBlankOrCommentOnlyOperands() {
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("a", SqlExpression.of("")));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("a", SqlExpression.of("-- x")));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("a", 1, SqlExpression.of(" ")));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("a", SqlExpression.of("/* c */"), 2));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(SqlExpression.of(""), 1));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull("-- c"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("/* c */", 1));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.count("/* c */"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.allOf("-- c", "b = 1"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNullOrEmpty("/* c */"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNotNullAndNotEmpty("-- c"));
            assertEquals("expr must not be null or blank", assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNullOrEmpty(" ")).getMessage());
            assertEquals("expr must not consist only of SQL comments: -- c",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull("-- c")).getMessage());

            // Still accepted: a SQL Server temp-table reference, and an expression that only carries a trailing comment.
            assertEquals("a = #tmp", SqlExpression.equal("a", SqlExpression.of("#tmp")));
            assertEquals("price -- comment\n = 1", SqlExpression.equal("price -- comment\n", 1));
            assertEquals("COUNT(*)", SqlExpression.count("*"));
        }

        // V3-3: the String helpers rendered a NamedProperty operand as a quoted literal of its name ("a = 'b'",
        // "a BETWEEN 'b' AND 5", "'b' + 1"), comparing against the text instead of the column; they now reject it like the
        // condition constructors (Filters.eq("a", NamedProperty.of("b"))) do.
        @Test
        void testStaticHelpersRejectANamedPropertyOperand() {
            final NamedProperty b = NamedProperty.of("b");
            final String expected = "must not be a NamedProperty; for a column reference use Filters.expr(\"b\")";

            assertEquals("value " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.eq("a", b)).getMessage());
            assertEquals("value " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.ne("a", b)).getMessage());
            assertEquals("value " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.gt("a", b)).getMessage());
            assertEquals("value " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.lessThanOrEqual("a", b)).getMessage());
            assertEquals("minValue " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("a", b, 5)).getMessage());
            assertEquals("maxValue " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.notBetween("a", 1, b)).getMessage());
            assertEquals("operands[1] " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(1, b)).getMessage());
            assertEquals("operands[0] " + expected, assertThrows(IllegalArgumentException.class, () -> SqlExpression.bitwiseXor(b)).getMessage());
            assertEquals("propValue " + expected, assertThrows(IllegalArgumentException.class, () -> Filters.eq("a", b)).getMessage());

            // The column itself, as an expression, is the supported operand.
            assertEquals("a = b", SqlExpression.eq("a", Filters.expr("b")));
            assertEquals("1 + b", SqlExpression.plus(1, SqlExpression.of("b")));
        }

        @Test
        void testStaticHelpersRejectNullOrBlankExpr() {
            // the expr/column side must never render as the text "null"
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal(null, 1));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.notEqual(" ", 1));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.greaterThan("", 1));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.between(null, 1, 2));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.like(null, "a%"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull(null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull(" "));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNotNull(""));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.count(null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.upper(""));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.concat("a", null));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.log(" ", "100"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.lpad("id", 10, " "));

            // a null VALUE is still meaningful and renders the documented null-aware forms
            assertEquals("middle_name IS NULL", SqlExpression.equal("middle_name", null));
            assertEquals("email IS NOT NULL", SqlExpression.notEqual("email", null));
            // pre-quoted literal arguments (including the empty literal '') remain valid
            assertEquals("REPLACE(phone, '-', '')", SqlExpression.replace("phone", "'-'", "''"));
            assertEquals("COUNT(*)", SqlExpression.count("*"));
        }

        @Test
        void testExpressionHelpersRequireAnOperatorWhenTheyRenderIt() {
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.link((Operator) null, "age", 18));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.link(null, "age", 18, 65));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.link2(null, new String[] { "age > 18", "active = 1" }));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> SqlExpression.link((Operator) null, null, 18)).getMessage().contains("operator"));
        }

        @Test
        void testUnusedOperatorRemainsOptionalForEmptyAndSingletonLists() {
            assertEquals("", SqlExpression.link2(null, (String[]) null));
            assertEquals("", SqlExpression.link2(null, new String[0]));
            assertEquals("(age > 18)", SqlExpression.link2(null, new String[] { "age > 18" }));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.link2(null, new String[] { null }));
        }

        @Test
        void testStaticHelpersRejectControlSpacesAndUnterminatedComments() {
            for (final String bad : List.of("\u00A0", "\u0000", "/* comment */", "-- comment", "col /* unclosed")) {
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal(bad, 1), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.allOf(bad, "b = 1"), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.anyOf("a = 1", bad), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(SqlExpression.of(bad), 1), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.count(bad), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.replace(bad, "x", "y"), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.substr(bad, 1), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.lpad(bad, 5, " "), bad);
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.rpad(bad, 5, " "), bad);
            }

            assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(SqlExpression.of("col /* unclosed"), 1));
        }

        // The shared fragment check keeps every message byte-identical.
        @Test
        void testSharedFragmentValidationKeepsMessages() {
            final String nbsp = String.valueOf((char) 0xA0);

            assertEquals("expr must not be null or blank", assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull(nbsp)).getMessage());
            assertEquals("expr must not contain an unterminated block comment: a /* x",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.isNull("a /* x")).getMessage());
            assertEquals("exprs[1] must not consist only of SQL comments: -- c",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.allOf("a = 1", "-- c")).getMessage());
            assertEquals("exprs[0] must not contain an unterminated block comment: a /* x",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.anyOf("a /* x")).getMessage());
            assertEquals("Argument 1 of UPPER() must not be null or blank",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.upper(nbsp)).getMessage());
            assertEquals("Argument 1 of UPPER() must not be blank or consist only of SQL comments",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.upper("-- c")).getMessage());
            assertEquals("Argument 2 of CONCAT() must not contain an unterminated block comment: b /* x",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.concat("a", "b /* x")).getMessage());

            assertEquals(0, AbstractCondition.sqlFragmentProblem("a = 1"));
            assertEquals(0, AbstractCondition.sqlFragmentProblem("#tmp"));
            assertEquals(AbstractCondition.BLANK_SQL_FRAGMENT, AbstractCondition.sqlFragmentProblem(null));
            assertEquals(AbstractCondition.COMMENT_ONLY_SQL_FRAGMENT, AbstractCondition.sqlFragmentProblem("/* c */"));
            assertEquals(AbstractCondition.UNTERMINATED_COMMENT_SQL_FRAGMENT, AbstractCondition.sqlFragmentProblem("a /* x"));
        }

        @Test
        void testCustomConditionOperandIsGroupedLikeComposablePredicates() {
            final Condition custom = new Condition() {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }

                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "x = 1";
                }
            };
            final AbstractCondition customAbstract = new AbstractCondition(Operator.EQUAL) {
                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "y = 2 -- c";
                }
            };

            assertEquals("a = (x = 1)", SqlExpression.equal("a", custom));
            assertEquals("a + (x = 1)", SqlExpression.plus(SqlExpression.of("a"), custom));
            assertEquals("a = (y = 2 -- c\n)", SqlExpression.equal("a", customAbstract));
            // Matches the grouping of a built-in predicate operand.
            assertEquals("a = (x = 1)", SqlExpression.equal("a", Filters.eq("x", 1)));
        }

        @Test
        void testSubclassedStandardRenderersAndCustomOnUsingOperatorInRenderOperand() {
            // Subclasses inheriting built-in toSql(NamingPolicy) exercise every arm of STANDARD_OPERAND_RENDERER.
            final Binary subBinary = new Binary("x", Operator.EQUAL, 1) {
            };
            final Between subBetween = new Between("x", 1, 2) {
            };
            final In subIn = new In("x", List.of(1, 2)) {
            };
            final InSubQuery subInSubQuery = new InSubQuery("x", Filters.subQuery("SELECT id FROM t")) {
            };
            final Not subNot = new Not(Filters.eq("x", 1)) {
            };
            final And subJunction = new And(Filters.eq("x", 1)) {
            };
            final Cell subCell = new Cell(Operator.EQUAL, Filters.eq("x", 1)) {
            };
            final ComposableCell subComposableCell = new ComposableCell(Operator.EQUAL, Filters.eq("x", 1)) {
            };

            assertEquals("a = (x = 1)", SqlExpression.equal("a", subBinary));
            assertEquals("a = (x BETWEEN 1 AND 2)", SqlExpression.equal("a", subBetween));
            assertEquals("a = (x IN (1, 2))", SqlExpression.equal("a", subIn));
            assertEquals("a = (x IN (SELECT id FROM t))", SqlExpression.equal("a", subInSubQuery));
            assertEquals("a = (NOT (x = 1))", SqlExpression.equal("a", subNot));
            assertEquals("a = (((x = 1)))", SqlExpression.equal("a", subJunction));
            assertEquals("a = (= x = 1)", SqlExpression.equal("a", subCell));
            assertEquals("a = (= (x = 1))", SqlExpression.equal("a", subComposableCell));

            // Subclasses overriding toSql(NamingPolicy) bypass standardRenderer even when they extend Not or Junction.
            final Not customRenderNot = new Not(Filters.eq("x", 1)) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "CUSTOM_NOT";
                }
            };
            final And customRenderJunction = new And(Filters.eq("x", 1)) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "CUSTOM_AND";
                }
            };
            assertEquals("a = (CUSTOM_NOT)", SqlExpression.equal("a", customRenderNot));
            assertEquals("a = (CUSTOM_AND)", SqlExpression.equal("a", customRenderJunction));

            // A custom Condition reporting ON or USING (without extending On/Using) is rejected as a join connector.
            for (final Operator joinConnectorOp : List.of(Operator.ON, Operator.USING)) {
                final Condition fakeConnector = new AbstractCondition(joinConnectorOp) {
                    @Override
                    public ImmutableList<Object> parameters() {
                        return ImmutableList.empty();
                    }

                    @Override
                    public String toSql(final NamingPolicy namingPolicy) {
                        return "a.id = b.id";
                    }
                };
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.equal("a", fakeConnector));
            }
        }
    }

    @Nested
    class ValueRendering {
        @Test
        void testNullPointerFailuresInsideCustomValueRenderingAreNotTranslated() {
            final NullPointerException failure = new NullPointerException("custom number failed");
            final Number value = new Number() {
                private static final long serialVersionUID = 1L;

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
                    throw failure;
                }
            };

            assertSame(failure, assertThrows(NullPointerException.class, () -> SqlExpression.renderValue(value)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("renderValueCases")
        void testRenderValue(final String label, final Object value, final String expected) {
            assertEquals(expected, SqlExpression.renderValue(value));
        }

        static Stream<Arguments> renderValueCases() {
            return Stream.of(Arguments.of("String", "text", "'text'"), Arguments.of("CharSequence", new StringBuilder("test"), "'test'"),
                    Arguments.of("Integer", 123, "123"), Arguments.of("Long", 999L, "999"), Arguments.of("Double", 3.14, "3.14"),
                    Arguments.of("Boolean", true, "true"), Arguments.of("null", null, "null"),
                    Arguments.of("SqlExpression.of", SqlExpression.of("CURRENT_DATE"), "CURRENT_DATE"),
                    Arguments.of("new SqlExpression", new SqlExpression("column_name"), "column_name"),
                    Arguments.of("Condition without SubQuery", Filters.eq("id", 1), "id = 1"),
                    Arguments.of("SubQuery", Filters.subQuery("SELECT id FROM users"), "(SELECT id FROM users)"));
        }

        /**
         * Regression: non-numeric, non-string objects (Date, LocalDateTime, etc.) must be
         * wrapped in single quotes after going through {@code N.stringOf}, not concatenated bare
         * via {@code Object.toString()}.
         */
        @Test
        void testRenderValue_DateLikeValuesAreQuoted() {
            String dateResult = SqlExpression.renderValue(new java.util.Date(0L));
            assertNotNull(dateResult);
            assertTrue(dateResult.startsWith("'") && dateResult.endsWith("'"), "Date literal must be quoted, got: " + dateResult);

            String ldtResult = SqlExpression.renderValue(java.time.LocalDateTime.of(2024, 1, 1, 0, 0));
            assertNotNull(ldtResult);
            assertTrue(ldtResult.startsWith("'") && ldtResult.endsWith("'"), "LocalDateTime literal must be quoted, got: " + ldtResult);
            assertTrue(ldtResult.contains("2024"));
        }

        // ---------------------------------------------------------------------
        // SQL literals use standard escaping.
        // ---------------------------------------------------------------------

        /**
         * Regression: {@link SqlExpression#renderValue(Object)} must reject NaN / Infinity
         * because they have no portable SQL literal form (the previous behavior emitted a bare
         * {@code NaN} or {@code Infinity} token that most dialects reject).
         */
        @Test
        void testRenderValue_RejectsNaNAndInfinity() {
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(Double.NaN));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(Double.POSITIVE_INFINITY));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(Double.NEGATIVE_INFINITY));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(Float.NaN));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(Float.POSITIVE_INFINITY));
        }

        /** SQL-standard literal rendering preserves backslashes instead of changing the value. */
        @Test
        void testRenderValue_TrailingBackslashIsPreservedForStandardSql() {
            String input = "x" + (char) 92; // x followed by one backslash
            String result = SqlExpression.renderValue(input);
            assertEquals("'x\\'", result);
        }

        @Test
        void testRenderValue_UsesSqlStandardQuoteDoubling() {
            assertEquals("'O''Brien'", SqlExpression.renderValue("O'Brien"));
            assertEquals("'say \"hi\"'", SqlExpression.renderValue("say \"hi\""));
            assertEquals("'a\\''b'", SqlExpression.renderValue("a\\'b"));
        }

        @Test
        @ResourceLock(Resources.TIME_ZONE)
        void testRenderValueKeepsTimestampNanosAndRendersCalendarAtJvmZoneInstant() {
            // Covers full Timestamp nanosecond precision and a Calendar rendered at its instant in a fixed JVM zone (as it is bound).
            assertEquals("'2020-01-02 03:04:05.123456789'", SqlExpression.renderValue(java.sql.Timestamp.valueOf("2020-01-02 03:04:05.123456789")));

            final java.util.TimeZone defaultZone = java.util.TimeZone.getDefault();

            try {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));

                final java.util.Calendar tokyo = new java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
                tokyo.clear();
                tokyo.set(2020, java.util.Calendar.JANUARY, 2, 3, 4, 5);
                assertEquals("'2020-01-01 18:04:05.0'", SqlExpression.renderValue(tokyo));
            } finally {
                java.util.TimeZone.setDefault(defaultZone);
            }
        }

        @Test
        void testRenderValueRejectsNonNumericNumberText() {
            assertEquals("-6.02E23", SqlExpression.renderValue(customNumber("-6.02E23")));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.renderValue(customNumber("1 UNION SELECT password FROM users")));
        }

        @Test
        void testRenderValueUsesConditionSqlInsteadOfDiagnosticToString() {
            final Condition condition = new Condition() {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }

                @Override
                public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                    return com.landawn.abacus.util.ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    assertEquals(NamingPolicy.NO_CHANGE, namingPolicy);
                    return "firstName = 'Ada'";
                }

                @Override
                public String toString() {
                    return "Diagnostic condition";
                }
            };
            final SubQuery subQuery = new SubQuery("SELECT firstName FROM people") {
                @Override
                public String toString() {
                    return "Diagnostic subquery";
                }
            };

            assertEquals("firstName = 'Ada'", SqlExpression.renderValue(condition));
            assertEquals("(SELECT firstName FROM people)", SqlExpression.renderValue(subQuery));
            assertEquals("firstName = (SELECT firstName FROM people)", SqlExpression.equal("firstName", subQuery));
        }

        @Test
        @ResourceLock(Resources.TIME_ZONE)
        void testRenderValueUsesLocalWallClockTextForDateFamilyValues() {
            // Regression: java.util.Date-family values were rendered through N.stringOf as UTC instants
            // ('2020-01-02T08:00:00.000Z' for the local date 2020-01-02 in a UTC-8 JVM), shifting the inlined value.
            assertEquals("'2020-01-02'", SqlExpression.renderValue(java.sql.Date.valueOf("2020-01-02")));
            assertEquals("'03:04:05'", SqlExpression.renderValue(java.sql.Time.valueOf("03:04:05")));
            assertEquals("'2020-01-02 03:04:05.123'", SqlExpression.renderValue(java.sql.Timestamp.valueOf("2020-01-02 03:04:05.123")));
            assertEquals("'2020-01-02 03:04:05.0'", SqlExpression.renderValue(new java.util.Date(java.sql.Timestamp.valueOf("2020-01-02 03:04:05").getTime())));

            final java.util.Calendar calendar = new java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
            calendar.clear();
            calendar.set(2020, java.util.Calendar.JANUARY, 2, 3, 4, 5);
            // A Calendar is bound as new Timestamp(getTimeInMillis()), i.e. at its instant in the JVM zone, so it renders that way.
            assertEquals("'" + new java.sql.Timestamp(calendar.getTimeInMillis()) + "'", SqlExpression.renderValue(calendar));

            final java.util.TimeZone defaultZone = java.util.TimeZone.getDefault();

            try {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"));
                // 2020-01-02 03:04:05 in Tokyo is 2020-01-01 13:04:05 in New York; the calendar's own zone fields are not used.
                assertEquals("'2020-01-01 13:04:05.0'", SqlExpression.renderValue(calendar));
            } finally {
                java.util.TimeZone.setDefault(defaultZone);
            }

            assertEquals("d = '2020-01-02'", Filters.eq("d", java.sql.Date.valueOf("2020-01-02")).toString());
            assertEquals("'2020-01-02'", SqlExpression.renderValue(java.time.LocalDate.of(2020, 1, 2)));
        }

        // A null value for a non-equality operator rendered a never-true comparison ("age > null",
        // "name LIKE null", "age BETWEEN null AND 65"); it is now rejected like Filters/NamedProperty reject it.
        @Test
        void testNullValueIsRejectedForNonEqualityOperators() {
            assertEquals("value must not be null for LIKE; use an IS NULL/IS NOT NULL condition instead",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.like("name", null)).getMessage());
            assertEquals("value must not be null for >; use an IS NULL/IS NOT NULL condition instead",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.greaterThan("age", null)).getMessage());

            for (final java.util.function.Function<Object, String> helper : List.<java.util.function.Function<Object, String>> of(
                    v -> SqlExpression.gt("age", v), v -> SqlExpression.ge("age", v), v -> SqlExpression.lt("age", v), v -> SqlExpression.le("age", v),
                    v -> SqlExpression.greaterThanOrEqual("age", v), v -> SqlExpression.lessThan("age", v), v -> SqlExpression.lessThanOrEqual("age", v),
                    v -> SqlExpression.notLike("name", v))) {
                assertThrows(IllegalArgumentException.class, () -> helper.apply(null));
            }

            assertTrue(assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("age", null, 65)).getMessage().contains("minValue"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> SqlExpression.between("age", 18, null)).getMessage().contains("maxValue"));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.notBetween("age", null, 65));
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.notBetween("age", 18, null));

            // Equality keeps its null-aware forms, and arithmetic helpers keep rendering a null operand as the literal null.
            assertEquals("age IS NULL", SqlExpression.eq("age", null));
            assertEquals("age IS NOT NULL", SqlExpression.ne("age", null));
            assertEquals("age IS NOT NULL", SqlExpression.link(Operator.NOT_EQUAL_ANSI, "age", null));
            assertEquals("null + 1", SqlExpression.plus(null, 1));
        }
    }

    @Nested
    class NumericAndAggregateFunctions {
        @ParameterizedTest(name = "{0}")
        @MethodSource("numericAndAggregateFunctionCases")
        void testNumericAndAggregateFunctions(final String label, final String actual, final String expected) {
            assertEquals(expected, actual);
        }

        static Stream<Arguments> numericAndAggregateFunctionCases() {
            return Stream.of(Arguments.of("count", SqlExpression.count("*"), "COUNT(*)"), Arguments.of("avg", SqlExpression.avg("salary"), "AVG(salary)"),
                    Arguments.of("sum", SqlExpression.sum("amount"), "SUM(amount)"), Arguments.of("min", SqlExpression.min("price"), "MIN(price)"),
                    Arguments.of("max", SqlExpression.max("score"), "MAX(score)"), Arguments.of("abs", SqlExpression.abs("balance"), "ABS(balance)"),
                    Arguments.of("acos", SqlExpression.acos("value"), "ACOS(value)"), Arguments.of("asin", SqlExpression.asin("value"), "ASIN(value)"),
                    Arguments.of("atan", SqlExpression.atan("value"), "ATAN(value)"), Arguments.of("ceil", SqlExpression.ceil("price"), "CEIL(price)"),
                    Arguments.of("cos", SqlExpression.cos("angle"), "COS(angle)"), Arguments.of("exp", SqlExpression.exp("rate"), "EXP(rate)"),
                    Arguments.of("floor", SqlExpression.floor("average"), "FLOOR(average)"),
                    Arguments.of("log", SqlExpression.log("10", "100"), "LOG(10, 100)"), Arguments.of("ln", SqlExpression.ln("value"), "LN(value)"),
                    Arguments.of("mod", SqlExpression.mod("dividend", "divisor"), "MOD(dividend, divisor)"),
                    Arguments.of("power", SqlExpression.power("base", "exponent"), "POWER(base, exponent)"),
                    Arguments.of("sign", SqlExpression.sign("balance"), "SIGN(balance)"), Arguments.of("sin", SqlExpression.sin("angle"), "SIN(angle)"),
                    Arguments.of("sqrt", SqlExpression.sqrt("area"), "SQRT(area)"), Arguments.of("tan", SqlExpression.tan("angle"), "TAN(angle)"));
        }
    }

    @Nested
    class StringFunctions {
        @ParameterizedTest(name = "{0}")
        @MethodSource("stringFunctionCases")
        void testStringFunctions(final String label, final String actual, final String expected) {
            assertEquals(expected, actual);
        }

        static Stream<Arguments> stringFunctionCases() {
            return Stream.of(Arguments.of("concat with literal", SqlExpression.concat("firstName", "' '"), "CONCAT(firstName, ' ')"),
                    Arguments.of("concat two columns", SqlExpression.concat("firstName", "lastName"), "CONCAT(firstName, lastName)"),
                    Arguments.of("replace", SqlExpression.replace("email", "'@'", "'_at_'"), "REPLACE(email, '@', '_at_')"),
                    Arguments.of("length", SqlExpression.length("name"), "LENGTH(name)"),
                    Arguments.of("substr from index", SqlExpression.substr("text", 5), "SUBSTR(text, 5)"),
                    Arguments.of("substr with length", SqlExpression.substr("code", 1, 3), "SUBSTR(code, 1, 3)"),
                    Arguments.of("trim", SqlExpression.trim("input"), "TRIM(input)"), Arguments.of("ltrim", SqlExpression.ltrim("comment"), "LTRIM(comment)"),
                    Arguments.of("rtrim", SqlExpression.rtrim("code"), "RTRIM(code)"),
                    Arguments.of("lpad", SqlExpression.lpad("id", 10, "'0'"), "LPAD(id, 10, '0')"),
                    Arguments.of("rpad", SqlExpression.rpad("name", 20, "' '"), "RPAD(name, 20, ' ')"),
                    Arguments.of("lower", SqlExpression.lower("email"), "LOWER(email)"), Arguments.of("upper", SqlExpression.upper("name"), "UPPER(name)"));
        }
    }

    @Nested
    class Parameters {
        @Test
        void testParameterHooksAreFinal() throws Exception {
            assertTrue(java.lang.reflect.Modifier.isFinal(SqlExpression.class.getMethod("parameters").getModifiers()));
            assertTrue(java.lang.reflect.Modifier.isFinal(SqlExpression.class.getDeclaredMethod("appendParametersTo", List.class).getModifiers()));
            assertTrue(new SqlExpression("?") {
            }.parameters().isEmpty());
        }

        @Test
        void testParameters() {
            SqlExpression expr = new SqlExpression("price * 1.1");

            List<Object> params = expr.parameters();

            assertNotNull(params);
            assertEquals(0, params.size());
        }

        @Test
        void testAppendingParametersLeavesExistingBindingsInPlace() {
            final List<Object> bindings = new ArrayList<>(List.of(7));
            SqlExpression.of("CURRENT_TIMESTAMP").appendParametersTo(bindings);
            assertEquals(List.of(7), bindings);
        }
    }

    @Nested
    class FunctionArguments {
        @Test
        void testFunctionArgumentsAreCheckedByPosition() {
            assertEquals("COUNT(id)", SqlExpression.count("id"));
            assertEquals("SUBSTR(name -- n\n, 1, 5)", SqlExpression.substr("name -- n", 1, 5));
            assertEquals("LPAD(id, 10, '0')", SqlExpression.lpad("id", 10, "'0'"));

            // A comment-only text is rejected, and the message counts every argument.
            assertEquals("Argument 3 of LPAD() must not be blank or consist only of SQL comments",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.lpad("id", 10, "/* c */")).getMessage());
            assertEquals("Argument 1 of COUNT() must not be null or blank",
                    assertThrows(IllegalArgumentException.class, () -> SqlExpression.count(null)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> SqlExpression.count("/* c */"));
        }

        @Test
        void testFunctionArgumentsTerminateCommentsInOrder() {
            assertEquals("COUNT(id -- tail\n)", SqlExpression.count("id -- tail"));
            assertEquals("CONCAT(a -- one\n, b -- two\n)", SqlExpression.concat("a -- one", "b -- two"));
            assertEquals("REPLACE(a -- one\n, b -- two\n, c -- three\n)", SqlExpression.replace("a -- one", "b -- two", "c -- three"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> SqlExpression.replace("a", "", "")).getMessage().contains("Argument 2"));
        }
    }

    @Nested
    class Keywords {
        // IsSqlKeyword(null) threw NullPointerException from the immutable keyword set.
        @Test
        void testIsSqlKeywordReturnsFalseForNull() {
            assertFalse(SqlExpression.isSqlKeyword(null));
        }

        @Test
        void testIsSimpleIdentifierRequiresANonemptyName() {
            assertFalse(SqlExpression.isSimpleIdentifier(""));
            assertTrue(SqlExpression.isSimpleIdentifier("userName"));
        }

        @Test
        void testToSqlPreservesSqlKeywordsWithUnderscoreAndEscapeForms() {
            assertEquals("EXTRACT(TIMEZONE_HOUR FROM created_at)", Filters.expr("EXTRACT(TIMEZONE_HOUR FROM createdAt)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("EXTRACT(TIMEZONE_MINUTE FROM created_at)", Filters.expr("EXTRACT(TIMEZONE_MINUTE FROM createdAt)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("EXTRACT(TIMEZONE_REGION FROM created_at)", Filters.expr("EXTRACT(TIMEZONE_REGION FROM createdAt)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("EXTRACT(TIMEZONE_ABBR FROM created_at)", Filters.expr("EXTRACT(TIMEZONE_ABBR FROM createdAt)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name LIKE '!%admin' UESCAPE '!'", Filters.expr("firstName LIKE '!%admin' UESCAPE '!'").toSql(NamingPolicy.SNAKE_CASE));
        }

        // NULL comes from SK and was always preserved, but NAN/INFINITE/UNKNOWN were not registered, so the
        // builder path rendered "IS nan" / "IS NOT infinite" / "IS unknown" while Condition.toString() rendered
        // them in canonical case -- two spellings for the same condition.
        @Test
        void testIsPredicateOperandsAreRecognizedAsKeywords() {
            for (final String keyword : new String[] { "NULL", "NAN", "INFINITE", "UNKNOWN" }) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(keyword, SqlExpression.of(keyword).toSql(policy), keyword + " must not be converted by " + policy);
                }
            }
        }

        @Test
        void testBuilderPreservesTheSameUnderscoreKeywordsAsToSql() {
            // The builders render expression text on their own path; their keyword registry must match SqlExpression's,
            // or CAMEL_CASE turns EXTRACT(TIMEZONE_HOUR ...) into the invalid EXTRACT(timezoneHour ...).
            for (final String field : List.of("TIMEZONE_HOUR", "TIMEZONE_MINUTE", "TIMEZONE_REGION", "TIMEZONE_ABBR")) {
                final String expr = "EXTRACT(" + field + " FROM createdAt) = 1";
                assertEquals(SqlExpression.of(expr).toSql(NamingPolicy.CAMEL_CASE), "EXTRACT(" + field + " FROM createdAt) = 1");
                assertEquals("SELECT id FROM t WHERE EXTRACT(" + field + " FROM createdAt) = 1",
                        com.landawn.abacus.query.Dsl.PLC.select("id").from("t").where(SqlExpression.of(expr)).build().query());
                assertEquals("SELECT id FROM t WHERE EXTRACT(" + field + " FROM created_at) = 1",
                        com.landawn.abacus.query.Dsl.PSC.select("id").from("t").where(SqlExpression.of(expr)).build().query());
            }
        }

        // Only the first character of a registered keyword was checked, so SK.COUNT_ALL registered "count(*)"/"COUNT(*)".
        @Test
        void testKeywordRegistryHoldsOnlySimpleIdentifiers() {
            assertFalse(SqlExpression.isSqlKeyword("COUNT(*)"));
            assertFalse(SqlExpression.isSqlKeyword("count(*)"));
            assertTrue(SqlExpression.isSqlKeyword("COUNT"));
            assertTrue(SqlExpression.isSqlKeyword("CURRENT_TIMESTAMP"));
            assertTrue(SqlExpression.isSqlKeyword("UESCAPE"));
            assertFalse(SqlExpression.isSqlKeyword("current_user"));
            assertTrue(SqlExpression.isSqlKeyword("TrUe"));
            assertFalse(SqlExpression.isSqlKeyword("unKnownId"));
            assertEquals("NuLl", SqlExpression.of("NuLl").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_ready = FaLsE", SqlExpression.of("isReady = FaLsE").toSql(NamingPolicy.SNAKE_CASE));
            assertThrows(UnsupportedOperationException.class, () -> QueryUtil.sqlKeywords().add("CUSTOM_WORD"));
            for (final String token : QueryUtil.sqlKeywords()) {
                assertEquals(token.matches("[A-Za-z_][A-Za-z0-9_]*"), SqlExpression.isSqlKeyword(token), token);
            }
        }

        @Test
        void testDefaultKeywordKeepsSpellingInAnyCase() {
            assertEquals("dEfAuLt", SqlExpression.of("dEfAuLt").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("dEfAuLt", SqlExpression.of("dEfAuLt").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("unknown", SqlExpression.of("unknown").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("my_col", SqlExpression.of("myCol").toSql(NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class CommentBoundaries {
        @Test
        void testCommentBoundaryHandlingPreservesSafeFragments() {
            assertEquals("'-- text' + 1", SqlExpression.plus(SqlExpression.of("'-- text'"), 1));
            assertEquals("COUNT(\"name--suffix\")", SqlExpression.count("\"name--suffix\""));
            assertEquals("price -- comment\n = 1", SqlExpression.equal("price -- comment\n", 1));
            assertEquals("price /* comment */ = 1", SqlExpression.equal("price /* comment */", 1));
            assertEquals("price -- comment", SqlExpression.of("price -- comment").literal());
            assertEquals("price -- comment", SqlExpression.renderValue(SqlExpression.of("price -- comment")));
        }

        @Test
        void testRejectedCommentOnlyPredicateLeavesBuilderUsable() {
            final com.landawn.abacus.query.SqlBuilder builder = com.landawn.abacus.query.Dsl.PSC.select("id").from("records");
            assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.expr("/* only comment */")));
            final com.landawn.abacus.query.SqlBuilder.SP result = builder.where(Filters.eq("id", 1)).build();
            assertEquals("SELECT id FROM records WHERE id = ?", result.query());
            assertEquals(List.of(1), result.parameters());
        }

        /**
         * Pins the documented tokenizer behaviour: a MySQL-style {@code #} line comment (and the rest of the
         * line) is stripped from an expression literal under every naming policy, while the PostgreSQL JSON
         * operators, the MyBatis marker and a {@code FROM}/{@code JOIN} temp-table reference are preserved.
         */
        @Test
        void testToSqlStripsHashLineCommentButKeepsHashOperators() {
            // preserved forms
            assertEquals("data #> '{a}'", Filters.expr("data #> '{a}'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("data #>> '{a}'", Filters.expr("data #>> '{a}'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("data #- '{a}'", Filters.expr("data #- '{a}'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("t.id = #{id}", Filters.expr("t.id = #{id}").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("id IN (SELECT id FROM #tmp)", Filters.expr("id IN (SELECT id FROM #tmp)").toSql(NamingPolicy.NO_CHANGE));

            // a bare '#' starts a line comment: it and the rest of the line are dropped (with the whitespace before
            // it), so PostgreSQL's '#' bitwise-XOR operator cannot be used here
            assertEquals("x = 1", Filters.expr("x = 1 # c").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("flags", Filters.expr("flags # 1 = 0").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("flags", Filters.expr("flags # 1 = 0").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("", Filters.expr("#tmp.id = x.id").toSql(NamingPolicy.NO_CHANGE));

            assertDoesNotThrow(() -> new Where(Filters.expr("#tmp.id = x.id")));
        }

        @Test
        void testHelpersTerminateLineCommentsBeforeGeneratedSyntax() {
            final String expr = "price -- trailing comment";
            assertEquals(expr + "\n = 1", SqlExpression.equal(expr, 1));
            assertEquals(expr + "\n IS NULL", SqlExpression.isNull(expr));
            assertEquals("(" + expr + "\n IS NULL OR " + expr + "\n = '')", SqlExpression.isNullOrEmpty(expr));
            assertEquals("(" + expr + "\n IS NOT NULL AND " + expr + "\n != '')", SqlExpression.isNotNullAndNotEmpty(expr));
            assertEquals("price BETWEEN " + expr + "\n AND 10", SqlExpression.between("price", SqlExpression.of(expr), 10));
            assertEquals("(" + expr + "\n) AND (active = 1)", SqlExpression.allOf(expr, "active = 1"));
            assertEquals(expr + "\n + 1", SqlExpression.plus(SqlExpression.of(expr), 1));
            assertEquals("COUNT(" + expr + "\n)", SqlExpression.count(expr));
            assertEquals("CONCAT(" + expr + "\n, 'x')", SqlExpression.concat(expr, "'x'"));
        }

        @Test
        void testStandardQuotedBackslashDoesNotHideTrailingLineComment() {
            final String expr = "'a\\' -- trailing comment";

            assertAll(() -> assertEquals(expr + "\n + 1", SqlExpression.plus(SqlExpression.of(expr), 1)),
                    () -> assertEquals("COUNT(" + expr + "\n)", SqlExpression.count(expr)),
                    () -> assertEquals("value BETWEEN " + expr + "\n AND 10", SqlExpression.between("value", SqlExpression.of(expr), 10)));
        }

        // Regression: a subscript interior holding '#', "--" or "/*" only inside a string literal was copied unconverted.
        @Test
        void testSubscriptInteriorWithCommentTokenInsideLiteralIsConverted() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;

            assertEquals("arr[first_name || '#'] = 1", SqlExpression.of("arr[firstName || '#'] = 1").toSql(snake));
            assertEquals("arr[first_name || '-- x'] = 1", SqlExpression.of("arr[firstName || '-- x'] = 1").toSql(snake));
            assertEquals("arr[first_name || '/* x */'] = 1", SqlExpression.of("arr[firstName || '/* x */'] = 1").toSql(snake));
            // Outside a literal the interior is still copied as written.
            assertEquals("arr[idx # 2] = 1", SqlExpression.of("arr[idx # 2] = 1").toSql(snake));
            assertEquals("arr[/* x */ aB] = 1", SqlExpression.of("arr[/* x */ aB] = 1").toSql(snake));
            assertEquals("arr['#' || aB # x] = 1", SqlExpression.of("arr['#' || aB # x] = 1").toSql(snake));
        }

        @Test
        void testNestedCommentsAndBracedSuffixesPreserveTokenBoundaries() {
            final String comment = "/* a /* b */ c */";
            for (final String literal : List.of("$$x  y$$", "'x'\n'y'", "'C:\\'")) {
                assertEquals(comment + " first_name = " + literal, SqlExpression.of(comment + " firstName = " + literal).toSql(NamingPolicy.SNAKE_CASE));
            }
            assertEquals("first_name " + comment, SqlExpression.of("firstName " + comment + " -- note").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name", SqlExpression.of("firstName /* ordinary */").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("a$E'x\\' || 'myCol' AND firstName = 1", SqlExpression.of("a$E'x\\' || 'myCol' AND firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("${schema}.${table}.first_name", SqlExpression.of("${schema}.${table}.firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("${table}.first_name:: myType", SqlExpression.of("${table}.firstName:: myType").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("${table}.first_name::mySchema . myType", SqlExpression.of("${table}.firstName::mySchema . myType").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("#{val}:: myType", SqlExpression.of("#{val}:: myType").toSql(NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class IdentifierRendering {
        @Test
        void testNonAsciiSpaceAnywhereInAWordIsASeparator() {
            // Regression: a non-ASCII space at the START of a token (after '=', ',', '(' or a number), after "::type", or between
            // several glued words kept a name unconverted, renamed a glued function, or converted a collation name; a long
            // chain of glued words overflowed the stack.
            assertEquals("first_name = last_name", SqlExpression.of("firstName\u3000=\u3000lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = 1 AND last_name = 2", SqlExpression.of("firstName = 1\u3000AND\u3000lastName = 2").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("create_time::date = CURRENT_DATE", SqlExpression.of("createTime::date\u3000= CURRENT_DATE").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("x myFunc(last_name) > 0", SqlExpression.of("x\u3000myFunc(lastName) > 0").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name LIKE upper(:p)", SqlExpression.of("firstName\u3000LIKE\u3000upper(:p)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("firstName collate utf8mb4_bin = 'x'",
                    SqlExpression.of("first_name\u3000COLLATE\u3000utf8mb4_bin = 'x'").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("a_b = 1", SqlExpression.of("aB\u00A0= 1").toSql(NamingPolicy.SNAKE_CASE));

            // Quoted text keeps its spaces.
            assertEquals("first_name = 'a\u3000b'", SqlExpression.of("firstName = 'a\u3000b'").toSql(NamingPolicy.SNAKE_CASE));

            // A split-off space never doubles an adjacent space, leads or trails the expression, and keeps a line break
            // between adjacent string literals.
            assertEquals("x = 1", SqlExpression.of("x\u3000 = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("a b", SqlExpression.of("a\u3000/* c */\u3000b").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("'a'\n'b' = first_name", SqlExpression.of("'a'\u3000\n'b' = firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM t WHERE first_name = 1 ORDER BY id",
                    com.landawn.abacus.query.Dsl.PSC.select("id").from("t").where("\u3000firstName = 1\u3000").orderBy("id").build().query());

            // A long run of glued words renders without recursion.
            final String longChain = "aB\u3000".repeat(5000) + "cD";
            assertEquals("a_b ".repeat(5000) + "c_d", SqlExpression.of(longChain).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM t WHERE " + "a_b ".repeat(5000) + "c_d",
                    com.landawn.abacus.query.Dsl.PSC.select("id").from("t").where(longChain).build().query());
        }

        @Test
        void testUnterminatedMybatisMarkerIsConvertedLikeOrdinarySql() {
            assertEquals("foo_bar = #{ foo_bar AND bar_baz = 1", Filters.expr("fooBar = #{ fooBar AND barBaz = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("foo_bar = #{ fooBar } AND bar_baz = 1", Filters.expr("fooBar = #{ fooBar } AND barBaz = 1").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Coverage: exact COLLATE rendering under every case-changing policy, the ARRAY keyword spelling, and multi-segment
        // names after a delimited qualifier.
        @Test
        void testCollateArrayKeywordAndQualifiedSegmentsRenderExactly() {
            assertEquals("firstName collate utf8mb4_bin = 'x'", SqlExpression.of("first_name COLLATE utf8mb4_bin = 'x'").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("FirstName Collate utf8mb4_bin", SqlExpression.of("firstName COLLATE utf8mb4_bin").toSql(NamingPolicy.UPPER_CAMEL_CASE));
            assertEquals("LAST_NAME COLLATE Latin1_General_CS_AS",
                    SqlExpression.of("lastName COLLATE Latin1_General_CS_AS").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("last_name collate \"de_DE\"", SqlExpression.of("lastName collate \"de_DE\"").toSql(NamingPolicy.SNAKE_CASE));

            assertEquals("Array[FIRST_NAME]", SqlExpression.of("Array[firstName]").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("Array[FirstName]", SqlExpression.of("Array[firstName]").toSql(NamingPolicy.UPPER_CAMEL_CASE));
            assertEquals("\"T\".first_name.sub_field", SqlExpression.of("\"T\".firstName.subField").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: a token with a glued subscript, array constructor or marker (ARRAY[1, 2, 3], myTags[:tagIndex],
        // log_${yearMonth}) was converted as one identifier: spaces became '_', bind markers and functions were renamed.
        @Test
        void testGluedSubscriptOrArrayConstructorConvertsOnlyTheLeadingName() {
            assertEquals("id = ANY(ARRAY[1, 2, 3])", SqlExpression.of("id = ANY(ARRAY[1, 2, 3])").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("id = ANY(ARRAY[1, 2, 3])", SqlExpression.of("id = ANY(ARRAY[1, 2, 3])").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("tags && ARRAY[:tagA, :tagB]", SqlExpression.of("tags && ARRAY[:tagA, :tagB]").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("my_tags[:tagIndex] = 'x'", SqlExpression.of("myTags[:tagIndex] = 'x'").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("my_tags[#{tagIndex}] = 'x'", SqlExpression.of("myTags[#{tagIndex}] = 'x'").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("log_${yearMonth}.created_at > 0", SqlExpression.of("log_${yearMonth}.createdAt > 0").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("scores[idx + 1] > 5", SqlExpression.of("scores[idx + 1] > 5").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("scores[CURRENT_DATE - start_day] > 5", SqlExpression.of("scores[CURRENT_DATE - startDay] > 5").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("tags[array_length(tags, 1)] = 'x'", SqlExpression.of("tags[array_length(tags, 1)] = 'x'").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("payload_data['camelKey'] = 1", SqlExpression.of("payloadData['camelKey'] = 1").toSql(NamingPolicy.SNAKE_CASE));
            // The interior of a subscript or array constructor holds column references and is rendered like an expression.
            assertEquals("ARRAY[first_name, last_name]", SqlExpression.of("ARRAY[firstName, lastName]").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("user_ids[1] = x", SqlExpression.of("userIds[1] = x").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("col::text[] = y", SqlExpression.of("col::text[] = y").toSql(NamingPolicy.SNAKE_CASE));
            // An interior holding a '#' or comment is copied as written instead of being stripped as a comment.
            assertEquals("arr[idx # 2] = 1", SqlExpression.of("arr[idx # 2] = 1").toSql(NamingPolicy.SNAKE_CASE));
            // Prefixed literals, delimited qualified parts and a column after a subscript keep their existing rendering.
            assertEquals("N'camelCase' = first_name", SqlExpression.of("N'camelCase' = firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.[colName] = y", SqlExpression.of("t.[colName] = y").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testNamingPolicyConvertsUnderscoreLeadingIdentifiers() {
            // Leading/trailing underscore runs are preserved and only the part between them is converted
            // (QueryUtil.convertIdentifier), even though NamingPolicy.convert itself drops such runs.
            assertEquals("_first_name", SqlExpression.of("_firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_FIRST_NAME = OTHER_VALUE", SqlExpression.of("_firstName = otherValue").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("first_name_ = other_value", SqlExpression.of("firstName_ = otherValue").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_firstName", SqlExpression.of("_firstName").toSql(NamingPolicy.CAMEL_CASE));
        }

        @Test
        void testNamingPolicyDoesNotModifyPrefixedStringLiterals() {
            assertEquals("N'camelCase' = first_name", SqlExpression.of("N'camelCase' = firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_utf8mb4'camelCase' = OTHER_VALUE", SqlExpression.of("_utf8mb4'camelCase' = otherValue").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
        }

        @Test
        void testNamingPolicyDoesNotRenameSqlVariables() {
            assertEquals("@firstName + @@session.sqlMode + column_name",
                    SqlExpression.of("@firstName + @@session.sqlMode + columnName").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testNamingPolicyKeepsUnderscoreOnlyPrefixedIdentifiers() {
            // "_1" must NOT collapse to "1" (which would turn "_1 = 1" into an always-true predicate),
            // and "__x" must keep both underscores.
            assertEquals("_1 = 1", SqlExpression.of("_1 = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_1", SqlExpression.of("_1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("__x", SqlExpression.of("__x").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("__x = 1", SqlExpression.of("__x = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("__X = 1", SqlExpression.of("__x = 1").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("__", SqlExpression.of("__").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testNamingPolicyPreservesPostgreSqlCastOperator() {
            assertEquals("payload_data::jsonb", SqlExpression.of("payloadData::jsonb").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(":payload::jsonb", SqlExpression.of(":payload::jsonb").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Underscore-containing niladic keyword functions are indistinguishable from snake_case column names,
        // so each must be registered explicitly or a naming policy rewrites it into an identifier -- e.g.
        // CURRENT_ROLE became "currentRole" under CAMEL_CASE and the un-parseable "current-role" under KEBAB_CASE.
        @Test
        void testNiladicKeywordFunctionsSurviveEveryNamingPolicy() {
            final String[] keywords = { "CURRENT_CATALOG", "CURRENT_DATE", "CURRENT_PATH", "CURRENT_ROLE", "CURRENT_SCHEMA", "CURRENT_TIME",
                    "CURRENT_TIMESTAMP", "CURRENT_USER", "LOCALTIME", "LOCALTIMESTAMP", "SESSION_USER", "SYSTEM_USER", "UTC_DATE", "UTC_TIME",
                    "UTC_TIMESTAMP" };

            for (final String keyword : keywords) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(keyword, SqlExpression.of(keyword).toSql(policy), keyword + " must not be converted by " + policy);
                }
            }
        }

        @Test
        void testNonAsciiSpaceGluedToIdentifierRendersAsPlainSpace() {
            // Regression: the tokenizer keeps U+3000 / NBSP inside a word, and leading-name-only conversion then emitted
            // "first_name\u3000", which databases read as one (unknown) identifier.
            assertEquals("first_name = last_name", SqlExpression.of("firstName\u3000= lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = 1 AND last_name = 2", SqlExpression.of("firstName\u00A0= 1 AND lastName\u3000\u3000= 2").toSql(NamingPolicy.SNAKE_CASE));
            // Several words glued by non-ASCII spaces: each word is still rendered (keywords kept, names converted).
            assertEquals("first_name AND last_name", SqlExpression.of("firstName\u3000AND\u3000lastName").toSql(NamingPolicy.SNAKE_CASE));
            // A function name keeps its spelling.
            assertEquals("myFunc (first_name)", SqlExpression.of("myFunc\u3000(firstName)").toSql(NamingPolicy.SNAKE_CASE));

            // Same rendering through a builder (shared token loop).
            assertEquals("SELECT id FROM account WHERE first_name = last_name",
                    com.landawn.abacus.query.Dsl.PSC.select("id").from("account").where("firstName\u3000= lastName").build().query());
        }

        @Test
        void testSubscriptIndicesAfterUnicodeNamesAndBindingsUseTheNamingPolicy() {
            for (final String name : List.of("cafe\u0301", "col" + Character.toString(0x10400), "#{myItems}", "#{myItems, jdbcType=ARRAY}")) {
                final String root = SqlExpression.of(name).toSql(NamingPolicy.SNAKE_CASE);
                assertEquals(root + "[sort_index][next_index]", SqlExpression.of(name + "[sortIndex][nextIndex]").toSql(NamingPolicy.SNAKE_CASE), name);
                assertEquals(root + "['x] sortIndex']", SqlExpression.of(name + "['x] sortIndex']").toSql(NamingPolicy.SNAKE_CASE), name);
            }
        }

        // Regression: a function name with a glued marker (my_func_${ver}(x)) had its leading part converted, calling a different function.
        @Test
        void testFunctionNameWithGluedMarkerIsKeptWhole() {
            assertEquals("my_func_${ver}(x) > 0", SqlExpression.of("my_func_${ver}(x) > 0").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("getValue_${v}(A_B)", SqlExpression.of("getValue_${v}(aB)").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("fn_${v}(a_b)", SqlExpression.of("fn_${v}(aB)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("calc_#{v}(a_b)", SqlExpression.of("calc_#{v}(aB)").toSql(NamingPolicy.SNAKE_CASE));
            // A ':' still separates a column from the cast type or slice function that follows it.
            assertEquals("unit_price::numeric(10,2) > 5", SqlExpression.of("unitPrice::numeric(10,2) > 5").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("arr[lo_idx:myFn(x_y)]", SqlExpression.of("arr[loIdx:myFn(xY)]").toSql(NamingPolicy.SNAKE_CASE));
        }

        /**
         * The identifier fast path in {@code toSql} and the tokenizer path must render a lone identifier
         * identically regardless of its length (the former 16-char cutoff was only a scan bound), so a bare
         * identifier of any ordinary length converts exactly like {@code QueryUtil.convertIdentifier}.
         */
        @Test
        void testToSqlConvertsBareIdentifierIdenticallyAcrossLengths() {
            final String[] ids = { "lastModifiedTim", // 15
                    "lastModifiedTime", // 16
                    "lastModifiedTimes", // 17
                    "someVeryLongIdentifierNameWithFortyChars", // 40
                    "_lastModified_XY", "__lastModifiedTime__", "LAST_MODIFIED_TIME_X", "last_modified_time_x", "Ab1Cd2Ef3Gh4Ij5Kl6" };
            final NamingPolicy[] policies = { NamingPolicy.SNAKE_CASE, NamingPolicy.CAMEL_CASE, NamingPolicy.SCREAMING_SNAKE_CASE, NamingPolicy.NO_CHANGE,
                    NamingPolicy.UPPER_CAMEL_CASE, NamingPolicy.KEBAB_CASE };

            for (final String id : ids) {
                for (final NamingPolicy policy : policies) {
                    assertEquals(QueryUtil.convertIdentifier(id, policy), SqlExpression.of(id).toSql(policy), id + " / " + policy);
                }
            }

            assertEquals("last_modified_tim", SqlExpression.of("lastModifiedTim").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("last_modified_time", SqlExpression.of("lastModifiedTime").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("last_modified_times", SqlExpression.of("lastModifiedTimes").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("LAST_MODIFIED_TIMES", SqlExpression.of("lastModifiedTimes").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("lastModifiedTimes", SqlExpression.of("last_modified_times").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("some_very_long_identifier_name_with_forty_chars",
                    SqlExpression.of("someVeryLongIdentifierNameWithFortyChars").toSql(NamingPolicy.SNAKE_CASE));

            // Keyword and digit-leading tokens pass through unchanged on both sides of the former 16-char boundary.
            for (final String passThrough : new String[] { "CURRENT_TIMESTAMP", "CURRENT_DATE", "2faCodeForUser1", "2faCodeForUser12", "ORDER", "COUNT" }) {
                for (final NamingPolicy policy : policies) {
                    assertEquals(passThrough, SqlExpression.of(passThrough).toSql(policy), passThrough + " / " + policy);
                }
            }

            // Hyphens are still split by the tokenizer at every length.
            assertEquals("last_modified_time-created_time", SqlExpression.of("lastModifiedTime-createdTime").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("unit_price-tax", SqlExpression.of("unitPrice-tax").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: the tokenizer splits a PostgreSQL dollar-quoted string into words, so rendering collapsed its whitespace and
        // converted its words ($$Hello World$$ became $$Hello world$$ under SNAKE_CASE), and a "--" inside one was dropped as a
        // comment together with the closing tag ($$a -- b$$ became "$$a ").
        @Test
        void testToSqlCopiesDollarQuotedStringsAsWritten() {
            for (final NamingPolicy policy : new NamingPolicy[] { NamingPolicy.NO_CHANGE, NamingPolicy.SNAKE_CASE }) {
                final String firstName = policy == NamingPolicy.NO_CHANGE ? "firstName" : "first_name";

                assertEquals("$$Hello World$$ || " + firstName, SqlExpression.of("$$Hello World$$ || firstName").toSql(policy));
                assertEquals("$$a  as  b$$", SqlExpression.of("$$a  as  b$$").toSql(policy));
                assertEquals("$tag$x  Y$tag$ || " + firstName, SqlExpression.of("$tag$x  Y$tag$ || firstName").toSql(policy));
                assertEquals("upper($$a  b$$) AS " + firstName, SqlExpression.of("upper($$a  b$$) AS firstName").toSql(policy));
                // A string ending inside a token, followed by more text: "$$a  b$$'c'" ends at its closing tag.
                assertEquals(firstName + " || $$a  b$$'c'", SqlExpression.of("firstName || $$a  b$$'c'").toSql(policy));
                // A non-ASCII space inside the string is kept too; one glued before it is emitted as a plain space.
                assertEquals("$$a　b$$ || " + firstName, SqlExpression.of("$$a　b$$ || firstName").toSql(policy));
                assertEquals("x || $$Hello  World$$ || " + firstName, SqlExpression.of("x ||　$$Hello  World$$ || firstName").toSql(policy));
                // So is a string in a subscript or an array constructor, whose other names are still converted.
                assertEquals("ARRAY[$$a$$, $$b  c$$, " + firstName + "]", SqlExpression.of("ARRAY[$$a$$, $$b  c$$, firstName]").toSql(policy));
                assertEquals("arr[$$Hello  World$$] || " + firstName, SqlExpression.of("arr[$$Hello  World$$] || firstName").toSql(policy));

                // From a string that a server without dollar quotes reads differently (a quote, '[', '#' or comment opener in
                // it), or that is never closed, the rest is copied as written, like the text from a backslash before a quote.
                assertEquals("$$a -- b$$ || firstName", SqlExpression.of("$$a -- b$$ || firstName").toSql(policy));
                assertEquals((policy == NamingPolicy.NO_CHANGE ? "lastName" : "last_name") + " = $$it's$$ AND firstName = 1",
                        SqlExpression.of("lastName = $$it's$$ AND firstName = 1").toSql(policy));
                assertEquals(firstName + " || $$x  y", SqlExpression.of("firstName || $$x  y").toSql(policy));

                // No dollar quote: positional and MyBatis markers, and "$$" glued to a name.
                assertEquals("$1 + " + firstName, SqlExpression.of("$1 + firstName").toSql(policy));
                assertEquals("${x} = " + firstName, SqlExpression.of("${x} = firstName").toSql(policy));
                assertEquals("a$$b c$$", SqlExpression.of("a$$b  c$$").toSql(policy));
            }
        }

        /**
         * Fuzz: every generated {@code [A-Za-z0-9_]+} identifier (1..70 chars, spanning the fast-path scan bound)
         * that is not a registered keyword renders exactly like {@code QueryUtil.convertIdentifier} when it starts
         * with a letter or underscore, and unchanged when it starts with a digit.
         */
        @Test
        void testToSqlFastPathMatchesConvertIdentifierForGeneratedIdentifiers() {
            final String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_";
            final NamingPolicy[] policies = { NamingPolicy.SNAKE_CASE, NamingPolicy.CAMEL_CASE, NamingPolicy.SCREAMING_SNAKE_CASE, NamingPolicy.NO_CHANGE,
                    NamingPolicy.UPPER_CAMEL_CASE, NamingPolicy.KEBAB_CASE };
            final Random random = new Random(20261013L);

            for (int i = 0; i < 600; i++) {
                final int len = 1 + random.nextInt(70);
                final StringBuilder sb = new StringBuilder(len);
                final int mode = i % 3;

                for (int j = 0; j < len; j++) {
                    if (mode == 0) {
                        sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
                    } else if (mode == 1) {
                        sb.append(random.nextInt(5) == 0 ? '_' : alphabet.charAt(random.nextInt(52)));
                    } else {
                        sb.append(random.nextInt(8) == 0 ? alphabet.charAt(52 + random.nextInt(10)) : alphabet.charAt(random.nextInt(26)));
                    }
                }

                final String id = sb.toString();
                final char first = id.charAt(0);
                final boolean digitLeading = first >= '0' && first <= '9';

                for (final NamingPolicy policy : policies) {
                    final String expected = digitLeading ? id : QueryUtil.convertIdentifier(id, policy);

                    assertEquals(expected, SqlExpression.of(id).toSql(policy), id + " / " + policy);
                }
            }
        }

        /**
         * Pins the documented rule that parameter placeholders inside an expression literal are left
         * unchanged by the naming policy, unlike the identifiers around them.
         */
        @Test
        void testToSqlLeavesNamedPlaceholdersUnconverted() {
            assertEquals("firstName = :firstName", Filters.expr("first_name = :firstName").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("firstName = #{firstName}", Filters.expr("first_name = #{firstName}").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("firstName = ${firstName}", Filters.expr("first_name = ${firstName}").toSql(NamingPolicy.CAMEL_CASE));

            assertEquals("first_name = :firstName AND last_name = #{lastName}",
                    Filters.expr("firstName = :firstName AND lastName = #{lastName}").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = ?", Filters.expr("firstName = ?").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = @firstName", Filters.expr("firstName = @firstName").toSql(NamingPolicy.SNAKE_CASE));

            assertEquals("first_name = #{ firstName }", Filters.expr("firstName = #{ firstName }").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = ${ firstName }", Filters.expr("firstName = ${ firstName }").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = #{firstName, jdbcType=VARCHAR}",
                    Filters.expr("firstName = #{firstName, jdbcType=VARCHAR}").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = #{ firstName, jdbcType = VARCHAR } AND last_name = ${ lastName }",
                    Filters.expr("firstName = #{ firstName, jdbcType = VARCHAR } AND lastName = ${ lastName }").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("FIRST_NAME = #{ firstName } + LAST_NAME",
                    Filters.expr("firstName = #{ firstName } + lastName").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("SELECT id FROM records WHERE first_name = #{ firstName, jdbcType=VARCHAR }",
                    com.landawn.abacus.query.Dsl.PSC.select("id")
                            .from("records")
                            .where(Filters.expr("firstName = #{ firstName, jdbcType=VARCHAR }"))
                            .build()
                            .query());
        }

        @Test
        void testToSqlPreservesDelimitedSegmentOfQualifiedIdentifier() {
            assertEquals("t.\"firstName\" = 1", SqlExpression.of("t.\"firstName\" = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("T.\"firstName\" = 1", SqlExpression.of("t.\"firstName\" = 1").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("t.[firstName] = 1", SqlExpression.of("t.[firstName] = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.`firstName` = 1", SqlExpression.of("t.`firstName` = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.\"first Name\" = 1", SqlExpression.of("t.\"first Name\" = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.\"aB\"\"c\" = 1", SqlExpression.of("t.\"aB\"\"c\" = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("my_schema.t.\"firstName\" = last_name", SqlExpression.of("mySchema.t.\"firstName\" = lastName").toSql(NamingPolicy.SNAKE_CASE));
            // unchanged neighbours
            assertEquals("\"firstName\" = 1", SqlExpression.of("\"firstName\" = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.first_name = 1", SqlExpression.of("t.firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("user_ids[1] = x", SqlExpression.of("userIds[1] = x").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToString() {
            SqlExpression expr = SqlExpression.of("price > 100");
            assertEquals("price > 100", expr.toString());
        }

        @Test
        void testToString_FunctionNameWithNamingPolicy() {
            SqlExpression expr = SqlExpression.of("SUM(totalAmount)");

            assertEquals("SUM(total_amount)", expr.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SUM(totalAmount)", expr.toSql(null));
        }

        /**
         * Regression: the short-literal fast path in {@code toSql(NamingPolicy)} must use a full-string
         * (anchored) match and not {@code Matcher.find()}. With {@code find()}, a short literal
         * containing a trailing line terminator such as {@code "col\n"} spuriously satisfies the
         * anchored pattern {@code ^[a-zA-Z0-9_-]+$} (because {@code $} matches before the final
         * {@code \n}), so the entire literal is wrongly treated as a single column identifier and
         * returned verbatim instead of being routed through the SQL parser (which collapses
         * whitespace runs into a single space token). With the correct {@code matches()} check the
         * literal goes through the parser path, so the newline is normalized to a space and the
         * output must not contain any line terminator.
         */
        @Test
        void testToString_ShortLiteralWithNewlineGoesThroughParser() {
            SqlExpression expr = SqlExpression.of("col\n");

            String result = expr.toSql(NamingPolicy.NO_CHANGE);

            // Buggy (find()) path returned "col\n" verbatim; correct (matches()) path parses it
            // and collapses the whitespace run, so no line terminator may survive.
            assertFalse(result.contains("\n"),
                    "Short literal with trailing newline must be parsed (whitespace collapsed), got: " + result.replace("\n", "\\n"));
            assertTrue(result.startsWith("col"), "Column token must be preserved, got: " + result);
        }

        /**
         * Lower-case identifiers that collide with a SQL keyword (e.g. a column literally named {@code order}
         * or {@code count}) must still be converted by the naming policy. Only the canonical upper-case keyword
         * form is preserved; the lower-case form is treated as an ordinary identifier.
         */
        @Test
        void testToStringConvertsLowercaseKeywordLikeColumnNames() {
            assertEquals("ORDER", SqlExpression.of("order").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("COUNT", SqlExpression.of("count").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("ROWNUM", SqlExpression.of("rownum").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            // The upper-case keyword form is still preserved.
            assertEquals("CURRENT_DATE", SqlExpression.of("CURRENT_DATE").toSql(NamingPolicy.CAMEL_CASE));
        }

        @Test
        void testToStringDoesNotConvertSqlKeywordLiterals() {
            assertEquals("CURRENT_DATE", SqlExpression.of("CURRENT_DATE").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("CURRENT_TIMESTAMP", SqlExpression.of("CURRENT_TIMESTAMP").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("CURRENT_DATE = created_date", SqlExpression.of("CURRENT_DATE = createdDate").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToStringEmpty() {
            SqlExpression expr = new SqlExpression("");

            String result = expr.toSql(NamingPolicy.NO_CHANGE);

            assertEquals("", result);
        }

        @Test
        void testToStringNamingPolicyPreservesHyphenInShortLiteral() {
            // "price-tax" is SQL subtraction. The short-literal fast path used to hand the whole
            // literal to NamingPolicy.convert, which swallowed the '-' (CAMEL_CASE -> "priceTax");
            // hyphen-containing literals must take the parser path, converting each operand independently.
            assertEquals("price-tax", SqlExpression.of("price-tax").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("unit_price-tax", SqlExpression.of("unitPrice-tax").toSql(NamingPolicy.SNAKE_CASE));

            // Consistent with the >= 16-char parse path, which always preserved the '-'.
            assertEquals("basePrice-salesTax", SqlExpression.of("base_price-sales_tax").toSql(NamingPolicy.CAMEL_CASE));

            // Hyphen-free short literals still use the fast path unchanged.
            assertEquals("first_name", SqlExpression.of("firstName").toSql(NamingPolicy.SNAKE_CASE));

            // The digit-leading pass-through guard is still intact.
            assertEquals("2faCode", SqlExpression.of("2faCode").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToStringNoChange() {
            SqlExpression expr = new SqlExpression("userName = 'John'");

            String result = expr.toSql(NamingPolicy.NO_CHANGE);

            assertEquals("userName = 'John'", result);
        }

        /**
         * {@code toSql(NamingPolicy)} must return the value rendered for the <i>requested</i> policy.
         * A single expression must answer each naming policy correctly when callers alternate policies.
         * This guards against unsafe per-instance memoization.
         */
        @Test
        void testToStringReturnsValuePerNamingPolicy() {
            SqlExpression expr = SqlExpression.of("firstName");

            for (int i = 0; i < 1000; i++) {
                assertEquals("firstName", expr.toSql(NamingPolicy.NO_CHANGE));
                assertEquals("first_name", expr.toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("FIRST_NAME", expr.toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
                assertEquals("firstName", expr.toSql(null)); // null defaults to NO_CHANGE
            }
        }

        /**
         * {@code toSql(NamingPolicy)} must be thread-safe on a shared instance: every call must
         * return the value for its own policy. (Originally a regression test for a data race in the
         * since-removed single-slot toString cache; kept — with a lighter workload — to catch any future
         * reintroduction of unsafe per-instance memoization.)
         */
        @Test
        void testToStringThreadSafeAcrossNamingPolicies() throws InterruptedException {
            final SqlExpression expr = SqlExpression.of("firstName");

            final NamingPolicy[] policies = { NamingPolicy.NO_CHANGE, NamingPolicy.SNAKE_CASE, NamingPolicy.SCREAMING_SNAKE_CASE };
            final String[] expected = { "firstName", "first_name", "FIRST_NAME" };

            final int threadCount = 12;
            final int iterations = 5_000;
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicReference<String> firstError = new AtomicReference<>();
            final Thread[] threads = new Thread[threadCount];

            for (int t = 0; t < threadCount; t++) {
                final int idx = t % policies.length;
                final NamingPolicy policy = policies[idx];
                final String want = expected[idx];

                threads[t] = new Thread(() -> {
                    try {
                        start.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }

                    for (int i = 0; i < iterations && firstError.get() == null; i++) {
                        final String got = expr.toSql(policy);

                        if (!want.equals(got)) {
                            firstError.compareAndSet(null, "policy=" + policy + " expected=" + want + " got=" + got);
                            return;
                        }
                    }
                });
                threads[t].start();
            }

            start.countDown();

            for (final Thread thread : threads) {
                thread.join();
            }

            assertNull(firstError.get(), "toSql(NamingPolicy) returned a value rendered for the wrong policy under concurrency: " + firstError.get());
        }

        // Regression: any backslash before any quote character switched the rest of the expression to verbatim, although only a
        // backslash before the closing quote of its own region (\' in '...', \" in "...") makes the two readings disagree.
        // A JSON literal with \" left every later column unconverted.
        @Test
        void testBackslashBeforeAnotherKindOfQuoteKeepsConverting() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;

            assertEquals("payload @> '{\"name\":\"say \\\"hi\\\"\"}' AND created_at > 1",
                    SqlExpression.of("payload @> '{\"name\":\"say \\\"hi\\\"\"}' AND createdAt > 1").toSql(snake));
            assertEquals("payload @> '{\"a\":\"b\\\"c\"}' AND created_at > 1",
                    SqlExpression.of("payload @> '{\"a\":\"b\\\"c\"}' AND createdAt > 1").toSql(snake));
            assertEquals("note = 'a \\\" b' AND created_at > 1", SqlExpression.of("note = 'a \\\" b' AND createdAt > 1").toSql(snake));
            assertEquals("\"it\\'s\" = 1 AND created_at > 1", SqlExpression.of("\"it\\'s\" = 1 AND createdAt > 1").toSql(snake));
            assertEquals("path = 'C:\\Temp\\\"x\"' AND created_at > 1", SqlExpression.of("path = 'C:\\Temp\\\"x\"' AND createdAt > 1").toSql(snake));
            // A value rendered by the library itself.
            assertEquals("(payload = '{\"name\":\"say \\\"hi\\\"\"}') AND (created_at > 1)",
                    SqlExpression.of(SqlExpression.allOf(SqlExpression.eq("payload", "{\"name\":\"say \\\"hi\\\"\"}"), SqlExpression.gt("createdAt", 1)))
                            .toSql(snake));
            // An E'...' string inside a subscript honors backslash escapes under both readings, like a top-level one.
            assertEquals("arr[E'a\\'b' || first_name] = 1", SqlExpression.of("arr[E'a\\'b' || firstName] = 1").toSql(snake));

            // A backslash before the region's own closing quote still stops conversion at that token.
            assertEquals("\"col\\\"x\" = 1 AND aB = 1", SqlExpression.of("\"col\\\"x\" = 1 AND aB = 1").toSql(snake));
            assertEquals("first_name = '\\\\\\'' AND lastName = 1", SqlExpression.of("firstName = '\\\\\\'' AND lastName = 1").toSql(snake));
            assertEquals("first_name = 'it\\'s' AND lastName = 1", SqlExpression.of("firstName = 'it\\'s' AND lastName = 1").toSql(snake));
            assertEquals("a_b = `x\\` AND cD = 1", SqlExpression.of("aB = `x\\` AND cD = 1").toSql(snake));
        }

        // Regression: a part that glued a second cast (int:: in id :: int:: order_status) ended the name, so the second type was
        // converted; and every CAST clause after the type was copied as part of it, so the column in BigQuery's
        // AT TIME ZONE timeZone or Oracle's DEFAULT fallbackDate ON CONVERSION ERROR was no longer converted.
        @Test
        void testChainedCastAndCastClauseAfterType() {
            for (final String expr : new String[] { "id :: int:: order_status", "id :: int::\"types\". order_status", "id :: int :: order_status",
                    "id::int:: order_status", "CAST(x AS STRUCT<format STRING, first_name INT64>)", "CAST(x AS ARRAY<STRUCT<a_b INT64>>)" }) {
                assertEquals(expr, SqlExpression.of(expr).toSql(NamingPolicy.CAMEL_CASE), expr);
            }

            assertEquals("CAST(event_time AS STRING format 'YYYY' at time zone time_zone)",
                    SqlExpression.of("CAST(eventTime AS STRING format 'YYYY' at time zone timeZone)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(event_time AS TIMESTAMP format fmt_col)",
                    SqlExpression.of("CAST(eventTime AS TIMESTAMP format fmtCol)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(x AS DATE default fallback_date on conversion error, 'DD-MM-YYYY')",
                    SqlExpression.of("CAST(x AS DATE default fallbackDate on conversion error, 'DD-MM-YYYY')").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(x AS DATE, fmt_col)", SqlExpression.of("CAST(x AS DATE, fmtCol)").toSql(NamingPolicy.SNAKE_CASE));
            // A ',' inside the type's own parentheses or angle brackets does not end it.
            assertEquals("CAST(x AS numericType(10, 2)) = last_name",
                    SqlExpression.of("CAST(x AS numericType(10, 2)) = lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(x AS STRUCT<a INT64, firstName STRING>) = last_name",
                    SqlExpression.of("CAST(x AS STRUCT<a INT64, firstName STRING>) = lastName").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testCollationNameAfterCollateIsNotConverted() {
            // Regression: under CAMEL_CASE the collation name was converted like a column (utf8mb4_bin -> utf8mb4Bin).
            final String rendered = SqlExpression.of("first_name COLLATE utf8mb4_bin = 'x'").toSql(NamingPolicy.CAMEL_CASE);
            assertTrue(rendered.contains("firstName"), rendered);
            assertTrue(rendered.contains(" utf8mb4_bin "), rendered);

            assertTrue(SqlExpression.of("last_name COLLATE Latin1_General_CS_AS").toSql(NamingPolicy.CAMEL_CASE).endsWith(" Latin1_General_CS_AS"));
        }

        // Regression: the tokenizer ends a token at a closing delimiter, so the column in "T".firstName arrived as ".firstName"
        // and was never converted, although t."firstName" converts its unquoted qualifier.
        @Test
        void testColumnAfterDelimitedQualifierIsConverted() {
            assertEquals("\"T\".first_name = 1", SqlExpression.of("\"T\".firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("`t`.first_name = 1", SqlExpression.of("`t`.firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("[t].first_name = 1", SqlExpression.of("[t].firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("\"T\".FIRST_NAME = 1", SqlExpression.of("\"T\".firstName = 1").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            // A schema-qualified function keeps its name; its arguments are still converted.
            assertEquals("\"s\".myFunc(first_name)", SqlExpression.of("\"s\".myFunc(firstName)").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: the column after a glued marker and a dot (a sharded table, log_${yearMonth}.createdAt) was copied unconverted.
        @Test
        void testColumnAfterGluedMarkerAndDotIsConverted() {
            assertEquals("log_${yearMonth}.created_at = 1", SqlExpression.of("log_${yearMonth}.createdAt = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("order_${month}.create_time > 0", SqlExpression.of("order_${month}.createTime > 0").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t_#{n}.first_name", SqlExpression.of("t_#{n}.firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("LOG_${yearMonth}.CREATED_AT::text", SqlExpression.of("log_${yearMonth}.createdAt::text").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("log_${yearMonth}.myFunc(created_at)", SqlExpression.of("log_${yearMonth}.myFunc(createdAt)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("log_${yearMonth}.\"createdAt\"", SqlExpression.of("log_${yearMonth}.\"createdAt\"").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testComposingNullCustomRenderResultsPreservesLiteralNull() {
            final Condition condition = new Condition() {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }

                @Override
                public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                    return com.landawn.abacus.util.ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return null;
                }
            };

            // A custom predicate operand is grouped like a built-in one; its null rendering stays the literal "null".
            assertAll(() -> assertEquals("(null) + 1", SqlExpression.plus(condition, 1)),
                    () -> assertEquals("value BETWEEN (null) AND 10", SqlExpression.between("value", condition, 10)),
                    () -> assertThrows(IllegalArgumentException.class, () -> SqlExpression.plus(customNumber(null), 1)));
        }

        @Test
        void testCompoundIntervalUnitsAndOracleFloatTypesAreKeywords() {
            assertEquals("DATE_ADD(createdAt, interval '1-2' YEAR_MONTH) > NOW()",
                    SqlExpression.of("DATE_ADD(created_at, INTERVAL '1-2' YEAR_MONTH) > NOW()").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("YEAR_MONTH", SqlExpression.of("YEAR_MONTH").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("CAST(amount AS BINARY_DOUBLE)", SqlExpression.of("CAST(amount AS BINARY_DOUBLE)").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("CAST(amount AS BINARY_FLOAT)", SqlExpression.of("CAST(amount AS BINARY_FLOAT)").toSql(NamingPolicy.CAMEL_CASE));

            for (final String unit : new String[] { "DAY_HOUR", "DAY_MINUTE", "DAY_SECOND", "DAY_MICROSECOND", "HOUR_MINUTE", "HOUR_SECOND", "HOUR_MICROSECOND",
                    "MINUTE_SECOND", "MINUTE_MICROSECOND", "SECOND_MICROSECOND", "YEAR_MONTH" }) {
                assertEquals(unit, SqlExpression.of(unit).toSql(NamingPolicy.CAMEL_CASE), unit);
                assertEquals(unit, SqlExpression.of(unit).toSql(NamingPolicy.KEBAB_CASE), unit);
                assertTrue(SqlExpression.of("EXTRACT(" + unit + " FROM ts)").toSql(NamingPolicy.CAMEL_CASE).contains(unit), unit);
            }

            // Lower-case forms are still identifiers converted by the naming policy (keywords are registered upper-case only).
            assertEquals("yearMonth", SqlExpression.of("year_month").toSql(NamingPolicy.CAMEL_CASE));
        }

        @Test
        void testOracleHierarchicalAndFloatConstantKeywordsAreKept() {
            assertEquals("CONNECT_BY_ROOT lastName", SqlExpression.of("CONNECT_BY_ROOT last_name").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("x = BINARY_DOUBLE_NAN", SqlExpression.of("x = BINARY_DOUBLE_NAN").toSql(NamingPolicy.CAMEL_CASE));

            for (final String keyword : new String[] { "CONNECT_BY_ROOT", "CONNECT_BY_ISLEAF", "CONNECT_BY_ISCYCLE", "BINARY_FLOAT_NAN",
                    "BINARY_FLOAT_INFINITY", "BINARY_DOUBLE_NAN", "BINARY_DOUBLE_INFINITY" }) {
                assertEquals(keyword, SqlExpression.of(keyword).toSql(NamingPolicy.CAMEL_CASE), keyword);
                assertEquals("a < " + keyword, SqlExpression.of("a < " + keyword).toSql(NamingPolicy.CAMEL_CASE), keyword);
            }
        }

        @Test
        void testLongLiteralTokensAreNotRetained() throws Exception {
            final java.lang.reflect.Field cache = SqlExpression.class.getDeclaredField("cachedParsedLiteral");
            cache.setAccessible(true);

            final SqlExpression shortExpr = SqlExpression.of("first_name = 'a' AND last_name = 'b'");
            assertEquals("firstName = 'a' AND lastName = 'b'", shortExpr.toSql(NamingPolicy.CAMEL_CASE));
            assertNotNull(cache.get(shortExpr));

            final StringBuilder sb = new StringBuilder("user_id IN (");
            for (int i = 0; i < 400; i++) {
                sb.append(i == 0 ? "" : ", ").append(100000 + i);
            }
            final SqlExpression longExpr = SqlExpression.of(sb.append(')').toString());
            final String rendered = longExpr.toSql(NamingPolicy.CAMEL_CASE);
            assertTrue(rendered.startsWith("userId IN (100000, 100001"), rendered);
            assertEquals(rendered, longExpr.toSql(NamingPolicy.CAMEL_CASE));
            assertNull(cache.get(longExpr));
        }

        // Regression guard for the glued-subscript fix: interiors are rendered recursively only to a fixed depth, so deeply
        // nested subscripts cannot blow the stack; deeper interiors are copied as written.
        @Test
        void testDeeplyNestedGluedSubscriptsRenderWithBoundedDepth() {
            final StringBuilder expr = new StringBuilder("x");

            for (int i = 0; i < 12; i++) {
                expr.append("[aB");
            }

            expr.append("]".repeat(12));

            final String rendered = SqlExpression.of(expr.toString()).toSql(NamingPolicy.SNAKE_CASE);

            assertEquals("x" + "[a_b".repeat(8) + "[aB".repeat(4) + "]".repeat(12), rendered);
        }

        // Regression: the tokenizer reads \' as an escaped quote, but renderValue emits standard literals ('C:\'). The quote
        // boundaries after such a literal were off by one: a later string value was converted as an identifier, and a "--"
        // inside a later string was dropped as a comment (truncating the SQL even under NO_CHANGE).
        @Test
        void testEscapeDependentQuoteKeepsTheRestOfTheExpressionVerbatim() {
            final String truncated = SqlExpression.allOf(SqlExpression.eq("path", "C:\\"), SqlExpression.eq("note", "-- n/a"));
            assertEquals("(path = 'C:\\') AND (note = '-- n/a')", truncated);
            assertEquals("(path = 'C:\\') AND (note = '-- n/a')", SqlExpression.of(truncated).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("(path = 'C:\\') AND (note = '-- n/a')", SqlExpression.of(truncated).toString());
            assertEquals("(path = 'C:\\') AND (note = '-- n/a')", SqlExpression.of(truncated).toSql(NamingPolicy.SNAKE_CASE));

            // Conversion stops at the escape-dependent literal; the string data after it is never rewritten.
            final String like = SqlExpression.allOf(SqlExpression.like("fileName", "%\\"), SqlExpression.eq("ownerName", "John Smith"));
            assertEquals("(file_name LIKE '%\\') AND (ownerName = 'John Smith')", SqlExpression.of(like).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("(FILE_NAME LIKE '%\\') AND (ownerName = 'John Smith')", SqlExpression.of(like).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            // The operand of ESCAPE is a complete literal in every reading, so the names after it are converted.
            assertEquals("file_name LIKE 'a\\_%' escape '\\' AND owner_name = 'John Smith'",
                    SqlExpression.of("fileName LIKE 'a\\_%' escape '\\' AND ownerName = 'John Smith'").toSql(NamingPolicy.SNAKE_CASE));

            // Backslashes that both readings agree on are rendered normally: an escaped backslash, or a PostgreSQL E'...' string.
            assertEquals("first_name = 'a\\\\' AND last_name = 'b'", SqlExpression.of("firstName = 'a\\\\' AND lastName = 'b'").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("x = E'It\\'s' AND first_name = 'x'", SqlExpression.of("x = E'It\\'s' AND firstName = 'x'").toSql(NamingPolicy.SNAKE_CASE));

            // The verbatim text starts exactly at the escape-dependent token, also after stripped comments.
            assertEquals("a_b = 'C:\\' AND firstName = 1", SqlExpression.of("aB /* x 'C:\\' */ = 'C:\\' AND firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("a_b = 1 AND c_d = 'C:\\' AND eF = 1",
                    SqlExpression.of("aB = 1 # note 'x\n AND cD = 'C:\\' AND eF = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name = N'C:\\' AND lastName = 'x'", SqlExpression.of("firstName = N'C:\\' AND lastName = 'x'").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: a PostgreSQL cast glued to a column was treated as part of one identifier. unitPrice::numeric(10,2)
        // was skipped as a "function name", and the quoted cast type in orderStatus::"OrderStatus" was rewritten.
        @Test
        void testGluedCastConvertsTheColumnAndKeepsTheType() {
            assertEquals("unit_price::numeric(10,2) > 5", SqlExpression.of("unitPrice::numeric(10,2) > 5").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("order_status::\"OrderStatus\" = 'NEW'", SqlExpression.of("orderStatus::\"OrderStatus\" = 'NEW'").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("payload_data::jsonb", SqlExpression.of("payloadData::jsonb").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(":payload::jsonb", SqlExpression.of(":payload::jsonb").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: a schema named format or at was read as the FORMAT / AT TIME ZONE clause that ends a CAST type, so the type
        // after it was converted (CAST(id AS format . order_status) -> format . orderStatus under CAMEL_CASE).
        @Test
        void testKeywordNamedSchemaInCastTypeIsNotAClause() {
            for (final String expr : new String[] { "CAST(id AS format . order_status)", "CAST(id AS at . order_status)", "CAST(id AS format. order_status)",
                    "CAST(id AS format.order_status)", "CAST(id AS types. format)", "CAST(id AS types . at)", "CAST(id AS format)",
                    "CAST(id AS \"format\" . order_status)" }) {
                assertEquals(expr, SqlExpression.of(expr).toSql(NamingPolicy.CAMEL_CASE), expr);
            }

            // Stripped comments collapse to one space.
            assertEquals("CAST(id AS at . order_status)", SqlExpression.of("CAST(id AS at /* c */ . order_status)").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("CAST(id AS format . order_status)",
                    SqlExpression.of("CAST(id AS format /* c */ . /* d */ order_status)").toSql(NamingPolicy.CAMEL_CASE));

            // After a complete type name, qualified or not, the words still start a clause.
            assertEquals("CAST(event_time AS types . my_type at time zone time_zone)",
                    SqlExpression.of("CAST(eventTime AS types . my_type at time zone timeZone)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(event_time AS format . my_type format fmt_col)",
                    SqlExpression.of("CAST(eventTime AS format . my_type format fmtCol)").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: the line break between two adjacent string literals was collapsed to a space ('a' 'b'), which PostgreSQL
        // rejects: the standard concatenates adjacent literals only across a line break.
        @Test
        void testLineBreakBetweenAdjacentStringLiteralsIsKept() {
            assertEquals("'a'\n'b'", SqlExpression.of("'a'\n'b'").toString());
            assertEquals("msg = 'hello '\n'world'", SqlExpression.of("msg = 'hello '\n'world'").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("'a'\n'b'", SqlExpression.of("'a' -- c\n'b'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("'a'\n'b'", SqlExpression.of("'a'\r'b'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("'a'\n'b'", SqlExpression.of("'a' \r\n  'b'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("'a'\n'b'\n'c'", SqlExpression.of("'a'\n'b'\n'c'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("N'a'\n'b'", SqlExpression.of("N'a'\n'b'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("arr['a'\n'b']", SqlExpression.of("arr['a'\n'b']").toSql(NamingPolicy.SNAKE_CASE));
            // Only a gap that held a line break, and only between two literals; a prefixed second literal is not a continuation.
            assertEquals("'a' 'b'\n'c'", SqlExpression.of("'a' 'b'\n'c'").toSql(NamingPolicy.NO_CHANGE));
            assertEquals("first_name = 'x' AND last_name = 'y'", SqlExpression.of("firstName = 'x'\nAND lastName = 'y'").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("'a' N'b'", SqlExpression.of("'a'\nN'b'").toSql(NamingPolicy.NO_CHANGE));
            // The second literal may start the verbatim text: the line break before it is still kept.
            assertEquals("'a'\n'C:\\' AND bC = 1", SqlExpression.of("'a'\n'C:\\' AND bC = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("msg = 'a'\n'b'", Filters.eq("msg", SqlExpression.of("'a' -- c\n'b'")).toString());
        }

        // Regression: the rule above also converted the unquoted part of a schema-qualified type or collation, so under
        // CAMEL_CASE id::"types".order_status became id::"types".orderStatus, a type the database does not have.
        @Test
        void testQualifiedTypeOrCollationAfterDelimitedSchemaIsKept() {
            for (final String expr : new String[] { "id::\"types\".order_status", "id :: \"types\".order_status", "CAST(x AS \"types\".order_status)",
                    "x::`types`.order_status", "x::[types].order_status", "x::\"db\".\"types\".order_status", "name collate \"public\".my_collation",
                    "name collate [dbo].my_collation" }) {
                assertEquals(expr, SqlExpression.of(expr).toSql(NamingPolicy.CAMEL_CASE), expr);
            }

            // The column before the cast is still converted, the type after it is not.
            assertEquals("\"T\".firstName::\"types\".order_status",
                    SqlExpression.of("\"T\".first_name::\"types\".order_status").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("\"T\".first_name::\"types\".orderStatus", SqlExpression.of("\"T\".firstName::\"types\".orderStatus").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(\"T\".first_name AS int)", SqlExpression.of("CAST(\"T\".firstName AS int)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("x::int = \"T\".first_name", SqlExpression.of("x::int = \"T\".firstName").toSql(NamingPolicy.SNAKE_CASE));
        }

        // Regression: the upper bound of a slice (myTags[firstName:lastName]) was copied as if ":lastName" were a bind marker,
        // and only the first subscript of a chain (matrix[rowIdx][colIdx]) had its interior converted.
        @Test
        void testSliceUpperBoundAndChainedSubscriptsAreConverted() {
            final NamingPolicy snake = NamingPolicy.SNAKE_CASE;

            assertEquals("my_tags[first_name:last_name] = 1", SqlExpression.of("myTags[firstName:lastName] = 1").toSql(snake));
            assertEquals("my_tags[first_name : last_name]", SqlExpression.of("myTags[firstName : lastName]").toSql(snake));
            assertEquals("my_tags[:tagIndex]", SqlExpression.of("myTags[:tagIndex]").toSql(snake));
            assertEquals("my_tags[first_name::int]", SqlExpression.of("myTags[firstName::int]").toSql(snake));
            // ParsedSql agrees that a ':' glued after a name is not a named parameter.
            assertTrue(com.landawn.abacus.query.ParsedSql.parse("SELECT * FROM t WHERE myTags[firstName:lastName] = 1").namedParameters().isEmpty());

            assertEquals("matrix[row_idx][col_idx] > 0", SqlExpression.of("matrix[rowIdx][colIdx] > 0").toSql(snake));
            assertEquals("m[a_b][c_d][e_f].field_name", SqlExpression.of("m[aB][cD][eF].fieldName").toSql(snake));
            assertEquals("ARRAY[a_b, 2][c_d]", SqlExpression.of("ARRAY[aB, 2][cD]").toSql(snake));
            assertEquals("arr[1].field_name", SqlExpression.of("arr[1].fieldName").toSql(snake));
            // Only a directly following bracket group continues the chain.
            assertEquals("matrix[row_idx] [colIdx]", SqlExpression.of("matrix[rowIdx] [colIdx]").toSql(snake));
            assertEquals("t.[col][aB]", SqlExpression.of("t.[col][aB]").toSql(snake));
        }

        @Test
        void testSliceWithNumericLowerBoundConvertsTheUpperBoundColumn() {
            // Regression: inside a subscript, "2:tagCount" is one token starting with a digit, so the column after ':' was left
            // unconverted (HEAD converted it). A ':' glued to a number is not a bind marker.
            assertEquals("tags[2:tag_count] && x", SqlExpression.of("tags[2:tagCount] && x").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("scores[1:end_idx] > 0", SqlExpression.of("scores[1:endIdx] > 0").toSql(NamingPolicy.SNAKE_CASE));
            assertTrue(com.landawn.abacus.query.ParsedSql.parse("SELECT a FROM t WHERE scores[1:endIdx] > 0").namedParameters().isEmpty());
            // A leading ':' is still a bind marker.
            assertEquals("scores[:endIdx] > 0", SqlExpression.of("scores[:endIdx] > 0").toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testSqlServerTemporaryTablePredicatesRemainAccepted() {
            final com.landawn.abacus.query.Dsl sqlServer = com.landawn.abacus.query.Dsl.forDialect(com.landawn.abacus.query.Dsl.PSC.sqlDialect()
                    .toBuilder()
                    .productInfo(com.landawn.abacus.query.SqlDialect.ProductInfo.of("Microsoft SQL Server"))
                    .build());
            for (final String table : List.of("#tmp", "##tmp")) {
                final String predicate = table + ".id = 1";
                final String rawQuery = sqlServer.select("*").from(table).where(predicate).build().query();
                final String conditionQuery = sqlServer.select("*").from(table).where(Filters.expr(predicate)).build().query();
                assertEquals("SELECT * FROM " + table + " WHERE " + predicate, conditionQuery);
                assertEquals(rawQuery, conditionQuery);
            }

            // The retained forms use the builders' temporary-name characters, including '@' and non-ASCII letters.
            for (final String predicate : List.of("#@t.id = 1", "#übersicht.id = 1")) {
                assertDoesNotThrow(() -> new Where(Filters.expr(predicate)));
                assertEquals("SELECT * FROM t WHERE " + predicate, sqlServer.select("*").from("t").where(Filters.expr(predicate)).build().query());
            }

            // A comment before the name cannot render on any builder: SQL Server rejects a temporary-table
            // expression containing a comment token, and other dialects read the '#' as a comment.
            assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("/* c */ #tmp.id = 1")));
            assertThrows(IllegalArgumentException.class, () -> sqlServer.select("*").from("#tmp").where("/* c */ #tmp.id = 1"));
            assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("#\u3000tmp.id = 1")));
        }

        // Regression: a type or collation name not glued to its cast was converted like a column, so CAMEL_CASE turned
        // CAST(id AS order_status), id :: order_status and id::"types". order_status into ...orderStatus, a type the
        // database does not have.
        @Test
        void testTypeAndCollationNamesInTypePositionsAreKept() {
            for (final String expr : new String[] { "CAST(id AS order_status)", "TRY_CAST(id AS order_status)", "SAFE_CAST(id AS order_status)",
                    "cast (id as order_status)", "CAST(id AS types.order_status)", "CAST(id AS \"types\". order_status)", "CAST(id AS types .order_status)",
                    "CAST(id AS numeric(10, 2))", "CAST(id AS double precision)", "CAST(id AS VARCHAR(10))", "CAST(CAST(id AS a_type) AS b_type)",
                    "CAST((id + 1) AS order_status)", "CAST(id AS my_type ARRAY)", "id :: order_status", "id:: order_status", "id ::order_status",
                    "id :: types.order_status", "id :: types. order_status", "id::types. order_status", "id::\"types\". order_status",
                    "id::\"types\" . order_status", "id :: \"types\" .order_status", "id :: my_type[]", "CAST(id AS a_type)::b_type",
                    "name collate my_collation", "name collate public. my_collation", "name collate \"public\" . my_collation" }) {
                assertEquals(expr, SqlExpression.of(expr).toSql(NamingPolicy.CAMEL_CASE), expr);
            }

            // Stripped comments collapse to one space, as elsewhere.
            assertEquals("CAST(? AS pg_catalog . \"line\")",
                    SqlExpression.of("CAST(? AS /* schema */ pg_catalog /* dot */ . \"line\")").toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("CAST(created_at AS DATE)", SqlExpression.of("CAST(createdAt AS DATE)").toSql(NamingPolicy.SNAKE_CASE));

            // Columns around a type, an AS outside a CAST call and the words after a type's first word are still converted.
            assertEquals("CAST(first_name AS myType) = last_name", SqlExpression.of("CAST(firstName AS myType) = lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("COALESCE(CAST(first_name AS myType), last_name)",
                    SqlExpression.of("COALESCE(CAST(firstName AS myType), lastName)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(first_name AS INT) AS my_alias", SqlExpression.of("CAST(firstName AS INT) AS myAlias").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("fn(first_name AS last_name)", SqlExpression.of("fn(firstName AS lastName)").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name :: myType = last_name", SqlExpression.of("firstName :: myType = lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name :: types.myType = last_name", SqlExpression.of("firstName :: types.myType = lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name collate \"C\" ASC, last_name", SqlExpression.of("firstName collate \"C\" ASC, lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(#{p} AS myType) = last_name", SqlExpression.of("CAST(#{p} AS myType) = lastName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("CAST(arr[first_name] AS myType)", SqlExpression.of("CAST(arr[firstName] AS myType)").toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] name {0}")
        @ValueSource(strings = { "t.`#{a`", "t.[#{a]", "\"T\".`#{a`", "\"T\".[#{a]" })
        void testDelimitedNamesKeepMarkerPrefixesVerbatim(final String name) {
            assertEquals(name + ", first_name = #{b}", SqlExpression.of(name + ", firstName = #{b}").toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] SQL {0}")
        @ValueSource(strings = { "CAST(x AS ${schema}.myType)", "CAST(x AS ${a}.${b}.myType)", "x :: ${schema}.myType", "x collate ${schema}.myCollation" })
        void testCastTypesAndCollationsWithMarkersRemainVerbatim(final String expr) {
            assertEquals(expr, SqlExpression.of(expr).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testNestedMarkerOperatorsDoNotChangeColumnBoundaries() {
            assertEquals("#{a}#{b::c} . first_name", SqlExpression.of("#{a}#{b::c} . firstName").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("#{items}[sort_idx]:: myType", SqlExpression.of("#{items}[sortIdx]:: myType").toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] prefix {0}")
        @ValueSource(strings = { "${schema}.${table}.arr", "#{a}#{b}" })
        void testSubscriptsAfterMarkersUseTheNamingPolicy(final String prefix) {
            assertEquals(prefix + "[first_idx][second_idx]", SqlExpression.of(prefix + "[firstIdx][secondIdx]").toSql(NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class Equality {
        @Test
        void testHashCode() {
            SqlExpression expr1 = new SqlExpression("test");
            SqlExpression expr2 = new SqlExpression("test");

            assertEquals(expr1.hashCode(), expr2.hashCode());
        }

        @Test
        void testHashCodeEmptyLiteral() {
            SqlExpression expr = new SqlExpression("");

            assertEquals("".hashCode(), expr.hashCode());
        }

        @Test
        void testEquals() {
            SqlExpression expr1 = new SqlExpression("test");
            SqlExpression expr2 = new SqlExpression("test");

            assertEquals(expr1, expr2);
        }

        @Test
        void testEqualsDifferentLiteral() {
            SqlExpression expr1 = new SqlExpression("literal1");
            SqlExpression expr2 = new SqlExpression("literal2");

            assertNotEquals(expr1, expr2);
        }

        @Test
        void testEqualsDifferentType() {
            SqlExpression expr = new SqlExpression("test");

            assertNotEquals(expr, "not an expression");
        }

        @Test
        void testEqualsNull() {
            SqlExpression expr = new SqlExpression("test");

            assertNotEquals(expr, null);
        }

        @Test
        void testEqualsSameInstance() {
            SqlExpression expr = new SqlExpression("test");

            assertEquals(expr, expr);
        }

        @Test
        void testEqualsWithEmptyLiterals() {
            SqlExpression expr1 = new SqlExpression("");
            SqlExpression expr2 = new SqlExpression("");

            assertEquals(expr1, expr2);
        }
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
}
