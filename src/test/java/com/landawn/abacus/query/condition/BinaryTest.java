package com.landawn.abacus.query.condition;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

public class BinaryTest extends TestBase {

    @Nested
    class Composition {
        @Test
        void testAnd() {
            Binary cond1 = new Binary("a", Operator.EQUAL, 1);
            Binary cond2 = new Binary("b", Operator.EQUAL, 2);
            And result = cond1.and(cond2);
            assertEquals(Integer.valueOf(2), result.conditions().size());
        }

        @Test
        void testAndRejectsClauseOperand() {
            Binary cond = new Binary("a", Operator.EQUAL, 1);
            assertThrows(IllegalArgumentException.class, () -> cond.and(Filters.where(Filters.equal("b", 2))));
        }

        @Test
        void testNot() {
            Binary condition = new Binary("field", Operator.EQUAL, "value");
            Not result = condition.not();
            assertNotNull(result);
            assertEquals(Operator.NOT, result.operator());
        }

        @Test
        void testOr() {
            Binary cond1 = new Binary("a", Operator.EQUAL, 1);
            Binary cond2 = new Binary("b", Operator.EQUAL, 2);
            Or result = cond1.or(cond2);
            assertEquals(Integer.valueOf(2), result.conditions().size());
        }

        @Test
        void testOrRejectsClauseOperand() {
            Binary cond = new Binary("a", Operator.EQUAL, 1);
            assertThrows(IllegalArgumentException.class, () -> cond.or(Filters.orderBy("b")));
        }

        @Test
        void testXorRejectsClauseOperand() {
            Binary cond = new Binary("a", Operator.EQUAL, 1);
            assertThrows(IllegalArgumentException.class, () -> cond.xor(Filters.limit(1)));
        }
    }

    @Nested
    class ConstructionAndValidation {
        /**
         * A blank SqlExpression in value position would render a truncated comparison such as {@code a = };
         * it is rejected at construction with the shared blank-expression wording.
         */
        @Test
        void testBlankSqlExpressionValueOperandIsRejected() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.EQUAL, Filters.expr("")));
            assertEquals("propValue must not be a blank SqlExpression", ex.getMessage());

            assertThrows(IllegalArgumentException.class, () -> new Equal("a", Filters.expr("   ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.gt("a", Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.IS, Filters.expr("")));
            assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.IN, Arrays.asList(1, Filters.expr(""))));
            assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.IN, Filters.expr("  ")));

            // Non-blank expressions remain the supported escape hatch.
            assertEquals("a = CURRENT_DATE", new Binary("a", Operator.EQUAL, Filters.expr("CURRENT_DATE")).toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testConstructor() {
            Binary condition = new Binary("age", Operator.EQUAL, 25);
            assertEquals("age", condition.propName());
            assertEquals(25, (int) condition.propValue());
            assertEquals(Operator.EQUAL, condition.operator());
        }

        @Test
        void testConstructor_EmptyPropertyName() {
            assertThrows(IllegalArgumentException.class, () -> new Binary("", Operator.EQUAL, 25));
        }

        @Test
        void testConstructor_NullOperatorThrowsIllegalArgumentException() {
            // A null operator is an IllegalArgumentException (previously threw NullPointerException),
            // for the constructor and both Filters.binary factory overloads.
            assertThrows(IllegalArgumentException.class, () -> new Binary("age", null, 25));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("age", null, 25));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("age", null));
        }

        @Test
        void testConstructor_NullPropertyName() {
            assertThrows(IllegalArgumentException.class, () -> new Binary(null, Operator.EQUAL, 25));
        }

        @Test
        void testConstructorAcceptsOnlyExplicitScalarConditionValues() {
            final SubQuery subQuery = Filters.subQuery("SELECT score FROM results");
            final SqlExpression expression = Filters.expr("CURRENT_TIMESTAMP");
            final All quantified = new All(subQuery);
            final Exists booleanExpression = new Exists(Filters.subQuery("SELECT 1"));

            assertEquals(expression, new Equal("createdAt", expression).propValue());
            assertEquals(subQuery, new Equal("score", subQuery).propValue());
            assertEquals(quantified, new GreaterThan("score", quantified).propValue());
            assertEquals(IsNull.NULL, new Is("deletedAt", IsNull.NULL).propValue());

            assertThrows(IllegalArgumentException.class, () -> new Equal("flag", booleanExpression));
            assertThrows(IllegalArgumentException.class, () -> new GreaterThan("x", Filters.eq("y", 1)));
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", Filters.and(Filters.eq("y", 1), Filters.eq("z", 2))));
        }

        @Test
        void testConstructorRejectsQueryStructuralValueConditions() {
            final Where where = new Where(Filters.eq("y", 1));
            final Criteria criteria = Criteria.builder().where(Filters.eq("y", 1)).build();

            assertThrows(IllegalArgumentException.class, () -> new Equal("x", where));
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", criteria));
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", new Join("t", Filters.expr("1 = 1"))));
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", new On("a", "b")));
            assertThrows(IllegalArgumentException.class, () -> new Binary("x", Operator.IN, new OrderBy("y")));
            assertThrows(IllegalArgumentException.class, () -> new Binary("x", Operator.IN, Arrays.asList(1, criteria)));
            assertThrows(IllegalArgumentException.class, () -> new Binary("x", Operator.NOT_IN, new Object[] { 1, new Using("id") }));

            final ComposableCell wrappedClause = new ComposableCell(Operator.NOT, where) {
                // Verifies recursive structural validation for custom wrappers.
            };
            assertThrows(IllegalArgumentException.class, () -> new Equal("x", wrappedClause));
        }

        @Test
        void testConstructorWithEmptyPropName() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Binary("", Operator.EQUAL, "value");
            });
        }

        @Test
        void testConstructorWithNullPropName() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Binary(null, Operator.EQUAL, "value");
            });
        }

        @Test
        void testConstructorWithNullValue() {
            Binary binary = Filters.binary("optional", Operator.EQUAL, null);

            assertNotNull(binary);
            assertNull(binary.propValue());
        }

        @Test
        void testDefaultConstructor_EmptyState() {
            Binary binary = new Binary();
            Binary same = new Binary();

            assertNull(binary.propName());
            assertNull(binary.propValue());
            assertEquals(binary, same);
            assertEquals(binary.hashCode(), same.hashCode());
        }

        @Test
        void testDefaultConstructorParameters() {
            Binary binary = new Binary();

            assertNotNull(binary.parameters());
            assertTrue(binary.parameters().isEmpty());
        }

        @Test
        void testDefaultConstructorToString() {
            Binary binary = new Binary();

            assertNotNull(binary.toString());
            assertNotNull(binary.toSql(NamingPolicy.NO_CHANGE));
            assertNotNull(binary.toSql(null));
        }

        @Test
        void testIsOperatorsRestrictRightHandValues() {
            // Booleans are normalized to the SQL truth-value keywords (never bound as parameters).
            assertEquals("flag IS TRUE", new Binary("flag", Operator.IS, true).toString());
            assertEquals("flag IS NOT FALSE", new Binary("flag", Operator.IS_NOT, false).toString());
            assertEquals("flag IS UNKNOWN", new Binary("flag", Operator.IS, Filters.expr("UNKNOWN")).toString());

            assertThrows(IllegalArgumentException.class, () -> new Binary("flag", Operator.IS, 1));
            assertThrows(IllegalArgumentException.class, () -> new Binary("flag", Operator.IS_NOT, "UNKNOWN"));
            assertThrows(IllegalArgumentException.class, () -> new Binary("flag", Operator.IS, Filters.eq("other", true)));
            assertThrows(IllegalArgumentException.class, () -> new Binary("flag", Operator.IS_NOT, Filters.subQuery("SELECT flag FROM t")));
        }

        @Test
        void testNullIsRejectedForNonNullAwareOperators() {
            final Operator[] operators = { Operator.GREATER_THAN, Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN, Operator.LESS_THAN_OR_EQUAL,
                    Operator.LIKE, Operator.NOT_LIKE };

            for (final Operator operator : operators) {
                assertThrows(IllegalArgumentException.class, () -> new Binary("col", operator, null));
            }
        }

        @Test
        void testQuantifiedOperandsCheckTheExposedSubQuery() {
            for (final Condition child : List.of(new Equal("x", 1), new SubQuery(), new SubQuery("t", List.of("x", "y"), null))) {
                final All quantified = new All(new SubQuery("SELECT 1")) {
                    @Override
                    public Condition condition() {
                        return child;
                    }
                };

                assertThrows(IllegalArgumentException.class, () -> new GreaterThan("x", quantified));
                assertThrows(IllegalArgumentException.class, () -> SqlExpression.greaterThan("x", quantified));
            }
        }

        @Test
        void testQuantifiedOperandsRequireDirectCompatibleComparisonRhs() {
            final SubQuery subQuery = Filters.subQuery("SELECT score FROM results");
            final Any any = new Any(subQuery);

            final Operator[] compatibleOperators = { Operator.EQUAL, Operator.NOT_EQUAL, Operator.NOT_EQUAL_ANSI, Operator.GREATER_THAN,
                    Operator.GREATER_THAN_OR_EQUAL, Operator.LESS_THAN, Operator.LESS_THAN_OR_EQUAL };

            for (final Operator operator : compatibleOperators) {
                assertEquals(any, new Binary("score", operator, any).propValue());
            }

            assertEquals(new All(subQuery), new GreaterThan("score", new All(subQuery)).propValue());
            assertEquals(new Some(subQuery), new LessThan("score", new Some(subQuery)).propValue());

            final Operator[] incompatibleOperators = { Operator.LIKE, Operator.NOT_LIKE, Operator.IS, Operator.IS_NOT, Operator.IN, Operator.NOT_IN };

            for (final Operator operator : incompatibleOperators) {
                assertThrows(IllegalArgumentException.class, () -> new Binary("score", operator, any));
            }

            assertThrows(IllegalArgumentException.class, () -> new Binary("score", Operator.IN, Arrays.asList(1, new All(subQuery))));
            assertThrows(IllegalArgumentException.class, () -> new Binary("score", Operator.NOT_IN, new Object[] { 1, new Some(subQuery) }));

            final ComposableCell wrappedQuantifier = new ComposableCell(Operator.NOT, new All(subQuery)) {
                // A quantified operand is valid only when it is the direct comparison RHS.
            };
            assertThrows(IllegalArgumentException.class, () -> new GreaterThan("score", wrappedQuantifier));
        }

        // Characterisation (R16-01): the positional element names in the IN/NOT IN rejection messages are unchanged
        // now that they are built only for a rejected element.
        @Test
        void testRejectedInElementMessagesCarryPositionalIndex() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.IN, Arrays.asList(1, null, 3)));
            assertEquals("propValue[1] must not be null for IN", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.NOT_IN, new Object[] { 1, 2, null }));
            assertEquals("propValue[2] must not be null for NOT IN", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.IN, Arrays.asList(1, Filters.eq("a", 1))));
            assertTrue(ex.getMessage().startsWith("propValue[1] must be a literal value, SqlExpression, or scalar SubQuery, not"), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.IN, new Object[] { Filters.eq("a", 1) }));
            assertTrue(ex.getMessage().startsWith("propValue[0] must be a literal value, SqlExpression, or scalar SubQuery, not"), ex.getMessage());

            final Condition quantified = Filters.any(Filters.subQuery("t", Arrays.asList("id"), Filters.eq("x", 1)));
            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.NOT_IN, Arrays.asList(1, 2, quantified)));
            assertEquals("propValue[2] must not be an ALL/ANY/SOME operand; quantified operands require a direct scalar-comparison RHS", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.IN, new Object[] { 1, 2, SqlExpression.of("  ") }));
            assertEquals("propValue[2] must not be a blank SqlExpression", ex.getMessage());
        }

        // R11-1: a NamedProperty value was rendered as the string literal 'b' (and bound as an opaque object) instead of the column.
        @Test
        void testNamedPropertyValueIsRejected() {
            final NamedProperty b = Filters.namedProperty("b");

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Filters.eq("a", b));
            assertEquals("propValue must not be a NamedProperty; for a column reference use Filters.expr(\"b\")", ex.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new GreaterThan("a", b));
            assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.LIKE, b));

            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.IN, Arrays.asList(1, b)));
            assertEquals("propValue[1] must not be a NamedProperty; for a column reference use Filters.expr(\"b\")", ex.getMessage());
            ex = assertThrows(IllegalArgumentException.class, () -> new Binary("a", Operator.NOT_IN, new Object[] { b }));
            assertEquals("propValue[0] must not be a NamedProperty; for a column reference use Filters.expr(\"b\")", ex.getMessage());

            // The suggested replacement renders the column reference.
            assertEquals("a = b", Filters.eq("a", Filters.expr("b")).toString());
        }

        // R20-2: the operator is validated before the property name, as in In/InSubQuery/Between.
        @Test
        void testOperatorIsValidatedBeforePropName() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Binary(null, Operator.AND, 1));
            assertTrue(ex.getMessage().startsWith("Binary condition operator must be a comparison operator"), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Binary(null, null, 1));
            assertTrue(ex.getMessage().contains("operator"), ex.getMessage());
            assertFalse(ex.getMessage().contains("Property name"), ex.getMessage());
        }

        // R20-4: an empty IN array reported "propValue must not be empty", unlike the empty-collection message.
        @Test
        void testEmptyMembershipArrayAndCollectionReportTheSameMessage() {
            final String collectionMessage = assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.IN, List.of())).getMessage();

            assertEquals(collectionMessage, assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.IN, new Object[0])).getMessage());
            assertEquals(collectionMessage, assertThrows(IllegalArgumentException.class, () -> new Binary("id", Operator.NOT_IN, new int[0])).getMessage());
            assertTrue(collectionMessage.contains("propValue"), collectionMessage);
        }
    }

    @Nested
    class Equality {
        @Test
        void testEquals() {
            Binary binary1 = Filters.binary("age", Operator.GREATER_THAN_OR_EQUAL, 18);
            Binary binary2 = Filters.binary("age", Operator.GREATER_THAN_OR_EQUAL, 18);
            Binary binary3 = Filters.binary("age", Operator.GREATER_THAN_OR_EQUAL, 21);
            Binary binary4 = Filters.binary("age", Operator.GREATER_THAN, 18);
            Binary binary5 = Filters.binary("height", Operator.GREATER_THAN_OR_EQUAL, 18);

            assertEquals(binary1, binary1);
            assertEquals(binary1, binary2);
            assertNotEquals(binary1, binary3); // Different value
            assertNotEquals(binary1, binary4); // Different operator
            assertNotEquals(binary1, binary5); // Different property
            assertNotEquals(binary1, null);
            assertNotEquals(binary1, "string");
        }

        @Test
        void testEquals_DifferentClass() {
            Binary condition = new Binary("field", Operator.EQUAL, "value");
            assertNotEquals(condition, "string");
        }

        @Test
        void testEquals_DifferentOperator() {
            Binary cond1 = new Binary("field", Operator.EQUAL, "value");
            Binary cond2 = new Binary("field", Operator.NOT_EQUAL, "value");
            assertNotEquals(cond1, cond2);
        }

        @Test
        void testEquals_DifferentPropName() {
            Binary cond1 = new Binary("field1", Operator.EQUAL, "value");
            Binary cond2 = new Binary("field2", Operator.EQUAL, "value");
            assertNotEquals(cond1, cond2);
        }

        @Test
        void testEquals_DifferentPropValue() {
            Binary cond1 = new Binary("field", Operator.EQUAL, "value1");
            Binary cond2 = new Binary("field", Operator.EQUAL, "value2");
            assertNotEquals(cond1, cond2);
        }

        @Test
        void testEquals_EqualObjects() {
            Binary cond1 = new Binary("status", Operator.EQUAL, "active");
            Binary cond2 = new Binary("status", Operator.EQUAL, "active");
            assertEquals(cond1, cond2);
        }

        @Test
        void testEquals_ExactClassNotSubtype() {
            // getClass()-based equals: a raw Binary is NOT equal to a typed subtype (Equal) with identical fields.
            Binary rawEqual = new Binary("a", Operator.EQUAL, 1);
            Equal equal = new Equal("a", 1);

            assertNotEquals(rawEqual, equal);
            assertNotEquals(equal, rawEqual);

            // Same-type equality is unaffected.
            assertEquals(equal, new Equal("a", 1));
        }

        @Test
        void testEquals_InMembershipArrayDifferentContent() {
            Binary cond1 = new Binary("payload", Operator.IN, java.util.List.of(new byte[] { 1, 2 }));
            Binary cond2 = new Binary("payload", Operator.IN, java.util.List.of(new byte[] { 9, 2 }));

            assertNotEquals(cond1, cond2);
            assertNotEquals(cond1, new Binary("payload", Operator.IN, List.of(new byte[] { 1, 2 }, new byte[] { 3 })));
        }

        @Test
        void testEquals_Null() {
            Binary condition = new Binary("field", Operator.EQUAL, "value");
            assertNotEquals(null, condition);
        }

        @Test
        void testEquals_SameObject() {
            Binary condition = new Binary("field", Operator.EQUAL, "value");
            assertEquals(condition, condition);
        }

        /**
         * Array-valued conditions compare by content (N.deepEquals) and hash by content (N.deepHashCode), so
         * equals/hashCode stay consistent even for nested arrays and for the same array instance reused across
         * two conditions (each constructor takes its own snapshot). Fails on a shallow, identity-based equals.
         */
        @Test
        void testEqualsAndHashCode_ArrayValuesUseDeepContentEquality() {
            final byte[] shared = { 1, 2 };
            final Binary fromShared1 = new Binary("payload", Operator.EQUAL, shared);
            final Binary fromShared2 = new Binary("payload", Operator.EQUAL, shared);
            assertEquals(fromShared1, fromShared2);
            assertEquals(fromShared1.hashCode(), fromShared2.hashCode());

            final Binary nested1 = new Binary("payload", Operator.EQUAL, new Object[] { new byte[] { 1 }, "x" });
            final Binary nested2 = new Binary("payload", Operator.EQUAL, new Object[] { new byte[] { 1 }, "x" });
            assertEquals(nested1, nested2);
            assertEquals(nested1.hashCode(), nested2.hashCode());
            assertNotEquals(nested1, new Binary("payload", Operator.EQUAL, new Object[] { new byte[] { 2 }, "x" }));

            final Binary in1 = new Binary("payload", Operator.IN, Arrays.asList(new byte[] { 1 }, new byte[] { 2 }));
            final Binary in2 = new Binary("payload", Operator.IN, Arrays.asList(new byte[] { 1 }, new byte[] { 2 }));
            assertEquals(in1, in2);
            assertEquals(in1.hashCode(), in2.hashCode());
            assertNotEquals(in1, new Binary("payload", Operator.IN, Arrays.asList(new byte[] { 1 }, new byte[] { 3 })));

            // Different array component types with the same numeric content are not equal.
            assertNotEquals(new Binary("payload", Operator.EQUAL, new byte[] { 1 }), new Binary("payload", Operator.EQUAL, new int[] { 1 }));
        }

        @Test
        void testEqualsAndHashCode_InMembershipArrayUsesContentEquality() {
            Binary cond1 = new Binary("payload", Operator.IN, java.util.List.of(new byte[] { 1, 2 }));
            Binary cond2 = new Binary("payload", Operator.IN, java.util.List.of(new byte[] { 1, 2 }));

            assertEquals(cond1, cond2);
            assertEquals(cond1.hashCode(), cond2.hashCode());
        }

        @Test
        void testHashCode() {
            Binary cond1 = new Binary("age", Operator.EQUAL, 25);
            Binary cond2 = new Binary("age", Operator.EQUAL, 25);
            assertEquals(cond1.hashCode(), cond2.hashCode());
        }

        @Test
        void testHashCode_ArrayValueMatchesEquals() {
            Binary cond1 = new Binary("payload", Operator.EQUAL, new byte[] { 1, 2 });
            Binary cond2 = new Binary("payload", Operator.EQUAL, new byte[] { 1, 2 });

            assertEquals(cond1, cond2);
            assertEquals(cond1.hashCode(), cond2.hashCode());
        }

        @Test
        void testHashCode_DifferentValues() {
            Binary cond1 = new Binary("age", Operator.EQUAL, 25);
            Binary cond2 = new Binary("age", Operator.EQUAL, 30);
            assertNotEquals(cond1.hashCode(), cond2.hashCode());
        }

        @Test
        void testHashCodeArrayValueMatchesEquals() {
            Binary binary1 = Filters.binary("payload", Operator.EQUAL, new byte[] { 1, 2 });
            Binary binary2 = Filters.binary("payload", Operator.EQUAL, new byte[] { 1, 2 });

            assertEquals(binary1, binary2);
            assertEquals(binary1.hashCode(), binary2.hashCode());
        }

        @Test
        void testHashCodeWithNull() {
            Binary binary1 = Filters.binary("optional", Operator.EQUAL, null);
            Binary binary2 = Filters.binary("optional", Operator.EQUAL, null);

            assertEquals(binary1.hashCode(), binary2.hashCode());
        }

        @Test
        void testScalarCollectionEqualityRetainsCollectionContract() {
            final java.util.Set<Integer> forward = new java.util.LinkedHashSet<>(Arrays.asList(1, 2));
            final java.util.Set<Integer> reverse = new java.util.LinkedHashSet<>(Arrays.asList(2, 1));
            final Equal first = new Equal("payload", forward);
            final Equal second = new Equal("payload", reverse);

            assertEquals(first, second);
            assertEquals(first.hashCode(), second.hashCode());
            assertNotEquals(first, new Equal("payload", Arrays.asList(1, 2)));
            assertNotEquals(new Equal("payload", Arrays.asList(1, 2)), first);
            assertNotEquals(new Equal("payload", Arrays.asList(1, 2)), new Equal("payload", Arrays.asList(2, 1)));

            for (final Operator operator : new Operator[] { Operator.IN, Operator.NOT_IN }) {
                final Binary firstMember = new Binary("payload", operator, List.of(forward));
                final Binary secondMember = new Binary("payload", operator, List.of(reverse));
                assertEquals(firstMember, secondMember);
                assertEquals(firstMember.hashCode(), secondMember.hashCode());
                assertNotEquals(firstMember, new Binary("payload", operator, List.of(List.of(1, 2))));
            }

            final Binary inFirst = new Binary("payload", Operator.IN, Arrays.asList(new byte[] { 1, 2 }));
            final Binary inSecond = new Binary("payload", Operator.IN, Arrays.asList(new byte[] { 1, 2 }));
            assertEquals(inFirst, inSecond);
            assertEquals(inFirst.hashCode(), inSecond.hashCode());
        }
    }

    @Nested
    class ParametersAndAccessors {
        @Test
        void testCriteriaParametersSkipNullOnlyComparisons() {
            Criteria criteria = Criteria.builder()
                    .where(Filters.and(Filters.eq("deletedAt", null), Filters.is("archivedAt", null), Filters.eq("status", "ACTIVE")))
                    .build();

            List<Object> parameters = criteria.parameters();

            assertEquals(1, parameters.size());
            assertEquals("ACTIVE", parameters.get(0));
        }

        @Test
        void testGetOperator() {
            Binary condition = new Binary("field", Operator.NOT_EQUAL, "value");
            assertEquals(Operator.NOT_EQUAL, condition.operator());
        }

        @Test
        void testGetPropName() {
            Binary condition = new Binary("userName", Operator.LIKE, "%test%");
            assertEquals("userName", condition.propName());
        }

        @Test
        void testGetPropValue_Null() {
            Binary condition = new Binary("field", Operator.IS, null);
            assertNull(condition.propValue());
        }

        @Test
        void testParameters() {
            Binary condition = new Binary("status", Operator.EQUAL, "active");
            List<Object> params = condition.parameters();
            assertEquals(1, params.size());
            assertEquals("active", params.get(0));
        }

        @Test
        void testParameters_WithCondition() {
            SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
            Binary condition = new Binary("userId", Operator.IN, subQuery);
            List<Object> params = condition.parameters();
            assertNotNull(params);
        }

        /**
         * Second-pass locking test: when propValue is a SubQuery, parameters() must delegate
         * to the SubQuery's parameters() (not return the SubQuery as a single parameter).
         */
        @Test
        void testParametersDelegatesToSubQueryPropValue() {
            SubQuery sub = new SubQuery("users", java.util.Arrays.asList("id"), Filters.eq("active", true));
            Binary binary = new Binary("userId", Operator.EQUAL, sub);

            List<Object> params = binary.parameters();

            // SubQuery's condition has one parameter (true). Binary must surface that, not the SubQuery itself.
            assertEquals(1, params.size());
            assertEquals(true, params.get(0));
        }

        @Test
        void testParametersOfSubQueryOperandAreNotSharedAcrossCalls() {
            // `= (subquery)`: the outer Binary must not memoize the inner Binary's per-call array copies, otherwise a
            // mutation through the outer parameters() would leak into every later call.
            final SubQuery subQuery = Filters.subQuery("files", Arrays.asList("id"), Filters.eq("blob", new byte[] { 1, 2 }));
            final Binary eqSub = new Equal("fileId", subQuery);

            final byte[] first = (byte[]) eqSub.parameters().get(0);
            assertEquals(2, first[1]);
            first[1] = 9;
            assertEquals(2, ((byte[]) eqSub.parameters().get(0))[1]);
            assertNotSame(eqSub.parameters(), eqSub.parameters());

            // `= ANY (subquery)`: same guarantee through a quantified operand.
            final Binary eqAny = new Equal("fileId", Filters.any(subQuery));
            ((byte[]) eqAny.parameters().get(0))[0] = 7;
            assertEquals(1, ((byte[]) eqAny.parameters().get(0))[0]);
            assertNotSame(eqAny.parameters(), eqAny.parameters());

            // IN with a nested sub-query element rebuilds as well.
            final Binary inSub = new Binary("fileId", Operator.IN, Arrays.asList(subQuery, 3));
            ((byte[]) inSub.parameters().get(0))[0] = 7;
            assertEquals(1, ((byte[]) inSub.parameters().get(0))[0]);
            assertEquals(3, inSub.parameters().get(1));

            // All-scalar operands keep the O(1) memoized instance.
            final Binary scalar = new Equal("age", 25);
            assertSame(scalar.parameters(), scalar.parameters());
            final Binary scalarIn = new Binary("id", Operator.IN, Arrays.asList(1, 2));
            assertSame(scalarIn.parameters(), scalarIn.parameters());
        }

        @Test
        void testParametersRespectChangesBetweenScalarAndMembershipOperators() {
            final List<Integer> values = List.of(10, 20);
            for (final Operator initial : List.of(Operator.EQUAL, Operator.IN)) {
                final Operator[] reported = { initial };
                final Binary condition = new Binary("id", initial, values) {
                    @Override
                    public Operator operator() {
                        return reported[0];
                    }
                };

                final List<?> scalar = List.of(values);
                assertEquals(initial == Operator.EQUAL ? scalar : values, condition.parameters());

                reported[0] = Operator.NOT_IN;
                assertEquals("id NOT IN (10, 20)", condition.toString());
                assertEquals(values, condition.parameters());
                assertEquals(values, new And(condition).parameters());

                reported[0] = Operator.EQUAL;
                assertEquals(scalar, condition.parameters());
                assertEquals(scalar, new And(condition).parameters());

                reported[0] = null;
                assertTrue(condition.parameters().isEmpty());
                reported[0] = Operator.IN;
                assertEquals(values, condition.parameters());
            }
        }

        @Test
        void testParametersUseOneOperatorSnapshotPerCall() {
            final AtomicInteger calls = new AtomicInteger();
            final Binary condition = new Binary("id", Operator.EQUAL, List.of(1, 2)) {
                @Override
                public Operator operator() {
                    return calls.getAndIncrement() == 0 ? Operator.EQUAL : Operator.IN;
                }
            };

            assertEquals(List.of(List.of(1, 2)), condition.parameters());
            assertEquals(1, calls.get());
            assertEquals(List.of(1, 2), condition.parameters());
            assertEquals(2, calls.get());
        }

        @Test
        void testParametersWithConditionValue() {
            SubQuery subQuery = Filters.subQuery("SELECT MAX(price) FROM products");
            Binary binary = Filters.binary("price", Operator.EQUAL, subQuery);

            List<Object> params = binary.parameters();
            assertEquals(subQuery.parameters(), params);
        }

        @Test
        void testParametersWithLiteralValue() {
            Binary binary = Filters.binary("score", Operator.LESS_THAN, 80.5);
            List<Object> params = binary.parameters();

            assertEquals(1, params.size());
            assertEquals(80.5, params.get(0));
        }

        @Test
        void testPropValueAs() {
            Binary condition = new Binary("age", Operator.GREATER_THAN, 30);
            Integer value = condition.propValueAs(Integer.class);
            assertEquals(Integer.valueOf(30), value);
        }

        @Test
        void testPropValueAs_String() {
            Binary condition = new Binary("name", Operator.EQUAL, "Alice");
            String value = condition.propValueAs(String.class);
            assertEquals("Alice", value);
        }

        @Test
        void testAppendParametersToInCompositeConditions() {
            final Date date = new Date(1_000L);
            final byte[] bytes = { 1, 2 };
            final SubQuery subQuery = new SubQuery("users", List.of("id"), Filters.eq("active", true));

            final And composite = Filters.and(Filters.eq("name", "Alice"), Filters.eq("deletedAt", null), Filters.is("enabled", true),
                    Filters.eq("createdAt", date), Filters.eq("payload", bytes), Filters.eq("userId", subQuery), new Binary("id", Operator.IN, List.of(10, 20)),
                    new Binary("mixed", Operator.NOT_IN, List.of(bytes, subQuery, 30)));

            final List<Object> firstCall = composite.parameters();
            assertEquals(9, firstCall.size());
            assertEquals("Alice", firstCall.get(0));
            assertEquals(1_000L, ((Date) firstCall.get(1)).getTime());
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) firstCall.get(2));
            assertEquals(true, firstCall.get(3));
            assertEquals(10, firstCall.get(4));
            assertEquals(20, firstCall.get(5));
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) firstCall.get(6));
            assertEquals(true, firstCall.get(7));
            assertEquals(30, firstCall.get(8));

            // Mutating defensive copies returned via appendParametersTo must not affect subsequent calls.
            ((Date) firstCall.get(1)).setTime(9_000L);
            ((byte[]) firstCall.get(2))[0] = 9;
            ((byte[]) firstCall.get(6))[1] = 9;

            final List<Object> secondCall = composite.parameters();
            assertEquals(1_000L, ((Date) secondCall.get(1)).getTime());
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) secondCall.get(2));
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) secondCall.get(6));

            // Also verify inside Or with a quantified SubQuery and uninitialized Binary (null operator).
            final Or orComposite = Filters.or(Filters.gt("score", Filters.any(subQuery)), Filters.eq("tag", "vip"));
            assertEquals(List.of(true, "vip"), orComposite.parameters());

            final List<Object> uninitOut = new ArrayList<>();
            new Binary().appendParametersTo(uninitOut);
            assertTrue(uninitOut.isEmpty());

            // A Binary subclass overriding only parameters() stays authoritative when nested.
            final Binary customParams = new Binary("a", Operator.EQUAL, 1) {
                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.of("override");
                }
            };
            assertEquals(List.of("override", 2), Filters.and(customParams, Filters.eq("b", 2)).parameters());
        }
    }

    @Nested
    class Rendering {
        @Test
        void testAllOperators() {
            // Test with various operators
            Binary eq = Filters.binary("prop", Operator.EQUAL, 1);
            Binary ne = Filters.binary("prop", Operator.NOT_EQUAL, 1);
            Binary gt = Filters.binary("prop", Operator.GREATER_THAN, 1);
            Binary ge = Filters.binary("prop", Operator.GREATER_THAN_OR_EQUAL, 1);
            Binary lt = Filters.binary("prop", Operator.LESS_THAN, 1);
            Binary le = Filters.binary("prop", Operator.LESS_THAN_OR_EQUAL, 1);
            Binary like = Filters.binary("prop", Operator.LIKE, "%test%");
            Binary in = Filters.binary("prop", Operator.IN, Arrays.asList(1, 2, 3));

            assertEquals("prop = 1", eq.toString());
            assertEquals("prop != 1", ne.toString());
            assertEquals("prop > 1", gt.toString());
            assertEquals("prop >= 1", ge.toString());
            assertEquals("prop < 1", lt.toString());
            assertEquals("prop <= 1", le.toString());
            assertEquals("prop LIKE '%test%'", like.toString());
            assertTrue(in.toString().contains("prop IN"));
        }

        @Test
        void testDifferentOperators() {
            Binary eq = new Binary("a", Operator.EQUAL, 1);
            Binary gt = new Binary("b", Operator.GREATER_THAN, 2);
            Binary lt = new Binary("c", Operator.LESS_THAN, 3);
            Binary like = new Binary("d", Operator.LIKE, "%test%");

            assertEquals(Operator.EQUAL, eq.operator());
            assertEquals(Operator.GREATER_THAN, gt.operator());
            assertEquals(Operator.LESS_THAN, lt.operator());
            assertEquals(Operator.LIKE, like.operator());
        }

        @Test
        void testEqualNullUsesIsNullWithoutParameters() {
            Equal condition = Filters.eq("deletedAt", null);

            assertEquals("deletedAt IS NULL", condition.toString());
            assertTrue(condition.parameters().isEmpty());
        }

        @Test
        void testInArrayValueRendersAsListAndRejectsInvalidValues() {
            final Binary in = Filters.binary("id", Operator.IN, new int[] { 1, 2 });

            assertEquals("id IN (1, 2)", in.toString());
            assertEquals(Arrays.asList(1, 2), in.parameters());

            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.IN, new int[0]));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.IN, 1));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.NOT_IN, null));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.IN, Arrays.asList(1, null)));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.NOT_IN, new Object[] { 1, null }));
            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.IN, Arrays.asList(1, Filters.eq("x", 2))));
        }

        @Test
        void testInCollectionValueDefensivelyCopied() {
            final List<Integer> values = new ArrayList<>(Arrays.asList(1));
            final Binary in = Filters.binary("id", Operator.IN, values);
            final int hash = in.hashCode();

            values.add(2);
            values.clear();

            assertEquals("id IN (1)", in.toString());
            assertEquals(Arrays.asList(1), in.parameters());
            assertEquals(hash, in.hashCode());
        }

        @Test
        void testInCollectionValueRendersAsListAndFlattensParameters() {
            Binary in = Filters.binary("prop", Operator.IN, Arrays.asList(1, 2, 3));
            Binary notIn = Filters.binary("prop", Operator.NOT_IN, Arrays.asList("a", "b"));

            assertEquals("prop IN (1, 2, 3)", in.toString());
            assertEquals(Arrays.asList(1, 2, 3), in.parameters());
            assertEquals("prop NOT IN ('a', 'b')", notIn.toString());
            assertEquals(Arrays.asList("a", "b"), notIn.parameters());
        }

        /**
         * Operator.IN with a Condition propValue is supported: the subquery renders parenthesized
         * after IN, and parameters() delegates to the subquery's own parameters (mirrors
         * testParametersDelegatesToSubQueryPropValue, which covers EQUAL).
         */
        @Test
        void testInOperatorWithSubQueryPropValue() {
            Binary rendered = Filters.binary("id", Operator.IN, Filters.subQuery("SELECT id FROM x"));

            assertEquals("id IN (SELECT id FROM x)", rendered.toSql(NamingPolicy.NO_CHANGE));

            SubQuery sub = new SubQuery("users", Arrays.asList("id"), Filters.eq("active", true));
            Binary binary = Filters.binary("userId", Operator.IN, sub);

            List<Object> params = binary.parameters();

            assertEquals(1, params.size());
            assertEquals(true, params.get(0));
        }

        /**
         * A Boolean IS/IS NOT operand is normalized to the SQL truth-value keyword so that no rendering path
         * ever emits {@code x IS ?}; the result is indistinguishable from {@code Filters.isTrue/isFalse}.
         */
        @Test
        void testIsBooleanOperandIsNormalizedToKeywordAndNeverBound() {
            final Binary isTrue = new Binary("active", Operator.IS, true);
            assertEquals("active IS TRUE", isTrue.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(isTrue.parameters().isEmpty());
            assertEquals(SqlExpression.of("TRUE"), isTrue.propValue());

            // propValue() exposes the normalized keyword expression, not the original Boolean;
            // propValueAs(SqlExpression.class) returns it directly and propValueAs(Boolean.class) converts it via N.convert.
            final Is is = new Is("x", true);
            assertTrue(is.propValue() instanceof SqlExpression);
            assertEquals("TRUE", ((SqlExpression) is.propValue()).literal());
            assertEquals("TRUE", is.propValueAs(SqlExpression.class).literal());
            assertEquals(Boolean.TRUE, is.propValueAs(Boolean.class));
            assertEquals(true, is.propValueAs(boolean.class));
            assertEquals("FALSE", ((SqlExpression) new IsNot("x", false).propValue()).literal());
            assertEquals(Boolean.FALSE, new IsNot("x", false).propValueAs(Boolean.class));
            assertEquals(false, new IsNot("x", false).propValueAs(boolean.class));

            final Binary isNotFalse = Filters.binary("active", Operator.IS_NOT, false);
            assertEquals("active IS NOT FALSE", isNotFalse.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(isNotFalse.parameters().isEmpty());

            assertEquals(Filters.isTrue("active"), Filters.is("active", true));
            assertEquals(Filters.isTrue("active").hashCode(), Filters.is("active", true).hashCode());
            assertEquals(Filters.isFalse("active"), Filters.is("active", false));
            assertNotEquals(Filters.is("active", true), Filters.is("active", false));

            // Booleans are still ordinary bind values for every other comparison operator.
            assertEquals(List.of(true), new Binary("active", Operator.EQUAL, true).parameters());
        }

        @Test
        void testIsNotNullUsesKeywordFormWithoutParameters() {
            IsNot condition = Filters.isNot("deletedAt", null);

            assertEquals("deletedAt IS NOT NULL", condition.toString());
            assertTrue(condition.parameters().isEmpty());
        }

        @Test
        void testIsNullUsesKeywordFormWithoutParameters() {
            Is condition = Filters.is("deletedAt", null);

            assertEquals("deletedAt IS NULL", condition.toString());
            assertTrue(condition.parameters().isEmpty());
        }

        @Test
        void testNotEqualNullUsesIsNotNullWithoutParameters() {
            NotEqual condition = Filters.ne("deletedAt", null);

            assertEquals("deletedAt IS NOT NULL", condition.toString());
            assertTrue(condition.parameters().isEmpty());
        }

        @Test
        void testToSqlPreservesLeadingAndTrailingUnderscoreRuns() {
            // Binary.toSql must convert the property name through QueryUtil.convertIdentifier (like SqlExpression
            // and the builders do) so leading/trailing '_' runs survive instead of being stripped by NamingPolicy.
            assertEquals("_id = 1", Filters.eq("_id", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_id != 1", Filters.ne("_id", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name_ > 1", Filters.gt("firstName_", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("__v LIKE 'a%'", Filters.like("__v", "a%").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_id IS NULL", Filters.isNull("_id").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_id IS NOT NULL", Filters.isNotNull("_id").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_id IS NULL", new Binary("_id", Operator.EQUAL, null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_id IS NOT NULL", new Binary("_id", Operator.NOT_EQUAL, null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_id IN (1, 2)", new Binary("_id", Operator.IN, Arrays.asList(1, 2)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_ = 1", Filters.eq("_", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("__ = 1", Filters.eq("__", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_1 = 1", Filters.eq("_1", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_1 IS NULL", Filters.isNull("_1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.__v = 1", Filters.eq("t.__v", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_first_name = 1", Filters.eq("_firstName", 1).toSql(NamingPolicy.SNAKE_CASE));

            assertEquals("_ID = 1", Filters.eq("_id", 1).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("FIRST_NAME_ > 1", Filters.gt("firstName_", 1).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("__V LIKE 'a%'", Filters.like("__v", "a%").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("_ID IS NULL", Filters.isNull("_id").toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("_ = 1", Filters.eq("_", 1).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("_1 = 1", Filters.eq("_1", 1).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("T.__V = 1", Filters.eq("t.__v", 1).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));

            // ON conditions render through Binary as well
            assertEquals("ON _id = o._user_id", Filters.on("_id", "o._userId").toSql(NamingPolicy.SNAKE_CASE));

            // parity with the builder path (bind-free condition so the two strings compare directly)
            final Condition isNull = Filters.isNull("_id");
            assertEquals("SELECT * FROM t WHERE " + isNull.toSql(NamingPolicy.SNAKE_CASE), PSC.select("*").from("t").where(isNull).build().query());
        }

        @Test
        void testToString() {
            Binary binary = Filters.binary("name", Operator.NOT_EQUAL, "Test");
            String result = binary.toString();

            assertEquals("name != 'Test'", result);
        }

        /**
         * Pass-3 regression: a {@link Character} value must be quoted; in particular a single-quote
         * character must be escaped, otherwise it would terminate the surrounding literal.
         */
        @Test
        void testToString_CharacterValueIsQuoted() {
            Binary binary = new Binary("c", Operator.EQUAL, '\'');
            String result = binary.toSql(NamingPolicy.NO_CHANGE);

            assertEquals("c = ''''", result);
        }

        // ---------------------------------------------------------------------
        // Third-pass review (SQL-escaping): Binary.toString() must produce safe SQL.
        // ---------------------------------------------------------------------

        /**
         * Pass-3 regression: a {@link java.util.Date} value used in a Binary condition must render
         * as a quoted SQL date literal, not Java's {@code Date.toString()} form.
         */
        @Test
        void testToString_DateValueIsQuotedISOLiteral() {
            Binary binary = new Binary("orderDate", Operator.EQUAL, new java.util.Date(0L));
            String result = binary.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(result.contains("'"), "Date value must be wrapped in quotes, got: " + result);
            assertTrue(!result.contains("Wed Dec") && !result.contains("Thu Jan") && !result.contains("PST") && !result.contains("PDT"),
                    "Output must not contain Java's Date.toString() form, got: " + result);
        }

        /**
         * Pass-3 regression: NaN / Infinity must not be silently emitted as a bare {@code NaN} /
         * {@code Infinity} token; callers should use {@link IsNaN} / {@link IsInfinite} instead.
         */
        @Test
        void testToString_NaNValueIsRejected() {
            Binary binary = new Binary("v", Operator.EQUAL, Double.NaN);
            assertThrows(IllegalArgumentException.class, () -> binary.toSql(NamingPolicy.NO_CHANGE));

            Binary binary2 = new Binary("v", Operator.EQUAL, Double.POSITIVE_INFINITY);
            assertThrows(IllegalArgumentException.class, () -> binary2.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToString_NoChange() {
            Binary condition = new Binary("userName", Operator.EQUAL, "Alice");
            String result = condition.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(result.contains("userName"));
            assertTrue(result.contains("Alice"));
            assertTrue(result.contains("="));
        }

        @Test
        void testToString_SnakeCase() {
            Binary condition = new Binary("userName", Operator.GREATER_THAN, "Bob");
            String result = condition.toSql(NamingPolicy.SNAKE_CASE);
            assertTrue(result.contains("user_name"));
        }

        /**
         * A SQL-standard string literal preserves a backslash rather than introducing a second,
         * value-changing backslash. Database modes with non-standard backslash escapes require a
         * dialect-aware renderer or, preferably, a bound parameter.
         */
        @Test
        void testToString_TrailingBackslashIsPreserved() {
            Binary binary = new Binary("name", Operator.EQUAL, "x" + (char) 92);
            String result = binary.toSql(NamingPolicy.NO_CHANGE);

            assertEquals("name = 'x\\'", result);
        }

        @Test
        void testToString_WithSubQueryAddsParentheses() {
            Binary condition = new Binary("userId", Operator.EQUAL, Filters.subQuery("SELECT id FROM users"));
            String result = condition.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(result.contains("= (SELECT id FROM users)"));
        }

        /**
         * Rendering the same instance with alternating naming policies must always return the value for the
         * requested policy. (Originally guarded the since-removed single-slot toString cache; kept because the
         * per-policy rendering contract must hold regardless of any internal memoization.)
         */
        @Test
        void testToStringReturnsValuePerNamingPolicy() {
            Binary binary = Filters.binary("firstName", Operator.LIKE, "John%");

            for (int i = 0; i < 100; i++) {
                assertEquals("firstName LIKE 'John%'", binary.toSql(NamingPolicy.NO_CHANGE));
                assertEquals("first_name LIKE 'John%'", binary.toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("FIRST_NAME LIKE 'John%'", binary.toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            }
        }

        @Test
        void testToStringWithConditionValue() {
            SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE active = true");
            Binary binary = Filters.binary("user_id", Operator.IN, subQuery);
            String result = binary.toString();

            assertTrue(result.contains("user_id IN"));
            assertTrue(result.contains("SELECT id FROM users WHERE active = true"));
        }

        @Test
        void testToStringWithNamingPolicy() {
            Binary binary = Filters.binary("firstName", Operator.LIKE, "John%");
            String result = binary.toSql(NamingPolicy.SNAKE_CASE);

            assertEquals("first_name LIKE 'John%'", result);
        }

        @Test
        void testToStringWithNull() {
            Binary binary = Filters.binary("deleted", Operator.EQUAL, null);
            String result = binary.toString();

            assertEquals("deleted IS NULL", result);
        }

        @Test
        void testToStringWithNullAndEqualOperator() {
            Binary condition = new Binary("deletedAt", Operator.EQUAL, null);
            String result = condition.toSql(NamingPolicy.NO_CHANGE);
            assertEquals("deletedAt IS NULL", result);
        }

        @Test
        void testToStringWithNullAndNotEqual() {
            Binary binary = Filters.binary("deleted", Operator.NOT_EQUAL, null);
            String result = binary.toString();

            assertEquals("deleted IS NOT NULL", result);
        }

        @Test
        void testToStringWithNullAndNotEqualAnsi() {
            Binary binary = new Binary("deleted", Operator.NOT_EQUAL_ANSI, null);

            assertEquals("deleted IS NOT NULL", binary.toSql(null));
        }

        @Test
        void testToStringWithNullAndNotEqualOperator() {
            Binary condition = new Binary("deletedAt", Operator.NOT_EQUAL, null);
            String result = condition.toSql(NamingPolicy.NO_CHANGE);
            assertEquals("deletedAt IS NOT NULL", result);
        }

        @Test
        void testToStringWithNumber() {
            Binary binary = Filters.binary("amount", Operator.GREATER_THAN, 1000);
            String result = binary.toString();

            assertEquals("amount > 1000", result);
        }

        /**
         * Second-pass locking test: when propValue is a SubQuery, toString() must wrap the
         * subquery in parentheses so the rendered SQL is valid.
         */
        @Test
        void testToStringWrapsSubQueryPropValueInParens() {
            SubQuery sub = new SubQuery("users", java.util.Arrays.asList("id"), Filters.eq("active", true));
            Binary binary = new Binary("userId", Operator.EQUAL, sub);

            String result = binary.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(result.contains("(SELECT"), "subquery must be wrapped in parens: " + result);
            assertTrue(result.endsWith(")"), "subquery should end with closing paren: " + result);
        }
    }

    @Nested
    class SnapshotsAndAccessors {
        // Characterisation (R16-02): an all-scalar IN membership list exposes the membership values themselves as the
        // memoized, unmodifiable parameter list; a Date element still forces a fresh defensive copy on every call.
        @Test
        void testAllScalarInParametersAreMemoizedUnmodifiableAndEqualToPropValue() {
            final Binary condition = new Binary("id", Operator.IN, Arrays.asList(1, 2, 3));

            final ImmutableList<Object> parameters = condition.parameters();
            assertEquals(Arrays.asList(1, 2, 3), parameters);
            assertEquals(condition.propValue(), parameters);
            assertSame(parameters, condition.parameters());
            assertThrows(UnsupportedOperationException.class, () -> parameters.add(4));
            assertThrows(UnsupportedOperationException.class, () -> parameters.set(0, 9));
            assertEquals(Arrays.asList(1, 2, 3), condition.parameters());
            assertEquals("id IN (1, 2, 3)", condition.toString());

            final Binary fromArray = new Binary("id", Operator.NOT_IN, new int[] { 7, 8 });
            assertEquals(Arrays.asList(7, 8), fromArray.parameters());
            assertSame(fromArray.parameters(), fromArray.parameters());
            assertThrows(UnsupportedOperationException.class, () -> fromArray.parameters().clear());

            final Date date = new Date(1_000L);
            final Binary dated = new Binary("createdOn", Operator.IN, Arrays.asList(date, 2));
            assertNotSame(dated.parameters(), dated.parameters());
            assertNotSame(date, dated.parameters().get(0));
            assertNotSame(dated.parameters().get(0), dated.parameters().get(0));
            ((Date) dated.parameters().get(0)).setTime(4_000L);
            assertEquals(1_000L, ((Date) dated.parameters().get(0)).getTime());
        }

        @Test
        void testApplicationDefinedMutableValueRetainsBindingIdentity() {
            final StringBuilder customValue = new StringBuilder("value");
            final Binary condition = new Binary("custom", Operator.EQUAL, customValue);

            assertSame(customValue, condition.propValue());
            assertSame(customValue, condition.parameters().get(0));
        }

        @Test
        void testCyclicObjectArrayIsRejectedInsteadOfRecursingIndefinitely() {
            final Object[] cyclic = new Object[1];
            cyclic[0] = cyclic;

            assertThrows(IllegalArgumentException.class, () -> new Binary("payload", Operator.EQUAL, cyclic));
            assertThrows(IllegalArgumentException.class, () -> new Binary("payload", Operator.IN, Collections.singletonList(cyclic)));
        }

        @Test
        void testInArraySnapshotAllowsCustomDateToCloneAsBaseType() {
            final class EventDate extends Date {
                private static final long serialVersionUID = 1L;

                EventDate(final long millis) {
                    super(millis);
                }

                @Override
                public Date clone() {
                    return new Date(getTime());
                }
            }

            final EventDate[] dates = { new EventDate(1234) };
            final Binary in = new Binary("createdAt", Operator.IN, dates);
            dates[0].setTime(5678);
            assertEquals(List.of(new Date(1234)), in.parameters());
            assertEquals(List.of(new Date(1234)), in.propValue());
        }

        @Test
        void testInCollectionSnapshotsMutableElementsAndDefensivelyExposesThem() {
            final byte[] member = { 1, 2 };
            final Binary in = Filters.binary("payload", Operator.IN, Arrays.asList(member));
            final int hash = in.hashCode();

            member[0] = 9;
            ((byte[]) ((List<?>) in.propValue()).get(0))[1] = 9;
            ((byte[]) in.parameters().get(0))[0] = 9;

            assertEquals(new Binary("payload", Operator.IN, Arrays.asList(new byte[] { 1, 2 })), in);
            assertEquals(hash, in.hashCode());
            assertEquals(1, ((byte[]) ((List<?>) in.propValue()).get(0))[0]);
            assertEquals(2, ((byte[]) in.parameters().get(0))[1]);
        }

        @Test
        void testInCollectionValidatesTheDefensiveSnapshotIsNonEmpty() {
            final AbstractCollection<Integer> liveValues = new AbstractCollection<>() {
                @Override
                public Iterator<Integer> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> Filters.binary("id", Operator.IN, liveValues));
        }

        @Test
        void testMembershipAccessorsReuseTheOwnedImmutableScalarSnapshot() {
            for (final Operator operator : List.of(Operator.IN, Operator.NOT_IN)) {
                final List<Integer> source = new ArrayList<>(List.of(1, 2, 3));
                final Binary condition = new Binary("id", operator, source);
                final List<?> exposed = (List<?>) condition.propValue();
                source.clear();

                assertSame(exposed, condition.propValue());
                assertSame(exposed, condition.propValueAs(List.class));
                assertSame(exposed, condition.parameters());
                assertEquals(List.of(1, 2, 3), exposed);
                assertThrows(UnsupportedOperationException.class, exposed::clear);
                assertEquals(List.of(1, 2, 3), condition.parameters());
                assertEquals("id " + operator + " (1, 2, 3)", condition.toString());
            }
        }

        @Test
        void testMembershipSqlExpressionSubclassContributesNoParameters() {
            // SqlExpression.parameters() is final, so a subclass occupies a slot without binding a value.
            final SqlExpression expression = new SqlExpression("custom_expression") {
            };
            final Binary condition = new Binary("id", Operator.IN, List.of(expression, 7));

            final List<?> exposed = (List<?>) condition.propValue();
            final List<?> typedExposure = condition.propValueAs(List.class);
            assertSame(exposed, typedExposure);
            assertSame(expression, exposed.get(0));
            assertSame(expression, typedExposure.get(0));
            assertThrows(UnsupportedOperationException.class, exposed::clear);
            assertThrows(UnsupportedOperationException.class, typedExposure::clear);
            assertEquals(List.of(7), condition.parameters());
            assertSame(condition.parameters(), condition.parameters());
            assertEquals("id IN (custom_expression, 7)", condition.toString());
        }

        @Test
        void testMutableArrayValueIsSnapshottedAndDefensivelyExposed() {
            final byte[] value = { 1, 2 };
            final Binary condition = new Binary("payload", Operator.EQUAL, value);
            final int hash = condition.hashCode();

            value[0] = 9;
            ((byte[]) condition.propValue())[1] = 9;
            ((byte[]) condition.parameters().get(0))[0] = 9;

            final Binary originalSnapshot = new Binary("payload", Operator.EQUAL, new byte[] { 1, 2 });
            assertEquals(originalSnapshot, condition);
            assertEquals(hash, condition.hashCode());
            assertEquals(1, ((byte[]) condition.propValue())[0]);
            assertEquals(2, ((byte[]) condition.parameters().get(0))[1]);
        }

        @Test
        void testMutableCalendarValueIsSnapshottedAndDefensivelyExposed() {
            final java.util.Calendar value = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
            value.setTimeInMillis(1_000L);
            final Binary condition = new Binary("createdAt", Operator.EQUAL, value);

            value.setTimeInMillis(2_000L);
            ((java.util.Calendar) condition.propValue()).setTimeInMillis(3_000L);
            ((java.util.Calendar) condition.parameters().get(0)).setTimeInMillis(4_000L);

            assertEquals(1_000L, ((java.util.Calendar) condition.propValue()).getTimeInMillis());
            assertEquals(1_000L, ((java.util.Calendar) condition.parameters().get(0)).getTimeInMillis());
        }

        @Test
        void testMutableDateValueIsSnapshottedAndDefensivelyExposed() {
            final java.util.Date value = new java.util.Date(1_000L);
            final Binary condition = new Binary("createdAt", Operator.EQUAL, value);
            final int hash = condition.hashCode();

            value.setTime(2_000L);
            ((java.util.Date) condition.propValue()).setTime(3_000L);
            ((java.util.Date) condition.parameters().get(0)).setTime(4_000L);

            assertEquals(new Binary("createdAt", Operator.EQUAL, new java.util.Date(1_000L)), condition);
            assertEquals(hash, condition.hashCode());
            assertEquals(1_000L, ((java.util.Date) condition.propValue()).getTime());
            assertEquals(1_000L, ((java.util.Date) condition.parameters().get(0)).getTime());
        }

        @Test
        void testMutableMembershipValuesStayIsolatedAcrossAccessorsAndParameters() {
            for (final Operator operator : List.of(Operator.IN, Operator.NOT_IN)) {
                final byte[] bytes = { 1, 2 };
                final Date date = new Date(2_000L);
                final Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                calendar.setTimeInMillis(3_000L);
                final Object[] nested = { new int[] { 4, 5 } };
                final Binary condition = new Binary("value", operator, List.of(bytes, date, calendar, nested));
                final int hash = condition.hashCode();

                bytes[0] = 9;
                date.setTime(9_000L);
                calendar.setTimeInMillis(9_000L);
                ((int[]) nested[0])[0] = 9;

                final List<?> exposed = (List<?>) condition.propValue();
                final List<?> parameters = condition.parameters();
                assertNotSame(exposed, condition.propValue());
                assertNotSame(exposed.get(0), parameters.get(0));
                assertThrows(UnsupportedOperationException.class, exposed::clear);

                for (final List<?> view : List.of(exposed, parameters)) {
                    ((byte[]) view.get(0))[0] = 8;
                    ((Date) view.get(1)).setTime(8_000L);
                    ((Calendar) view.get(2)).setTimeInMillis(8_000L);
                    ((int[]) ((Object[]) view.get(3))[0])[0] = 8;
                }

                for (final List<?> view : List.of(condition.propValueAs(List.class), condition.parameters())) {
                    assertArrayEquals(new byte[] { 1, 2 }, (byte[]) view.get(0));
                    assertEquals(2_000L, ((Date) view.get(1)).getTime());
                    assertEquals(3_000L, ((Calendar) view.get(2)).getTimeInMillis());
                    assertArrayEquals(new int[] { 4, 5 }, (int[]) ((Object[]) view.get(3))[0]);
                }
                assertEquals(hash, condition.hashCode());
            }
        }

        @Test
        void testOverriddenMembershipOperatorDoesNotExposeARetainedScalarCollection() {
            for (final Operator membershipOperator : List.of(Operator.IN, Operator.NOT_IN)) {
                final List<Integer> source = new ArrayList<>(List.of(1, 2, 3));
                final Binary condition = new Binary("id", Operator.EQUAL, source) {
                    @Override
                    public Operator operator() {
                        return membershipOperator;
                    }
                };

                assertEquals(membershipOperator, condition.operator());
                final List<?> exposed = (List<?>) condition.propValue();
                final List<?> typedExposure = condition.propValueAs(List.class);
                assertNotSame(source, exposed);
                assertNotSame(exposed, typedExposure);
                assertEquals(List.of(1, 2, 3), exposed);
                assertEquals(exposed, typedExposure);
                assertThrows(UnsupportedOperationException.class, exposed::clear);
                assertThrows(UnsupportedOperationException.class, typedExposure::clear);
                assertEquals(List.of(1, 2, 3), source);
                // Only the constructor's operator can establish ownership of a membership list.
                final List<Object> params = condition.parameters();
                assertEquals(List.of(1, 2, 3), params);
                source.set(0, 9);
                assertEquals(List.of(1, 2, 3), exposed);
                assertEquals(List.of(1, 2, 3), typedExposure);
                assertEquals(List.of(1, 2, 3), params);
                // Earlier snapshots stay immutable. The next expansion must agree with the
                // current SQL, exactly as it does when the condition is inside a junction.
                assertEquals("id " + membershipOperator + " (9, 2, 3)", condition.toString());
                assertEquals(List.of(9, 2, 3), condition.parameters());
                assertEquals(condition.parameters(), new And(condition).parameters());
                assertThrows(UnsupportedOperationException.class, () -> params.add(4));
            }
        }

        @Test
        void testSafeValueAccessors() {
            Binary condition = new Binary("age", Operator.EQUAL, 30);
            assertEquals(30, condition.propValue());
            assertEquals(Integer.valueOf(30), condition.propValueAs(Integer.class));
            assertEquals(30, condition.propValueAs(int.class));
            assertEquals(Long.valueOf(30L), condition.propValueAs(Long.class));
            assertEquals("30", condition.propValueAs(String.class));
            assertThrows(IllegalArgumentException.class, () -> condition.propValueAs(SubQuery.class));
            assertThrows(IllegalArgumentException.class, () -> condition.propValueAs(null));
            assertThrows(NumberFormatException.class, () -> new Binary("code", Operator.EQUAL, "abc").propValueAs(Integer.class));

            Binary nullCondition = new Binary("age", Operator.EQUAL, null);
            assertNull(nullCondition.propValueAs(Integer.class));
            assertEquals(0, nullCondition.propValueAs(int.class));
            assertEquals(false, nullCondition.propValueAs(boolean.class));
        }

        @Test
        void testScalarCollectionValueRetainsItsTypeAndBindingIdentity() {
            final java.util.Set<Integer> value = new java.util.LinkedHashSet<>(Arrays.asList(1, 2));
            final Equal condition = new Equal("payload", value);

            assertSame(value, condition.propValue());
            assertSame(value, condition.propValueAs(java.util.Set.class));
            assertSame(value, condition.parameters().get(0));
            assertSame(condition.parameters(), condition.parameters());
            assertSame(value, PSC.select("id").from("records").where(condition).build().parameters().get(0));

            final ArrayList<Integer> listValue = new ArrayList<>(Arrays.asList(1, 2));
            assertSame(listValue, new NotEqual("payload", listValue).propValueAs(ArrayList.class));
        }
    }

    @Nested
    class UncoveredPaths {
        @Test
        void testEqualHashCollapsesAZeroSumToOne() {
            final String propName = "age";
            int prefix = 17;
            prefix = (prefix * 31) + propName.hashCode();
            prefix = (prefix * 31) + Operator.EQUAL.hashCode();

            // The pre-saturation sum is 0 exactly when the integer value is the negation of that prefix.
            assertEquals(1, new Equal(propName, -(prefix * 31)).hashCode());
        }

        @Test
        void testInOperandThatIsNotACollectionUsesDeepEquals() {
            final Binary expression = new Binary("id", Operator.IN, new SqlExpression("(SELECT 1)"));
            final Binary differentExpression = new Binary("id", Operator.IN, new SqlExpression("(SELECT 2)"));
            final Binary membership = new Binary("id", Operator.IN, List.of(1));

            assertNotEquals(expression, differentExpression);
            assertNotEquals(expression, membership);
        }

        @Test
        void testOverriddenOperatorParticipatesInConditionEqualityAndHashCode() {
            // Both instances of each pair share one runtime class and identical operands, so only the operator() they report
            // can make them unequal (comparing a base instance with a subclass would be decided by the exact-class check).
            final SubQuery sq = new SubQuery("SELECT 1");
            final Binary sharedOperand = new Binary("age", Operator.EQUAL, 10);

            final class ReportedBinary extends Binary {
                private final Operator reported;

                ReportedBinary(final Operator reported) {
                    super("age", Operator.EQUAL, 10);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final class ReportedBetween extends Between {
                private final Operator reported;

                ReportedBetween(final Operator reported) {
                    super("age", 1, 10);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final class ReportedIn extends In {
                private final Operator reported;

                ReportedIn(final Operator reported) {
                    super("age", List.of(1, 2));
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final class ReportedInSubQuery extends InSubQuery {
                private final Operator reported;

                ReportedInSubQuery(final Operator reported) {
                    super("age", sq);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final class ReportedCell extends Where {
                private final Operator reported;

                ReportedCell(final Operator reported) {
                    super(sharedOperand);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final class ReportedNot extends Not {
                private final Operator reported;

                ReportedNot(final Operator reported) {
                    super(sharedOperand);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final class ReportedJunction extends And {
                private final Operator reported;

                ReportedJunction(final Operator reported) {
                    super(sharedOperand);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            assertOperatorDecidesEquality(new ReportedBinary(Operator.EQUAL), new ReportedBinary(Operator.EQUAL), new ReportedBinary(Operator.NOT_EQUAL));
            assertOperatorDecidesEquality(new ReportedBetween(Operator.BETWEEN), new ReportedBetween(Operator.BETWEEN),
                    new ReportedBetween(Operator.NOT_BETWEEN));
            assertOperatorDecidesEquality(new ReportedIn(Operator.IN), new ReportedIn(Operator.IN), new ReportedIn(Operator.NOT_IN));
            assertOperatorDecidesEquality(new ReportedInSubQuery(Operator.IN), new ReportedInSubQuery(Operator.IN), new ReportedInSubQuery(Operator.NOT_IN));
            assertOperatorDecidesEquality(new ReportedCell(Operator.WHERE), new ReportedCell(Operator.WHERE), new ReportedCell(Operator.HAVING));
            assertOperatorDecidesEquality(new ReportedNot(Operator.NOT), new ReportedNot(Operator.NOT), new ReportedNot(Operator.NOT_OP));
            assertOperatorDecidesEquality(new ReportedJunction(Operator.AND), new ReportedJunction(Operator.AND), new ReportedJunction(Operator.OR));
        }

        private void assertOperatorDecidesEquality(final Condition first, final Condition same, final Condition otherOperator) {
            assertEquals(first.getClass(), otherOperator.getClass());
            assertEquals(first, same);
            assertEquals(first.hashCode(), same.hashCode());
            assertNotEquals(first, otherOperator);
            assertNotEquals(otherOperator, first);
        }

        @Test
        void testSubclassReportingMembershipOperatorCopiesMutableElementsPerCall() {
            // Built under EQUAL, so the scalar collection still belongs to the caller; operator() reports IN, so parameters()
            // expands it and must hand out a fresh Date copy on every call, exactly as an enclosing And does.
            final class ReportsIn extends Binary {
                ReportsIn(final Object value) {
                    super("x", Operator.EQUAL, value);
                }

                @Override
                public Operator operator() {
                    return Operator.IN;
                }
            }

            final ReportsIn cond = new ReportsIn(List.of(new java.util.Date(0)));
            final java.util.Date first = (java.util.Date) cond.parameters().get(0);
            first.setTime(999);

            assertEquals(0L, ((java.util.Date) cond.parameters().get(0)).getTime());
            assertEquals(0L, ((java.util.Date) new And(cond, new Equal("y", 1)).parameters().get(0)).getTime());

            // A nested condition's parameters are read on every call, directly and through a composite alike.
            final AtomicInteger calls = new AtomicInteger();
            final SubQuery perCall = new SubQuery("SELECT ?", List.of(0)) {
                @Override
                public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                    return com.landawn.abacus.util.ImmutableList.of(calls.incrementAndGet());
                }
            };
            final ReportsIn nested = new ReportsIn(List.of(perCall));
            assertEquals(List.of(1), nested.parameters());
            assertEquals(List.of(2), nested.parameters());
            assertEquals(List.of(3, 1), new And(nested, new Equal("y", 1)).parameters());
        }

        @Test
        void testSharedSqlExpressionInOperandsMatchByIdentity() {
            final SqlExpression shared = new SqlExpression("(SELECT 1)");
            final Binary left = new Binary("id", Operator.IN, shared);
            final Binary right = new Binary("id", Operator.IN, shared);

            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testSubclassReportingScalarOperatorKeepsOwnedMembershipListsReadOnly() {
            final Binary scalar = new Binary("payload", Operator.NOT_IN, new int[] { 1, 2 }) {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }
            };

            final List<Object> appended = new ArrayList<>();
            scalar.appendParametersTo(appended);
            final Object bound = PSC.select("id").from("records").where(scalar).build().parameters().get(0);
            for (final Object view : List.of(scalar.propValue(), scalar.propValueAs(List.class), scalar.parameters().get(0), appended.get(0),
                    new And(scalar).parameters().get(0), bound)) {
                final List<?> values = (List<?>) view;
                assertEquals(List.of(1, 2), values);
                // A fixed-size Arrays.asList backing accepts set(), even though clear() would throw.
                assertThrows(UnsupportedOperationException.class, () -> values.set(0, null));
            }
        }

        @Test
        void testSubclassReportingScalarOperatorProtectsOwnedMembershipElements() {
            final Binary scalar = new Binary("payload", Operator.IN, List.of(new byte[] { 1 })) {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }
            };

            final int hash = scalar.hashCode();
            for (final Object exposed : List.of(scalar.propValue(), scalar.propValueAs(List.class), scalar.parameters().get(0),
                    new And(scalar).parameters().get(0))) {
                final List<?> values = (List<?>) exposed;
                assertArrayEquals(new byte[] { 1 }, (byte[]) values.get(0));
                ((byte[]) values.get(0))[0] = 9;
            }

            assertArrayEquals(new byte[] { 1 }, (byte[]) scalar.propValueAs(List.class).get(0));
            assertEquals(hash, scalar.hashCode());
        }
    }

    // R13-1: an expression property name was converted as one identifier ("count(distinct_user_id) > 5"); only its
    // identifiers are converted now, as the builders and SqlExpression do, while identifier names render as before.
    @Test
    void testExpressionPropNameConvertsOnlyItsIdentifiers() {
        assertEquals("COUNT(DISTINCT user_id) > 5", Filters.gt("COUNT(DISTINCT userId)", 5).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("COALESCE(nick_name, 'N/A') = 'x'", Filters.eq("COALESCE(nickName, 'N/A')", "x").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("my_json->>'aB' = 'v'", Filters.eq("myJson->>'aB'", "v").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("#temp.first_name = 5", Filters.eq("#temp.firstName", 5).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("t.first_name IS NULL", Filters.eq("t.firstName", null).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("COUNT(DISTINCT userId) > 5", Filters.gt("COUNT(DISTINCT userId)", 5).toSql(NamingPolicy.NO_CHANGE));
    }

    // V3-2: a '#' inside an expression property name was read as a comment and truncated the rendering ("COUNT(user > 5",
    // unbalanced; "a > 5"); the name keeps every character now, and the line comment it may open is ended before the operator.
    @Test
    void testExpressionPropNameWithAHashKeepsItsText() {
        assertEquals("count(user#id)\n > 5", Filters.gt("COUNT(user#id)", 5).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("a#b_+_c\n > 5", Filters.gt("a#b + c", 5).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("my_data #> '{a}' = 'x'", Filters.eq("myData #> '{a}'", "x").toSql(NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testPlainSqlExpressionInsideInAndNotInMemoizesParametersAndAppendsCorrectly() {
        final SqlExpression expr = SqlExpression.of("UPPER(fallbackCode)");
        final Binary inMixed = new Binary("code", Operator.IN, List.of("a", expr, "c"));
        final Binary notInMixed = new Binary("code", Operator.NOT_IN, new Object[] { expr, "x" });

        assertEquals("code IN ('a', UPPER(fallback_code), 'c')", inMixed.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("code NOT IN (UPPER(fallback_code), 'x')", notInMixed.toSql(NamingPolicy.SNAKE_CASE));

        // Plain SqlExpression elements contribute no bound parameters and allow parameter memoization.
        final ImmutableList<Object> inParams = inMixed.parameters();
        assertEquals(List.of("a", "c"), inParams);
        assertSame(inParams, inMixed.parameters());

        final ImmutableList<Object> notInParams = notInMixed.parameters();
        assertEquals(List.of("x"), notInParams);
        assertSame(notInParams, notInMixed.parameters());

        // appendParametersTo must skip plain SqlExpression elements directly and inside composites.
        final List<Object> directInOut = new ArrayList<>();
        inMixed.appendParametersTo(directInOut);
        assertEquals(List.of("a", "c"), directInOut);

        final List<Object> directNotInOut = new ArrayList<>();
        notInMixed.appendParametersTo(directNotInOut);
        assertEquals(List.of("x"), directNotInOut);

        assertEquals(List.of("a", "c", 1), new And(inMixed, new Equal("active", 1)).parameters());
        assertEquals(List.of("x", 2), new Or(notInMixed, new Equal("active", 2)).parameters());

        // propValue() still retains the full membership list including the SqlExpression element.
        assertEquals(List.of("a", expr, "c"), inMixed.propValue());

        // All-SqlExpression membership lists memoize an empty parameter list and append nothing.
        final Binary allExprsIn = new Binary("status", Operator.IN, List.of(SqlExpression.of("DEFAULT"), SqlExpression.of("UPPER(otherCol)")));
        final Binary allExprsNotIn = new Binary("status", Operator.NOT_IN, new Object[] { SqlExpression.of("DEFAULT") });

        assertEquals("status IN (DEFAULT, UPPER(other_col))", allExprsIn.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("status IN (DEFAULT, UPPER(otherCol))", allExprsIn.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("status NOT IN (DEFAULT)", allExprsNotIn.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("status NOT IN (DEFAULT)", allExprsNotIn.toSql(NamingPolicy.NO_CHANGE));
        assertSame(ImmutableList.empty(), allExprsIn.parameters());
        assertSame(ImmutableList.empty(), allExprsNotIn.parameters());

        final List<Object> emptyOut = new ArrayList<>();
        allExprsIn.appendParametersTo(emptyOut);
        allExprsNotIn.appendParametersTo(emptyOut);
        assertTrue(emptyOut.isEmpty());
        assertEquals(List.of(9), new And(allExprsIn, allExprsNotIn, new Equal("id", 9)).parameters());
    }

    @Test
    void testAllEightPrimitiveArraysAndEmptyPrimitiveArraysInBinaryMembership() {
        final boolean[] booleans = { true, false };
        final byte[] bytes = { (byte) 1, (byte) 2 };
        final short[] shorts = { (short) 10, (short) 20 };
        final int[] ints = { 1, 2, 3 };
        final long[] longs = { 100L, 200L };
        final float[] floats = { 1.5f, 2.5f };
        final double[] doubles = { 3.25d, 4.5d };
        final char[] chars = { 'a', 'b' };

        final Binary boolIn = new Binary("flag", Operator.IN, booleans);
        final Binary byteIn = new Binary("b", Operator.IN, bytes);
        final Binary shortIn = new Binary("s", Operator.IN, shorts);
        final Binary intIn = new Binary("i", Operator.IN, ints);
        final Binary longNotIn = new Binary("l", Operator.NOT_IN, longs);
        final Binary floatIn = new Binary("f", Operator.IN, floats);
        final Binary doubleNotIn = new Binary("d", Operator.NOT_IN, doubles);
        final Binary charIn = new Binary("c", Operator.IN, chars);

        // Mutating caller primitive arrays after construction must not affect snapshots.
        booleans[0] = false;
        bytes[0] = 99;
        shorts[0] = 99;
        ints[0] = 99;
        longs[0] = 999L;
        floats[0] = 9.5f;
        doubles[0] = 9.5d;
        chars[0] = 'z';

        assertEquals(List.of(true, false), boolIn.parameters());
        assertSame(boolIn.parameters(), boolIn.parameters());
        assertEquals("flag IN (true, false)", boolIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of((byte) 1, (byte) 2), byteIn.parameters());
        assertSame(byteIn.parameters(), byteIn.parameters());
        assertEquals("b IN (1, 2)", byteIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of((short) 10, (short) 20), shortIn.parameters());
        assertSame(shortIn.parameters(), shortIn.parameters());
        assertEquals("s IN (10, 20)", shortIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of(1, 2, 3), intIn.parameters());
        assertSame(intIn.parameters(), intIn.parameters());
        assertEquals("i IN (1, 2, 3)", intIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of(100L, 200L), longNotIn.parameters());
        assertSame(longNotIn.parameters(), longNotIn.parameters());
        assertEquals("l NOT IN (100, 200)", longNotIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of(1.5f, 2.5f), floatIn.parameters());
        assertSame(floatIn.parameters(), floatIn.parameters());
        assertEquals("f IN (1.5, 2.5)", floatIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of(3.25d, 4.5d), doubleNotIn.parameters());
        assertSame(doubleNotIn.parameters(), doubleNotIn.parameters());
        assertEquals("d NOT IN (3.25, 4.5)", doubleNotIn.toSql(NamingPolicy.NO_CHANGE));

        assertEquals(List.of('a', 'b'), charIn.parameters());
        assertSame(charIn.parameters(), charIn.parameters());
        assertEquals("c IN ('a', 'b')", charIn.toSql(NamingPolicy.NO_CHANGE));

        // All 8 empty primitive arrays must be rejected for both IN and NOT_IN.
        final Object[] emptyPrimitiveArrays = { new boolean[0], new byte[0], new short[0], new int[0], new long[0], new float[0], new double[0], new char[0] };

        for (final Object emptyArray : emptyPrimitiveArrays) {
            final IllegalArgumentException inEx = assertThrows(IllegalArgumentException.class, () -> new Binary("col", Operator.IN, emptyArray),
                    emptyArray.getClass().getSimpleName());
            assertTrue(inEx.getMessage().contains("propValue"), inEx.getMessage());

            final IllegalArgumentException notInEx = assertThrows(IllegalArgumentException.class, () -> new Binary("col", Operator.NOT_IN, emptyArray),
                    emptyArray.getClass().getSimpleName());
            assertTrue(notInEx.getMessage().contains("propValue"), notInEx.getMessage());
        }
    }

    @Test
    void testFormatCollectionConditionWithNormalLargeOverflowAndNegativeSizeCollections() {
        // Normal collection
        final Binary normal = new Binary("userId", Operator.IN, List.of(1, 2, 3));
        assertEquals("user_id IN (1, 2, 3)", normal.toSql(NamingPolicy.SNAKE_CASE));

        // Large collection (500 elements)
        final int count = 500;
        final List<Integer> largeValues = new ArrayList<>(count);
        final StringBuilder expectedLargeSql = new StringBuilder("user_id IN (");
        for (int i = 1; i <= count; i++) {
            largeValues.add(i);
            if (i > 1) {
                expectedLargeSql.append(", ");
            }
            expectedLargeSql.append(i);
        }
        expectedLargeSql.append(')');

        final Binary large = new Binary("userId", Operator.IN, largeValues);
        assertEquals(expectedLargeSql.toString(), large.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals(count, large.parameters().size());
        assertSame(large.parameters(), large.parameters());

        // A subclass can report IN for an unexamined scalar collection. Its reported size does
        // not determine how many elements the iterator will actually supply.
        final class ReportingMembershipBinary extends Binary {
            private final Operator reportedOperator;

            ReportingMembershipBinary(final Operator reportedOperator, final Object value) {
                super("userId", Operator.EQUAL, value);
                this.reportedOperator = reportedOperator;
            }

            @Override
            public Operator operator() {
                return reportedOperator;
            }
        }

        final AbstractCollection<Integer> hugeReportedSize = new AbstractCollection<>() {
            private final List<Integer> backing = List.of(10, 20);

            @Override
            public Iterator<Integer> iterator() {
                return backing.iterator();
            }

            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }
        };

        final AbstractCollection<Integer> negativeReportedSize = new AbstractCollection<>() {
            private final List<Integer> backing = List.of(30, 40);

            @Override
            public Iterator<Integer> iterator() {
                return backing.iterator();
            }

            @Override
            public int size() {
                return -1;
            }
        };

        final Binary in = new ReportingMembershipBinary(Operator.IN, hugeReportedSize);
        final Binary notIn = new ReportingMembershipBinary(Operator.NOT_IN, negativeReportedSize);
        assertEquals("user_id IN (10, 20)", in.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("user_id NOT IN (30, 40)", notIn.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals(List.of(30, 40), notIn.parameters());
        assertEquals(List.of(30, 40), notIn.propValue());
        assertEquals(List.of(10, 20), in.parameters());
        assertEquals(List.of(10, 20), in.propValueAs(List.class));
        assertEquals(List.of(10, 20), PSC.select("id").from("users").where(in).build().parameters());
    }

    @Test
    void testDeepReviewBinaryAndConditionValuesFixes() {
        // CC-F9: empty primitive array boxing fast-fails, nested array snapshots, and fast-fail sameArrays.
        assertThrows(IllegalArgumentException.class, () -> ConditionValues.boxPrimitiveArray(new int[0], "values"));
        assertThrows(IllegalArgumentException.class, () -> ConditionValues.boxPrimitiveArray(new boolean[0], "values"));
        assertNotEquals(new Equal("arr", new Object[] { 1, 2 }), new Equal("arr", new Object[] { 1 }));
        assertNotEquals(new Equal("arr", new Object[] { 1 }), new Equal("arr", new String[] { "1" }));
        final String[] nested = { "a", "b" };
        final Equal arrayEq = new Equal("arr", new Object[] { nested, new java.util.Date(1000L) });
        nested[0] = "mutated";
        assertEquals("a", ((String[]) ((Object[]) arrayEq.propValue())[0])[0]);

        // JBP-F2: uninitialized Binary subclass overriding operator() omits null binding cleanly.
        final Binary uninitEqual = new Equal() {
            @Override
            public Operator operator() {
                return Operator.EQUAL;
            }
        };
        assertSame(ImmutableList.empty(), uninitEqual.parameters());
        final List<Object> out = new ArrayList<>();
        uninitEqual.appendParametersTo(out);
        assertTrue(out.isEmpty());

        final Binary uninitGt = new GreaterThan() {
            @Override
            public Operator operator() {
                return Operator.GREATER_THAN;
            }
        };
        assertSame(ImmutableList.empty(), uninitGt.parameters());

        // JBP-F3: covariant Collection<DateSubclass>.toArray() must not throw ArrayStoreException when snapshotting.
        final class EventDate extends java.util.Date {
            private static final long serialVersionUID = 1L;

            EventDate(final long time) {
                super(time);
            }

            @Override
            public Object clone() {
                // Date.clone() normally preserves the subtype, which would hide a store into EventDate[].
                return new java.util.Date(getTime());
            }
        }
        final java.util.Collection<EventDate> covariantDates = new AbstractCollection<>() {
            private final EventDate[] items = { new EventDate(1000L), new EventDate(2000L) };

            @Override
            public Iterator<EventDate> iterator() {
                return Arrays.asList(items).iterator();
            }

            @Override
            public int size() {
                return items.length;
            }

            @Override
            public Object[] toArray() {
                return items.clone(); // returns EventDate[], not Object[]
            }
        };
        final Binary covIn = new Binary("createdAt", Operator.IN, covariantDates);
        assertEquals(2, covIn.parameters().size());
        assertEquals(java.util.Date.class, covIn.parameters().get(0).getClass());
        assertEquals(1000L, ((java.util.Date) covIn.parameters().get(0)).getTime());

        // JBP-F9: Binary subclass overriding propName() is honored by toSql, hashCode, and equals.
        final class DynamicPropEqual extends Equal {
            private final String dynamicProp;

            DynamicPropEqual(final String dynamicProp) {
                super("placeholder", 5);
                this.dynamicProp = dynamicProp;
            }

            @Override
            public String propName() {
                return dynamicProp;
            }
        }
        final DynamicPropEqual p1 = new DynamicPropEqual("firstName");
        final DynamicPropEqual p2 = new DynamicPropEqual("firstName");
        final DynamicPropEqual p3 = new DynamicPropEqual("lastName");
        assertEquals("first_name = 5", p1.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals(p1, p2);
        assertEquals(p1.hashCode(), p2.hashCode());
        assertNotEquals(p1, p3);
    }
}
