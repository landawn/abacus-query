package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.management.ManagementFactory;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Comprehensive test class for Junction.
 * Tests all public methods including constructors, condition management, parameters, copying, and string representation.
 */
public class JunctionTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testConstructor_NullOperatorThrowsIllegalArgumentException() {
            // A null operator is an IllegalArgumentException (previously threw NullPointerException),
            // for both constructors and both Filters.junction factory overloads.
            final Equal cond = Filters.eq("status", "active");
            final List<Condition> conds = Arrays.asList(cond);

            assertThrows(IllegalArgumentException.class, () -> new Junction(null, cond));
            assertThrows(IllegalArgumentException.class, () -> new Junction(null, conds));
            assertThrows(IllegalArgumentException.class, () -> Filters.junction(null, cond));
            assertThrows(IllegalArgumentException.class, () -> Filters.junction(null, conds));
        }

        @Test
        void testConstructor_WithNullElementInCollection() {
            List<Condition> conditions = new ArrayList<>();
            conditions.add(Filters.eq("a", 1));
            conditions.add(null);

            assertThrows(IllegalArgumentException.class, () -> {
                new Junction(Operator.OR, conditions);
            });
        }

        @Test
        void testConstructor_WithNullElementInVarargs() {
            assertThrows(IllegalArgumentException.class, () -> {
                new Junction(Operator.AND, Filters.eq("a", 1), null, Filters.eq("b", 2));
            });
        }

        @Test
        void testConstructorRejectionMessageOmitsEmptyOperator() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new Junction(Operator.AND, Filters.eq("a", 1), Filters.subQuery("select 1")));
            assertEquals("Condition SubQuery cannot be used in a junction constructor", e.getMessage());

            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                    () -> new Junction(Operator.OR, Filters.eq("a", 1), Filters.expr("ORDER BY x")));
            assertEquals("Condition SqlExpression \"ORDER BY x\" cannot be used in a junction constructor", e2.getMessage());

            final IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class,
                    () -> new Junction(Operator.AND, Filters.eq("a", 1), new Where(Filters.eq("b", 2))));
            assertEquals("Condition Where with operator 'WHERE' cannot be used in a junction constructor", e3.getMessage());
        }

        @Test
        void testConstructorRejectsClauseOperands() {
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.where(Filters.eq("a", 1))));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.OR, Arrays.asList(new OrderBy("name"))));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.expr("WHERE active = true")));
        }

        @Test
        void testConstructorRejectsConnectorOperands() {
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.on("a.id", "b.a_id"), Filters.eq("active", true)));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.using("id")));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.expr("ON a.id = b.a_id")));
            assertThrows(IllegalArgumentException.class, () -> Filters.eq("active", true).and(Filters.expr("USING (id)")));
        }

        @Test
        void testConstructorRejectsQuantifiedSubqueryBlankExpressionsAndUninitializedJunctions() {
            SubQuery subQuery = Filters.subQuery("SELECT id FROM users");

            assertThrows(IllegalArgumentException.class, () -> new And(Filters.all(subQuery)));
            assertThrows(IllegalArgumentException.class, () -> new Or(Filters.any(subQuery)));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.some(subQuery)));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, Filters.expr("")));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.OR, new And()));
        }

        @Test
        void testConstructorRejectsWrappedNonPredicateComponents() {
            final SubQuery subQuery = new SubQuery("SELECT id FROM users");

            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, new TestComposableWrapper(new OrderBy("name"))));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.OR, new TestComposableWrapper(new Any(subQuery))));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, new TestComposableWrapper(new SqlExpression(" "))));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.OR, new Equal()));
            assertDoesNotThrow(() -> new Junction(Operator.AND, new TestComposableWrapper(new Equal("id", 1))));
        }

        @Test
        void testConstructorValidationStillRejectsNonPredicateOperandsAndAcceptsNestedJunctions() {
            // Operands are validated at insertion; a clause or a clause hidden in a custom wrapper is still rejected.
            assertThrows(IllegalArgumentException.class, () -> new And(Filters.where(Filters.eq("a", 1))));
            assertThrows(IllegalArgumentException.class, () -> new Or(Filters.eq("a", 1), Filters.where(Filters.eq("b", 2))));
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.AND, new TestComposableWrapper(Filters.where(Filters.eq("a", 1)))));
            assertThrows(IllegalArgumentException.class, () -> new And(Filters.eq("a", 1)).and(Filters.where(Filters.eq("b", 2))));
            assertThrows(IllegalArgumentException.class, () -> new Or(Filters.eq("a", 1)).or(Filters.expr("   ")));

            // Already-validated junctions nest freely.
            final Or nested = new Or(Filters.eq("a", 1)).or(Filters.eq("b", 2));
            final And outer = assertDoesNotThrow(() -> new And(nested, new Or(new And(Filters.eq("c", 3)), Filters.eq("d", 4))));
            assertEquals(List.of(1, 2, 3, 4), outer.parameters());
            assertTrue(outer.toSql(NamingPolicy.NO_CHANGE).contains("((a = 1) OR (b = 2))"));
            assertThrows(IllegalArgumentException.class, () -> outer.and(Filters.where(Filters.eq("e", 5))));
        }

        @Test
        void testConstructorWithEmptyConditions() {
            Junction junction = new Junction(Operator.AND);

            assertNotNull(junction);
            assertEquals(Operator.AND, junction.operator());
            assertEquals(0, junction.conditions().size());
        }

        @Test
        void testConstructorWithOperatorAndCollection() {
            List<Condition> conditions = Arrays.asList(Filters.eq("status", "active"), Filters.gt("age", 18), Filters.isNotNull("email"));

            Junction junction = new Junction(Operator.OR, conditions);

            assertNotNull(junction);
            assertEquals(Operator.OR, junction.operator());
            assertEquals(3, junction.conditions().size());
        }

        @Test
        void testConstructorWithOperatorAndConditions() {
            Equal cond1 = Filters.eq("status", "active");
            GreaterThan cond2 = Filters.gt("age", 18);

            Junction junction = new Junction(Operator.AND, cond1, cond2);

            assertNotNull(junction);
            assertEquals(Operator.AND, junction.operator());
            assertEquals(2, junction.conditions().size());
        }

        @Test
        void testTrustedConstructorStillRejectsNonJunctionOperator() {
            assertThrows(IllegalArgumentException.class, () -> new Junction(Operator.EQUAL, new ArrayList<>(), true));
        }

        @Test
        void testCollectionConstructorValidatesAndStoresOneSnapshot() {
            final Condition validated = Filters.eq("status", "active");
            final Condition laterUnsafeValue = Filters.where(Filters.eq("id", 1));
            final int[] iterationCount = { 0 };
            final Collection<Condition> changingConditions = new AbstractCollection<>() {
                @Override
                public Iterator<Condition> iterator() {
                    return List.of(iterationCount[0]++ == 0 ? validated : laterUnsafeValue).iterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            final Junction junction = new Junction(Operator.AND, changingConditions);

            assertEquals(1, iterationCount[0]);
            assertEquals(List.of(validated), junction.conditions());
        }

        @Test
        void testCollectionConstructorCapturesAllOperandsBeforeValidation() {
            final List<Condition> operands = new ArrayList<>();
            final Condition last = new Equal("tenant", 2);
            operands.add(new Equal("id", 1) {
                @Override
                public Operator operator() {
                    operands.remove(last);
                    return super.operator();
                }
            });
            operands.add(last);

            final And and = new And(operands);
            assertEquals(List.of(1, 2), and.parameters());
            assertEquals("((id = 1) AND (tenant = 2))", and.toString());
        }

        @Test
        void testEmptyCollectionAndSingleVarargPreserveBooleanSemantics() {
            final Junction emptyFromList = new Junction(Operator.AND, List.of());
            assertTrue(emptyFromList.conditions().isEmpty());
            assertEquals("1 = 1", emptyFromList.toSql(NamingPolicy.NO_CHANGE));
            final Junction singleVarargs = new Junction(Operator.OR, Filters.eq("k", 7));
            assertEquals(List.of(7), singleVarargs.parameters());
            assertEquals("((k = 7))", singleVarargs.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testEmptyJunctionInputsPreserveBooleanIdentities() {
            for (final Junction conjunction : List.of(new And(Collections.<Condition> emptyList()), new And(Collections.<Condition> emptySet()),
                    new And(ImmutableList.<Condition> empty()), And.ofValidated(new LinkedList<>()))) {
                assertEquals("1 = 1", conjunction.toString());
                assertTrue(conjunction.parameters().isEmpty());
            }
            assertEquals("1 = 0", Or.ofValidated(new LinkedList<>()).toString());
        }
    }

    @Nested
    class OperandValidation {
        @Test
        void testCyclicCustomOperandsAreRejectedButSharedSiblingsAreAllowed() {
            final Condition[] child = { Filters.eq("id", 1) };
            final And custom = new And(child) {
                private int reads;

                @Override
                public ImmutableList<Condition> conditions() {
                    // Bound the old looping traversal so a regression fails without hanging the suite.
                    if (++reads > 20) {
                        throw new AssertionError("Revisited a cyclic junction");
                    }
                    return ImmutableList.of(child[0]);
                }
            };
            final Or shared = new Or(custom, custom);
            assertDoesNotThrow(() -> new Where(shared));
            assertFalse(AbstractCondition.containsNonPredicateComponent(shared));

            child[0] = custom;
            assertThrows(IllegalArgumentException.class, () -> new Not(custom));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.containsNonPredicateComponent(custom));
            // The cycle can also be wholly below the root being checked.
            assertThrows(IllegalArgumentException.class, () -> new Where(shared));
            assertThrows(IllegalArgumentException.class, () -> AbstractCondition.containsNonPredicateComponent(shared));
            child[0] = shared;
            assertThrows(IllegalArgumentException.class, () -> new Where(shared));
            assertThrows(IllegalArgumentException.class, () -> custom.and(Filters.eq("active", true)));
            child[0] = Filters.eq("id", 1);
            assertDoesNotThrow(() -> new Where(shared));
        }

        @Test
        void testCyclicUnaryWrapperIsRejected() {
            final Not cyclic = new Not(Filters.eq("id", 1)) {
                private int reads;

                @Override
                public Condition condition() {
                    if (++reads > 4) {
                        throw new AssertionError("Revisited a cyclic negation");
                    }
                    return this;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> new And(cyclic));
            assertThrows(IllegalArgumentException.class, () -> new On(cyclic));
        }

        @Test
        void testChainRecheckRejectsOperandThatTurnsIntoClauseOnlyOnce() {
            final boolean[] armed = { false };
            // Reports WHERE on exactly one read after being armed, EQUAL otherwise.
            final Condition flipping = new Equal("a", 1) {
                @Override
                public Operator operator() {
                    if (armed[0]) {
                        armed[0] = false;
                        return Operator.WHERE;
                    }
                    return Operator.EQUAL;
                }
            };

            final And prefix = new And(Filters.eq("x", 1)).and(flipping);
            armed[0] = true;

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> prefix.and(Filters.eq("z", 3)));
            assertEquals("Condition And with operator 'AND' cannot be used in composable method 'and'", ex.getMessage());

            // Unarmed, the same prefix still composes.
            assertEquals("((x = 1) AND (a = 1) AND (z = 3))", prefix.and(Filters.eq("z", 3)).toString());
        }

        @Test
        void testValidatedFactoriesKeepStableLinkedListOperandsValidated() {
            final LinkedList<Condition> linked = new LinkedList<>(List.of(Filters.eq("a", 1), Filters.eq("b", 2)));
            final And fromLinkedAnd = And.ofValidated(linked);
            final Or fromLinkedOr = Or.ofValidated(linked);
            assertTrue(fromLinkedAnd.hasValidatedOperands());
            assertTrue(fromLinkedOr.hasValidatedOperands());
            assertEquals("((a = 1) AND (b = 2))", fromLinkedAnd.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("((a = 1) OR (b = 2))", fromLinkedOr.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testCompositionRechecksCustomOperandsBehindStandardWrappers() {
            final Condition[] child = { Filters.eq("id", 1) };
            final And custom = new And(child) {
                @Override
                public ImmutableList<Condition> conditions() {
                    return ImmutableList.of(child[0]);
                }
            };
            final And and = new And(List.of(custom));
            final Or or = new Or(new Not(custom));
            final Not not = new Not(new And(and, or));
            final Or chained = and.or(not);
            final And extended = and.and(Filters.eq("active", true));
            final Or appended = new Or(Filters.eq("active", true)).or(custom);
            assertDoesNotThrow(() -> new Where(chained));

            // Only the custom accessor has changed. Reusing a parent must enforce the same
            // predicate contract as inserting the custom operand directly.
            child[0] = new Where(Filters.eq("id", 2));
            for (final Condition operand : List.of(custom, and, or, not, chained, extended, appended)) {
                assertThrows(IllegalArgumentException.class, () -> new Or(operand));
                assertThrows(IllegalArgumentException.class, () -> new Not(operand));
                assertThrows(IllegalArgumentException.class, () -> new Where(operand));
            }
            assertThrows(IllegalArgumentException.class, () -> and.and(Filters.eq("status", 1)));
            assertThrows(IllegalArgumentException.class, () -> or.or(Filters.eq("status", 1)));
        }

        @Test
        void testCustomOperatorIsReadOnceForTheWholeJunction() {
            final Junction junction = new Junction(Operator.AND, Filters.eq("a", 1), Filters.eq("b", 2), Filters.eq("c", 3)) {
                private int reads;

                @Override
                public Operator operator() {
                    return ++reads == 1 ? Operator.OR : Operator.AND;
                }
            };
            assertEquals("((a = 1) OR (b = 2) OR (c = 3))", junction.toString());
        }

        @Test
        void testMarkOperandsValidatedPreservesSequentialListsAndCustomChildren() {
            final Condition first = Filters.eq("id", 1);
            final Condition last = Filters.eq("status", 2);
            final List<Condition> stable = List.of(first, last);
            final List<Condition> dynamic = List.of(first, new SqlExpression("active") {
            });

            for (final List<Condition> builtIns : List.of(stable, new LinkedList<>(stable))) {
                final And group = And.ofValidated(builtIns);
                assertTrue(group.hasValidatedOperands());
                assertEquals(List.of(1, 2), group.parameters());
            }
            for (final List<Condition> custom : List.of(dynamic, new LinkedList<>(dynamic))) {
                final Or group = Or.ofValidated(custom);
                assertFalse(group.hasValidatedOperands());
                assertEquals(List.of(1), group.parameters());
            }
        }

        @Test
        void testCustomJunctionOverridingConditionsWithNestedStandardJunctionNullAndEmpty() {
            final class CustomJunction extends Junction {
                private final ImmutableList<Condition> overridden;

                CustomJunction(final Operator operator, final Condition ignored, final ImmutableList<Condition> overridden) {
                    super(operator, ignored);
                    this.overridden = overridden;
                }

                @Override
                public ImmutableList<Condition> conditions() {
                    return overridden;
                }
            }

            final Or nestedStandard = new Or(Filters.eq("a", 1), Filters.eq("b", 2));
            final Equal sibling = Filters.eq("c", 3);
            final CustomJunction withNested1 = new CustomJunction(Operator.AND, Filters.eq("ignored", 99), ImmutableList.of(nestedStandard, sibling));
            final CustomJunction withNested2 = new CustomJunction(Operator.AND, Filters.eq("ignored", 42),
                    ImmutableList.of(new Or(Filters.eq("a", 1), Filters.eq("b", 2)), Filters.eq("c", 3)));
            final CustomJunction withNestedDiff = new CustomJunction(Operator.AND, Filters.eq("ignored", 99),
                    ImmutableList.of(new Or(Filters.eq("a", 1), Filters.eq("b", 9)), Filters.eq("c", 3)));

            assertFalse(withNested1.hasValidatedOperands());
            final Iterator<Condition> operands = withNested1.operandsToCheck();
            assertTrue(operands.hasNext());
            assertSame(nestedStandard, operands.next());
            assertSame(sibling, operands.next());
            assertFalse(operands.hasNext());

            assertEquals(List.of(1, 2, 3), withNested1.parameters());
            final List<Object> appended = new ArrayList<>();
            withNested1.appendParametersTo(appended);
            assertEquals(List.of(1, 2, 3), appended);
            assertEquals("((((a = 1) OR (b = 2))) AND (c = 3))", withNested1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(withNested1, withNested2);
            assertEquals(withNested1.hashCode(), withNested2.hashCode());
            assertNotEquals(withNested1, withNestedDiff);

            // Overriding conditions() to return null must be null-safe across operandsToCheck, validation, parameters, toSql, equals, and hashCode.
            final CustomJunction nullAnd1 = new CustomJunction(Operator.AND, Filters.eq("ignored", 99), null);
            final CustomJunction nullAnd2 = new CustomJunction(Operator.AND, Filters.eq("ignored", 42), null);
            final CustomJunction nullOr = new CustomJunction(Operator.OR, Filters.eq("ignored", 99), null);

            assertFalse(nullAnd1.hasValidatedOperands());
            assertFalse(nullAnd1.operandsToCheck().hasNext());
            assertFalse(AbstractCondition.containsNonPredicateComponent(nullAnd1));
            assertSame(ImmutableList.empty(), nullAnd1.parameters());
            final List<Object> nullAppended = new ArrayList<>();
            nullAnd1.appendParametersTo(nullAppended);
            assertTrue(nullAppended.isEmpty());
            assertEquals("1 = 1", nullAnd1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("1 = 0", nullOr.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(nullAnd1, nullAnd2);
            assertEquals(nullAnd1.hashCode(), nullAnd2.hashCode());
            assertNotEquals(nullAnd1, nullOr);
            assertNotEquals(nullAnd1, withNested1);

            // Overriding conditions() to return an empty list behaves identically to an empty junction for its operator.
            final CustomJunction emptyAnd = new CustomJunction(Operator.AND, Filters.eq("ignored", 99), ImmutableList.empty());
            final CustomJunction emptyOr = new CustomJunction(Operator.OR, Filters.eq("ignored", 99), ImmutableList.empty());

            assertFalse(emptyAnd.hasValidatedOperands());
            assertFalse(emptyAnd.operandsToCheck().hasNext());
            assertSame(ImmutableList.empty(), emptyAnd.parameters());
            final List<Object> emptyAppended = new ArrayList<>();
            emptyAnd.appendParametersTo(emptyAppended);
            assertTrue(emptyAppended.isEmpty());
            assertEquals("1 = 1", emptyAnd.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("1 = 0", emptyOr.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(nullAnd1, emptyAnd);
            assertEquals(nullAnd1.hashCode(), emptyAnd.hashCode());
        }

        @Test
        void testCustomJunctionNestedInsideStandardAndAndOr() {
            final class CustomJunction extends Junction {
                private final ImmutableList<Condition> overridden;

                CustomJunction(final Operator operator, final Condition ignored, final ImmutableList<Condition> overridden) {
                    super(operator, ignored);
                    this.overridden = overridden;
                }

                @Override
                public ImmutableList<Condition> conditions() {
                    return overridden;
                }
            }

            final CustomJunction customA = new CustomJunction(Operator.AND, Filters.eq("ignored", 99),
                    ImmutableList.of(Filters.eq("a", 1), Filters.eq("b", 2)));
            final CustomJunction customB = new CustomJunction(Operator.AND, Filters.eq("ignored", 42),
                    ImmutableList.of(Filters.eq("a", 1), Filters.eq("b", 2)));
            final CustomJunction customDiff = new CustomJunction(Operator.AND, Filters.eq("ignored", 99),
                    ImmutableList.of(Filters.eq("a", 1), Filters.eq("b", 3)));
            final CustomJunction customNullOr = new CustomJunction(Operator.OR, Filters.eq("ignored", 99), null);

            final And outerAnd1 = new And(customA, Filters.eq("c", 3));
            final And outerAnd2 = new And(customB, Filters.eq("c", 3));
            final And outerAndDiff = new And(customDiff, Filters.eq("c", 3));

            assertFalse(outerAnd1.hasValidatedOperands());
            assertEquals(List.of(1, 2, 3), outerAnd1.parameters());
            final List<Object> andAppended = new ArrayList<>();
            outerAnd1.appendParametersTo(andAppended);
            assertEquals(List.of(1, 2, 3), andAppended);
            assertEquals("((((a = 1) AND (b = 2))) AND (c = 3))", outerAnd1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(outerAnd1, outerAnd2);
            assertEquals(outerAnd1.hashCode(), outerAnd2.hashCode());
            assertNotEquals(outerAnd1, outerAndDiff);

            final Or outerOr1 = new Or(Filters.eq("x", 0), customA);
            final Or outerOr2 = new Or(Filters.eq("x", 0), customB);
            final Or outerOrWithNull = new Or(customNullOr, Filters.eq("c", 3));

            assertFalse(outerOr1.hasValidatedOperands());
            assertEquals(List.of(0, 1, 2), outerOr1.parameters());
            assertEquals("((x = 0) OR (((a = 1) AND (b = 2))))", outerOr1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(outerOr1, outerOr2);
            assertEquals(outerOr1.hashCode(), outerOr2.hashCode());
            assertEquals(List.of(3), outerOrWithNull.parameters());
            assertEquals("((1 = 0) OR (c = 3))", outerOrWithNull.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testSharedPrefixRechecksCustomOperandsInEachBranch() {
            final int[] litReads = { 0 };
            final SqlExpression customExpr = new SqlExpression("a = 1") {
                @Override
                public String literal() {
                    litReads[0]++;
                    return "a = 1";
                }
            };
            final List<Condition> manyStable = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                manyStable.add(Filters.eq("c" + i, i));
            }
            manyStable.add(customExpr);
            final And base = new And(manyStable);
            final And branch1 = base.and(Filters.eq("x", 1));
            final And branch2 = base.and(Filters.eq("y", 2));
            assertEquals(22, branch1.conditions().size());
            assertEquals(22, branch2.conditions().size());
            assertTrue(litReads[0] >= 3);

            final And withCustom = And.ofValidated(new LinkedList<>(List.of(Filters.eq("a", 1), customExpr)));
            assertFalse(withCustom.hasValidatedOperands());
        }
    }

    @Nested
    class Conditions {
        @ParameterizedTest(name = "[{index}] no {0} mutator")
        @ValueSource(strings = { "add", "clear", "remove" })
        void testConditionsCannotBeMutatedThroughJunctionMethods(final String name) {
            assertFalse(Arrays.stream(Junction.class.getDeclaredMethods()).anyMatch(method -> method.getName().equals(name)));
        }

        @Test
        void testConditions() {
            Equal cond1 = Filters.eq("name", "John");
            LessThan cond2 = Filters.lt("price", 100);

            Junction junction = new Junction(Operator.AND, cond1, cond2);
            List<Condition> conditions = junction.conditions();

            assertNotNull(conditions);
            assertEquals(2, conditions.size());
            assertTrue(conditions.contains(cond1));
            assertTrue(conditions.contains(cond2));
        }

        @Test
        void testChildConditionSnapshotsMutableArrayValue() {
            final byte[] value = { 1 };
            final Junction junction = new Junction(Operator.AND, Filters.eq("payload", value));

            junction.hashCode();
            value[0] = 2;

            final Junction equalToSnapshot = new Junction(Operator.AND, Filters.eq("payload", new byte[] { 1 }));
            assertEquals(junction, equalToSnapshot);
            assertEquals(junction.hashCode(), equalToSnapshot.hashCode());
        }

        @Test
        void testCopyPreservesConditions() {
            Junction original = new Junction(Operator.AND, Filters.eq("status", "active"), Filters.gt("age", 18));
            Junction copy = new Junction(original.operator(), original.conditions());

            assertEquals(original.conditions(), copy.conditions());
            assertNotEquals(original.conditions(), List.of());
        }

        @Test
        void testJunctionConditionsListIsUnmodifiable() {
            Junction junction = new Junction(Operator.AND);
            List<Condition> conditions = junction.conditions();

            assertThrows(UnsupportedOperationException.class, () -> conditions.add(Filters.eq("test", "value")));
        }

        @Test
        void testHasValidatedOperandsAndDeserializedAppendedOperandsFlattening() throws Exception {
            // Even if setOperandsValidated() is called on a custom Junction subclass, hasValidatedOperands() stays false.
            final Junction custom = new Junction(Operator.AND, Filters.eq("a", 1)) {
            };
            custom.setOperandsValidated();
            assertFalse(custom.hasValidatedOperands());

            // A deserialized AppendedOperands (last == null) at the base of nested AppendedOperands links flattens cleanly.
            final Class<?> appendedClass = Class.forName("com.landawn.abacus.query.condition.Junction$AppendedOperands");
            final var noArgCtor = appendedClass.getDeclaredConstructor();
            noArgCtor.setAccessible(true);
            @SuppressWarnings("unchecked")
            final List<Condition> deserializedBase = (List<Condition>) noArgCtor.newInstance();
            final Condition first = Filters.eq("a", 1);
            final Condition second = Filters.eq("b", 2);
            final Condition third = Filters.eq("c", 3);
            deserializedBase.add(first);

            final var pairCtor = appendedClass.getDeclaredConstructor(List.class, Condition.class);
            pairCtor.setAccessible(true);
            @SuppressWarnings("unchecked")
            final List<Condition> mid = (List<Condition>) pairCtor.newInstance(deserializedBase, second);
            @SuppressWarnings("unchecked")
            final List<Condition> outer = (List<Condition>) pairCtor.newInstance(mid, third);

            assertEquals(3, outer.size());
            assertEquals(first, outer.get(0));
            assertEquals(second, outer.get(1));
            assertEquals(third, outer.get(2));
        }
    }

    @Nested
    class Parameters {
        @Test
        void testParameters() {
            Junction junction = new Junction(Operator.AND, Filters.eq("status", "active"), Filters.between("age", 18, 65), Filters.in("city", "NYC", "LA"));

            List<Object> params = junction.parameters();

            assertNotNull(params);
            assertEquals(5, params.size());
            assertEquals("active", params.get(0));
            assertEquals(18, params.get(1));
            assertEquals(65, params.get(2));
            assertEquals("NYC", params.get(3));
            assertEquals("LA", params.get(4));
        }

        @Test
        void testParameters_WithNullConditionInList() {
            Junction junction = new Junction(Operator.AND, Arrays.asList(Filters.eq("a", 1), null, Filters.eq("b", 2)), true);

            List<Object> params = junction.parameters();
            assertEquals(2, params.size());
            assertEquals(1, params.get(0));
            assertEquals(2, params.get(1));
        }

        /**
         * Junction.parameters() is not memoized: each call must hand out the child conditions' fresh defensive
         * array copies, so a caller mutating a returned array cannot affect later callers.
         */
        @Test
        void testParametersArrayCopyIsNotSharedAcrossCalls() {
            final Junction junction = new Junction(Operator.AND, Filters.eq("payload", new byte[] { 1 }), Filters.eq("id", 7));

            final byte[] first = (byte[]) junction.parameters().get(0);
            first[0] = 9;

            assertArrayEquals(new byte[] { 1 }, (byte[]) junction.parameters().get(0));
            assertEquals(7, junction.parameters().get(1));
            assertEquals("((payload = '[1]') AND (id = 7))", junction.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testParametersEmpty() {
            Junction junction = new Junction(Operator.OR);

            List<Object> params = junction.parameters();

            assertNotNull(params);
            assertEquals(0, params.size());
            assertSame(ImmutableList.empty(), junction.conditions());
            assertSame(ImmutableList.empty(), params);

            Junction emptyCollection = new Junction(Operator.AND, List.of());
            assertSame(ImmutableList.empty(), emptyCollection.conditions());
            assertSame(ImmutableList.empty(), emptyCollection.parameters());

            Junction nullVarargs = new Junction(Operator.AND, (Condition[]) null);
            assertSame(ImmutableList.empty(), nullVarargs.conditions());
            assertSame(ImmutableList.empty(), nullVarargs.parameters());

            // Non-empty junction whose children bind no parameters still returns the shared empty ImmutableList.
            Junction paramless = new Junction(Operator.AND, Filters.isNull("deletedAt"), Filters.isNotNull("email"));
            assertSame(ImmutableList.empty(), paramless.parameters());
        }

        @Test
        void testParametersNested() {
            Junction innerJunction = new Junction(Operator.OR, Filters.eq("city", "NYC"), Filters.eq("city", "LA"));

            Junction outerJunction = new Junction(Operator.AND, Filters.eq("status", "active"), innerJunction);

            List<Object> params = outerJunction.parameters();

            assertEquals(3, params.size());
            assertEquals("active", params.get(0));
            assertEquals("NYC", params.get(1));
            assertEquals("LA", params.get(2));
        }

        /**
         * parameters() must recursively collect parameters from
         * nested junctions in left-to-right (depth-first) order.
         */
        @Test
        void testParametersRecursesIntoNestedJunctions() {
            Junction inner = new Junction(Operator.AND, Filters.eq("a", 1), Filters.eq("b", 2));
            Junction outer = new Junction(Operator.OR, Filters.eq("c", 3), inner, Filters.eq("d", 4));

            List<Object> params = outer.parameters();

            assertEquals(Arrays.asList(3, 1, 2, 4), params);
        }

        @Test
        void testDeeplyNestedAlternatingTreeParametersAreFlatInSqlOrderAndUnmodifiable() {
            // left-deep: cond = and/or(cond, next) in a loop -> depth 300
            final List<Object> expected = new ArrayList<>();
            Condition leftDeep = Filters.eq("p0", 0);
            expected.add(0);

            for (int i = 1; i <= 300; i++) {
                final Condition next = Filters.eq("p" + i, i);
                leftDeep = i % 2 == 0 ? Filters.and(leftDeep, next) : Filters.or(leftDeep, next);
                expected.add(i);
            }

            final ImmutableList<Object> parameters = leftDeep.parameters();
            assertEquals(expected, parameters);
            assertEquals(301, parameters.size());
            assertThrows(UnsupportedOperationException.class, () -> parameters.add(1));
            assertThrows(UnsupportedOperationException.class, () -> parameters.set(0, 1));
            assertThrows(UnsupportedOperationException.class, () -> parameters.remove(0));
            assertThrows(UnsupportedOperationException.class, parameters::clear);
            // each call builds a fresh list (not memoized)
            assertEquals(parameters, leftDeep.parameters());

            // right-deep: cond = and/or(next, cond) -> parameters are emitted in rendered order (next first)
            final List<Object> expectedRight = new ArrayList<>();
            Condition rightDeep = Filters.eq("p0", 0);
            expectedRight.add(0);

            for (int i = 1; i <= 300; i++) {
                final Condition next = Filters.eq("p" + i, i);
                rightDeep = i % 2 == 0 ? Filters.and(next, rightDeep) : Filters.or(next, rightDeep);
                expectedRight.add(0, i);
            }

            assertEquals(expectedRight, rightDeep.parameters());

            // the parameter order matches the rendered SQL placeholder order
            final String sql = leftDeep.toSql(NamingPolicy.NO_CHANGE);
            int cursor = -1;
            for (int i = 0; i <= 300; i++) {
                final int idx = sql.indexOf("p" + i + " = " + i, cursor + 1);
                assertTrue(idx > cursor, "p" + i + " should follow p" + (i - 1) + " in the rendered SQL");
                cursor = idx;
            }
        }

        @Test
        void testDeeplyNestedTreeParametersIsLinearInDepth() {
            Condition tree = Filters.eq("p0", 0);

            for (int i = 1; i <= 3000; i++) {
                tree = i % 2 == 0 ? Filters.and(tree, Filters.eq("p" + i, i)) : Filters.or(tree, Filters.eq("p" + i, i));
            }

            final Condition deep = tree;
            final List<Object> expected = new ArrayList<>();

            for (int i = 0; i <= 3000; i++) {
                expected.add(i);
            }

            assertEquals(expected, deep.parameters());

            // Allocated bytes are deterministic where wall-clock time is not: the previous per-level copy
            // implementation allocated ~64 MB per call on this depth-3000 tree (quadratic), the shared-list walk ~0.2 MB.
            final com.sun.management.ThreadMXBean allocationBean = allocationCounter();

            for (int i = 0; i < 20; i++) {
                assertEquals(3001, deep.parameters().size());
            }

            long fewestBytes = Long.MAX_VALUE;

            for (int i = 0; i < 5; i++) {
                final long before = allocationBean.getCurrentThreadAllocatedBytes();
                final int size = deep.parameters().size();
                final long allocated = allocationBean.getCurrentThreadAllocatedBytes() - before;

                assertEquals(3001, size);
                fewestBytes = Math.min(fewestBytes, allocated);
            }

            final long bytesPerCall = fewestBytes;
            assertTrue(bytesPerCall < 5_000_000, () -> "parameters() of a depth-3000 tree allocated " + bytesPerCall + " bytes; expected linear (~0.2 MB)");
        }

        @Test
        void testDeeplyNestedTreeWithNotCellAndCriteriaWrappersParametersStayFlat() {
            // Not wrappers interleaved inside the tree, then Where (Cell) / Criteria / Limit wrappers outside it
            final List<Object> expected = new ArrayList<>();
            Condition tree = Filters.eq("p0", 0);
            expected.add(0);

            for (int i = 1; i <= 300; i++) {
                final Condition next = Filters.between("p" + i, i, i + 0.5);
                switch (i % 3) {
                    case 0:
                        tree = Filters.and(tree, next);
                        break;
                    case 1:
                        tree = Filters.or(Filters.not(tree), next);
                        break;
                    default:
                        tree = Filters.and(Filters.not(Filters.not(tree)), Filters.not(next));
                        break;
                }
                expected.add(i);
                expected.add(i + 0.5);
            }

            assertEquals(expected, tree.parameters());
            assertEquals(expected, Filters.not(tree).parameters());
            assertEquals(expected, Filters.where(tree).parameters());
            assertEquals(expected, Filters.having(tree).parameters());

            final Criteria criteria = Criteria.builder()
                    .join(Filters.innerJoin("orders o", Filters.eq("o.status", "open")))
                    .where(tree)
                    .groupBy("p0")
                    .having(Filters.gt("cnt", 1))
                    .orderBy("p0")
                    .limit(10)
                    .build();
            final List<Object> expectedCriteria = new ArrayList<>();
            expectedCriteria.add("open");
            expectedCriteria.addAll(expected);
            expectedCriteria.add(1);
            final ImmutableList<Object> criteriaParameters = criteria.parameters();
            assertEquals(expectedCriteria, criteriaParameters);
            assertThrows(UnsupportedOperationException.class, () -> criteriaParameters.add(1));

            // Limit never contributes parameters even though it wraps an expression
            assertEquals(List.of(), Filters.limit(5).parameters());
            assertEquals(List.of(), Criteria.builder().limit(5).build().parameters());
            assertEquals(List.of(), Criteria.builder().build().parameters());
        }

        @Test
        void testHookOverrideDelegatingToParametersDoesNotRecurse() {
            // Junction.parameters() never calls the overridable appendParametersTo hook (both share a private helper),
            // so the natural "keep them consistent" override out.addAll(parameters()) cannot recurse into itself
            final And hookOnly = new And(Filters.eq("a", 1), Filters.or(Filters.eq("c", 3))) {
                private static final long serialVersionUID = 1L;

                @Override
                protected void appendParametersTo(final List<Object> out) {
                    out.addAll(parameters());
                }
            };

            assertParametersEverywhere(List.of(1, 3), hookOnly);

            final And tagged = new And(Filters.eq("a", 1)) {
                private static final long serialVersionUID = 1L;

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

            assertParametersEverywhere(List.of("tag", 1), tagged);
            final List<Object> out = new ArrayList<>();
            tagged.appendParametersTo(out);
            assertEquals(List.of("tag", 1), out);

            // hook declared below the class that declares the parameters() override: the hook is used when nested
            assertParametersEverywhere(List.of("tagged", 1), new TaggingAndWithDelegatingHook(Filters.eq("a", 1)));
        }

        @Test
        void testSubclassOverridingOnlyParametersIsHonouredWhenNested() {
            // a user subclass that overrides parameters() but not appendParametersTo(List) must give the same
            // answer whether it is the outermost condition or nested in a junction / cell / criteria
            final And custom = new And(Filters.eq("a", 1)) {
                private static final long serialVersionUID = 1L;

                @Override
                public ImmutableList<Object> parameters() {
                    final List<Object> extended = new ArrayList<>();
                    extended.add("extra");
                    extended.addAll(super.parameters());
                    return ImmutableList.wrap(extended);
                }
            };

            assertParametersEverywhere(List.of("extra", 1), custom);

            // ComposableCell subclass: Not's own hook is above the override, so the override must win when nested
            final Not customNot = new Not(Filters.eq("a", 1)) {
                private static final long serialVersionUID = 1L;

                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.of("notX");
                }
            };

            assertParametersEverywhere(List.of("notX"), customNot);

            // a subclass that inherits (rather than declares) the parameters() override is still honoured
            assertParametersEverywhere(List.of("tagged", 1), new TaggingAndChild(Filters.eq("a", 1)));
            assertParametersEverywhere(List.of("tagged", 1, 3), new TaggingAndChild(Filters.eq("a", 1), Filters.or(Filters.eq("c", 3))));

            // a subclass that overrides both, with parameters() built through its own hook, is consistent everywhere
            final And both = new And(Filters.eq("a", 1)) {
                private static final long serialVersionUID = 1L;

                @Override
                public ImmutableList<Object> parameters() {
                    final List<Object> out = new ArrayList<>();
                    appendParametersTo(out);
                    return ImmutableList.wrap(out);
                }

                @Override
                protected void appendParametersTo(final List<Object> out) {
                    out.add("hooked");
                    super.appendParametersTo(out);
                }
            };

            assertParametersEverywhere(List.of("hooked", 1), both);
        }

        @Test
        void testDeeplyNestedJunctionParametersDoNotOverflowStackAndPreserveOrder() {
            final int depth = 10_000;
            Condition leftDeep = Filters.eq("c0", 0);
            for (int i = 1; i < depth; i++) {
                final Condition leaf = Filters.eq("c" + i, i);
                leftDeep = (i & 1) == 0 ? new And(List.of(leftDeep, leaf), true) : new Or(List.of(leftDeep, leaf), true);
            }

            final ImmutableList<Object> leftParams = leftDeep.parameters();
            assertEquals(depth, leftParams.size());
            for (int i = 0; i < depth; i++) {
                assertEquals(i, leftParams.get(i));
            }

            Condition rightDeep = Filters.eq("c" + (depth - 1), depth - 1);
            for (int i = depth - 2; i >= 0; i--) {
                final Condition leaf = Filters.eq("c" + i, i);
                rightDeep = (i & 1) == 0 ? new And(List.of(leaf, rightDeep), true) : new Or(List.of(leaf, rightDeep), true);
            }

            assertEquals(leftParams, rightDeep.parameters());
        }
    }

    @Nested
    class Rendering {
        @Test
        void testDeepJunctionsCanBeConstructedAndRenderedInBothDirections() {
            final int depth = 10_000;
            final Equal repeated = Filters.eq("sortKey", 2);
            Condition left = Filters.eq("firstName", 1);
            Condition right = left;

            for (int i = 0; i < depth; i++) {
                left = new And(left, repeated);
                right = new Or(repeated, right);
            }

            assertEquals("((".repeat(depth) + "first_name = 1" + ") AND (sort_key = 2))".repeat(depth), left.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("((sortKey = 2) OR (".repeat(depth) + "firstName = 1" + "))".repeat(depth), right.toSql(null));
        }

        @Test
        void testNestedRendererHonorsSubclassesAndEmptyIdentities() {
            final Or custom = new Or(Filters.eq("ignored", 1)) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "custom -- comment";
                }
            };
            assertEquals("((1 = 1) AND (((custom -- comment\n) OR (1 = 0))))", new And(Filters.and(), new Or(custom, Filters.or())).toString());

            final And invalid = new And(Filters.eq("ok", 1)) {
                @Override
                public ImmutableList<Condition> conditions() {
                    return ImmutableList.of(Filters.where(Filters.eq("id", 1)));
                }
            };
            assertThrows(IllegalArgumentException.class, () -> new Or(invalid));
        }

        @Test
        void testDefaultConstructorToString() {
            Junction junction = new Junction();

            assertNotNull(junction.toSql(NamingPolicy.NO_CHANGE));
            assertNotNull(junction.toString());
            assertNotNull(junction.toSql(null));
            assertEquals("", junction.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testDefaultConstructorToString_NullOperatorWithConditions() {
            // Simulate Kryo-deserialized state: default-constructed Junction (operator=null)
            // populated with non-null conditions afterwards. Must not NPE.
            Junction junction = new Junction();
            junction.conditions.add(Filters.eq("a", 1));
            junction.conditions.add(Filters.eq("b", 2));

            String result = junction.toSql(NamingPolicy.NO_CHANGE);
            assertNotNull(result);
            // The rendering should include both conditions and a "null" placeholder for the operator
            assertTrue(result.contains("a"));
            assertTrue(result.contains("b"));
            assertTrue(result.contains("null"));
        }

        @Test
        void testNullNamingPolicyIsNormalizedBeforeRenderingChildren() {
            final SqlExpression child = new SqlExpression("firstName = 'Ada'") {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return Objects.requireNonNull(namingPolicy, "namingPolicy").convert("firstName") + " = 'Ada'";
                }
            };

            assertEquals("((firstName = 'Ada'))", new And(child).toSql(null));
            assertEquals("((firstName = 'Ada'))", new Or(child).toSql(null));
            assertEquals("((first_name = 'Ada'))", new And(child).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToString() {
            Junction junction = new Junction(Operator.AND, Filters.eq("active", true), Filters.isNotNull("email"));

            String result = junction.toString();

            assertTrue(result.contains("AND"));
            assertTrue(result.contains("active"));
            assertTrue(result.contains("email"));
            assertTrue(result.startsWith("("));
            assertTrue(result.endsWith(")"));
        }

        @Test
        void testToString_AllNullConditions() {
            Junction junction = new Junction(Operator.AND, Arrays.asList((Condition) null, null), true);

            String result = junction.toSql(NamingPolicy.NO_CHANGE);

            assertNotNull(result);
            assertEquals("1 = 1", result);
        }

        @Test
        void testToString_DefaultNamingPolicy() {
            Junction junction = new Junction(Operator.AND, Filters.eq("userName", "John"), Filters.gt("userAge", 18));

            String sql = junction.toString();
            assertNotNull(sql);
            assertTrue(sql.contains("userName") || sql.contains("user_name"));
        }

        @Test
        void testToString_WithNullConditionInList() {
            Junction junction = new Junction(Operator.AND, Arrays.asList(Filters.eq("a", 1), null, Filters.eq("b", 2)), true);

            String result = junction.toSql(NamingPolicy.NO_CHANGE);
            assertNotNull(result);
            assertTrue(result.contains("a"));
            assertTrue(result.contains("b"));
        }

        @Test
        void testToStringEmptyUsesBooleanIdentities() {
            assertEquals("1 = 1", new Junction(Operator.AND).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("1 = 0", new Junction(Operator.OR).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("1 = 1", new Junction(Operator.AND).toString());
            assertEquals("1 = 0", new Junction(Operator.OR).toString());
        }

        @Test
        void testToStringNested() {
            Junction inner = new Junction(Operator.OR, Filters.eq("priority", 1), Filters.eq("priority", 2));

            Junction outer = new Junction(Operator.AND, Filters.eq("status", "active"), inner);

            String sql = outer.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(sql.contains("AND"));
            assertTrue(sql.contains("OR"));
        }

        @Test
        void testToStringWithNamingPolicy() {
            Junction junction = new Junction(Operator.AND, Filters.eq("status", "active"), Filters.gt("age", 18));

            String sql = junction.toSql(NamingPolicy.SNAKE_CASE);

            assertNotNull(sql);
            assertTrue(sql.contains("AND"));
            assertTrue(sql.contains("status"));
            assertTrue(sql.contains("age"));
        }

        @Test
        void testToStringWithParentheses() {
            Junction junction = new Junction(Operator.OR, Filters.eq("status", "active"), Filters.eq("status", "pending"));

            String sql = junction.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(sql.startsWith("("));
            assertTrue(sql.endsWith(")"));
            assertTrue(sql.contains(" OR "));
        }
    }

    @Nested
    class Equality {
        @Test
        void testDefaultInstanceHashUsesANullOperator() {
            final Junction left = new Junction();
            final Junction right = new Junction();

            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testDeepJunctionsKeepValueSemanticsAndListHashOrder() {
            Condition first = Filters.eq("x", 1);
            Condition copy = Filters.eq("x", 1);
            Condition different = Filters.eq("x", 2);
            final Condition sibling = Filters.eq("y", 3);
            int expectedHash = first.hashCode();
            for (int i = 0; i < 10_000; i++) {
                final boolean left = (i & 1) == 0;
                first = left ? new And(first, sibling) : new Or(sibling, first);
                copy = left ? new And(copy, sibling) : new Or(sibling, copy);
                different = left ? new And(different, sibling) : new Or(sibling, different);
                final int listHash = left ? 31 * (31 + expectedHash) + sibling.hashCode() : 31 * (31 + sibling.hashCode()) + expectedHash;
                expectedHash = 31 * (31 * 17 + first.operator().hashCode()) + listHash;
            }

            assertEquals(first, copy);
            assertNotEquals(first, different);
            assertEquals(expectedHash, first.hashCode());
            assertEquals(first.hashCode(), copy.hashCode());
        }

        @Test
        void testSubclassOverridingConditionsIsHonoredByParametersSqlEqualsAndHashCode() {
            final ImmutableList<Condition> overrideA = ImmutableList.of(new Equal("a", 1), new Equal("b", 2));
            final ImmutableList<Condition> overrideB = ImmutableList.of(new Equal("a", 1), new Equal("b", 2));
            final ImmutableList<Condition> overrideC = ImmutableList.of(new Equal("a", 1), new Equal("b", 3));

            final class CustomAnd extends And {
                private final ImmutableList<Condition> overridden;

                CustomAnd(final Condition ignored, final ImmutableList<Condition> overridden) {
                    super(ignored);
                    this.overridden = overridden;
                }

                @Override
                public ImmutableList<Condition> conditions() {
                    return overridden;
                }
            }

            final Junction subA = new CustomAnd(new Equal("ignored", 99), overrideA);
            final Junction subB = new CustomAnd(new Equal("ignored", 42), overrideB);
            final Junction subC = new CustomAnd(new Equal("ignored", 99), overrideC);

            assertEquals(List.of(1, 2), subA.parameters());
            final List<Object> appended = new ArrayList<>();
            subA.appendParametersTo(appended);
            assertEquals(List.of(1, 2), appended);
            assertEquals("((a = 1) AND (b = 2))", subA.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(subA, subB);
            assertEquals(subA.hashCode(), subB.hashCode());
            assertNotEquals(subA, subC);
        }

        @Test
        void testNotEqualsShortCircuitsOnSharedTail() {
            Condition shared = new Equal("x", 1);
            for (int i = 0; i < 100; i++) {
                shared = new Not(shared);
            }
            assertEquals(new Not(shared), new Not(shared));
            assertNotEquals(new Not(shared), new Not(new Not(shared)));
        }

        @Test
        void testHashCode() {
            Junction j1 = new Junction(Operator.AND, Filters.eq("a", 1));
            Junction j2 = new Junction(Operator.AND, Filters.eq("a", 1));

            assertEquals(j1.hashCode(), j2.hashCode());
        }

        @Test
        void testHashCodeDifferent() {
            Junction j1 = new Junction(Operator.AND, Filters.eq("a", 1));
            Junction j2 = new Junction(Operator.OR, Filters.eq("a", 1));

            assertNotEquals(j1.hashCode(), j2.hashCode());
        }

        @Test
        void testEquals() {
            Junction j1 = new Junction(Operator.AND, Filters.eq("status", "active"), Filters.gt("age", 18));
            Junction j2 = new Junction(Operator.AND, Filters.eq("status", "active"), Filters.gt("age", 18));
            Junction diffConditions = new Junction(Operator.AND, Filters.eq("b", 2));
            Junction diffOperator = new Junction(Operator.OR, Filters.eq("status", "active"), Filters.gt("age", 18));

            assertEquals(j1, j1);
            assertEquals(j1, j2);
            assertNotEquals(j1, diffConditions);
            assertNotEquals(j1, diffOperator);
            assertNotEquals(j1, null);
            assertNotEquals(null, j1);
            assertNotEquals(j1, "not a junction");
        }

        @Test
        void testEqualsExactClassNotSubtype() {
            // getClass()-based equals: a raw Junction(AND, ...) is NOT equal to a subtype (And) with identical fields.
            Junction rawAnd = new Junction(Operator.AND, Filters.eq("a", 1));
            And and = new And(Filters.eq("a", 1));

            assertNotEquals(rawAnd, and);
            assertNotEquals(and, rawAnd);

            // Same-type equality is unaffected.
            assertEquals(and, new And(Filters.eq("a", 1)));
            // Descending through NOT must preserve exact class checks for the wrapped junction.
            assertNotEquals(new Or(new Not(and)), new Or(new Not(rawAnd)));
            assertNotEquals(new And(and), new And(new Or(Filters.eq("a", 1))));
        }

        @Test
        void testSharedBranchesCompareEachPeerAndReadFreshValuesOnEveryCall() {
            final List<Integer> values = new ArrayList<>(List.of(1));
            final And shared = new And(Filters.eq("id", values));
            final And first = new And(Filters.eq("id", List.of(1)));
            final And second = new And(Filters.eq("id", List.of(1)));
            final And different = new And(Filters.eq("id", List.of(2)));
            final Or left = new Or(shared, new Not(shared), shared);
            final Or expanded = new Or(first, new Not(second), first);
            final Or unequal = new Or(first, new Not(second), different);
            assertEquals(expanded, left);
            assertEquals(left, expanded);
            assertEquals(expanded.hashCode(), left.hashCode());
            assertNotEquals(left, unequal);
            assertNotEquals(unequal, left);

            // Shared branches are reusable within a single comparison. A retained scalar value can change later.
            values.set(0, 2);
            assertNotEquals(left, expanded);
            assertEquals(new Or(different, new Not(different), different).hashCode(), left.hashCode());
            assertNotEquals(expanded.hashCode(), left.hashCode());
        }

        @Test
        void testSharedXorBranchesBoundEqualityAndHashWork() {
            // Count calls on a leaf instead of timing the traversal. Each XOR shares the previous
            // expression twice, so expanding it naively visits this leaf 4096 times after 12 steps.
            class Value {
                int comparisons;
                int hashes;

                @Override
                public boolean equals(final Object obj) {
                    comparisons++;
                    return obj instanceof Value;
                }

                @Override
                public int hashCode() {
                    hashes++;
                    return 7;
                }
            }
            final Value value = new Value();
            ComposableCondition left = Filters.eq("id", value);
            ComposableCondition right = Filters.eq("id", new Value());
            for (int i = 0; i < 12; i++) {
                left = left.xor(Filters.eq("f", i));
                right = right.xor(Filters.eq("f", i));
            }
            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
            assertTrue(value.comparisons > 0 && value.comparisons <= 12, "leaf comparisons: " + value.comparisons);
            assertTrue(value.hashes > 0 && value.hashes <= 12, "leaf hashes: " + value.hashes);
        }

        @Test
        void testEqualsAndHashCodeWithCustomJunctionSiblingsNullRightAndNestedMismatches() {
            // Custom Junction subclass sibling exercises sibling instanceof Junction && !isStandardJunction(sibling).
            final Junction customSibling = new Junction(Operator.OR, Filters.eq("b", 2)) {
            };
            final And withCustomSibling1 = new And(new Or(Filters.eq("a", 1)), customSibling);
            final And withCustomSibling2 = new And(new Or(Filters.eq("a", 1)), customSibling);
            assertEquals(withCustomSibling1, withCustomSibling2);
            assertEquals(withCustomSibling1.hashCode(), withCustomSibling2.hashCode());

            // Nested standard Junctions of the same class with different operators or different sizes.
            assertNotEquals(new And(new Junction(Operator.AND, Filters.eq("a", 1))), new And(new Junction(Operator.OR, Filters.eq("a", 1))));
            assertNotEquals(new And(new Junction(Operator.AND, Filters.eq("a", 1))),
                    new And(new Junction(Operator.AND, Filters.eq("a", 1), Filters.eq("b", 2))));

            // Custom Junction subclass exposing a null child on the right exercises b == null in equals().
            final class CustomConditionsJunction extends Junction {
                private final List<Condition> exposed;

                CustomConditionsJunction(final List<Condition> exposed) {
                    super(Operator.AND, Filters.eq("placeholder", 1));
                    this.exposed = exposed;
                }

                @Override
                public ImmutableList<Condition> conditions() {
                    return ImmutableList.wrap(exposed);
                }
            }
            final CustomConditionsJunction leftWithNested = new CustomConditionsJunction(List.of(new Or(Filters.eq("a", 1))));
            final CustomConditionsJunction rightWithNull = new CustomConditionsJunction(Collections.singletonList(null));
            assertNotEquals(leftWithNested, rightWithNull);

            // Many nested standard Junction children exercise HashSet<Comparison> bucket collisions in equals()
            // for both left != pair.left and (left == pair.left && right != pair.right).
            final List<Condition> distinctLeft = new ArrayList<>();
            final List<Condition> distinctRight = new ArrayList<>();
            final List<Condition> sharedLeft = new ArrayList<>();
            final List<Condition> distinctRightForShared = new ArrayList<>();
            final Or shared = new Or(Filters.eq("k", 0));
            for (int i = 0; i < 40; i++) {
                distinctLeft.add(new Or(Filters.eq("k", i)));
                distinctRight.add(new Or(Filters.eq("k", i)));
                sharedLeft.add(shared);
                distinctRightForShared.add(new Or(Filters.eq("k", 0)));
            }
            assertEquals(new And(distinctLeft), new And(distinctRight));
            assertEquals(new And(sharedLeft), new And(distinctRightForShared));
        }
    }

    @Nested
    class Composition {
        @Test
        void testAlternatingAndOrChainOfNestedJunctionsStaysValid() {
            ComposableCondition chain = Filters.eq("p0", 0);

            for (int i = 1; i < 1000; i++) {
                chain = i % 2 == 0 ? chain.and(Filters.eq("p" + i, i)) : chain.or(Filters.eq("p" + i, i));
            }

            assertEquals(1000, chain.parameters().size());
            assertEquals(Integer.valueOf(999), chain.parameters().get(999));

            final ComposableCondition deep = chain;
            assertThrows(IllegalArgumentException.class, () -> deep.and(Filters.where(Filters.eq("x", 1))));
            assertThrows(IllegalArgumentException.class, () -> deep.or(new SubQuery("SELECT 1")));
        }

        @Test
        void testChainedAppendsKeepIndependentFlatSnapshots() {
            final And base = new And(Filters.eq("a", 1)).and(Filters.eq("b", 2)).and(Filters.eq("c", 3));
            final And left = base.and(Filters.eq("d", 4));
            final And right = base.and(Filters.eq("e", 5));

            assertEquals(List.of(1, 2, 3, 4), left.parameters());
            assertEquals(List.of(1, 2, 3), base.parameters());
            assertEquals(List.of(1, 2, 3, 5), right.parameters());
            assertEquals("((a = 1) AND (b = 2) AND (c = 3) AND (e = 5))", right.toString());
            final And flat = new And(Filters.eq("a", 1), Filters.eq("b", 2), Filters.eq("c", 3), Filters.eq("e", 5));
            assertEquals(flat, right);
            assertEquals(flat.hashCode(), right.hashCode());
            assertThrows(UnsupportedOperationException.class, () -> left.conditions().set(0, Filters.eq("a", 0)));

            Or chain = new Or(List.of());
            for (int i = 0; i < 10_000; i++) {
                chain = chain.or(Filters.eq("x", i));
            }
            assertEquals(10_000, chain.conditions().size());
            assertEquals(Filters.eq("x", 9_999), chain.conditions().getLast());
            assertEquals(Filters.eq("x", 0), chain.conditions().getFirst());
            final List<Object> values = chain.parameters();
            assertEquals(10_000, values.size());
            for (int i = 0; i < values.size(); i++) {
                assertEquals(i, values.get(i));
            }
        }

        @Test
        void testPersistentJunctionCannotMutateASharedPrefix() {
            final And start = new And(new Equal("id", 1));
            final And pair = start.and(new Equal("id", 2));
            final And three = pair.and(new Equal("id", 3));
            // The internal list permits insertions only when a serializer reconstructs an empty instance.
            assertThrows(UnsupportedOperationException.class, () -> pair.conditions.add(1, new Equal("id", 4)));
            assertEquals(List.of(1), start.parameters());
            assertEquals(List.of(1, 2), pair.parameters());
            assertEquals(List.of(1, 2, 3), three.parameters());
            assertNotEquals(new And(pair), new And(new Or(pair.conditions())));
        }

        @Test
        void testChainingAndAvoidsRepeatedCopiesOfThePrefix() {
            final com.sun.management.ThreadMXBean counter = allocationCounter();
            final Equal leaf = Filters.eq("x", 42);
            long fewestBytes = Long.MAX_VALUE;

            for (int run = 0; run < 3; run++) {
                final long before = counter.getCurrentThreadAllocatedBytes();
                And chain = new And(List.of());
                for (int i = 0; i < 5_000; i++) {
                    chain = chain.and(leaf);
                }
                final int count = chain.parameters().size();
                fewestBytes = Math.min(fewestBytes, counter.getCurrentThreadAllocatedBytes() - before);
                assertEquals(5_000, count);
            }

            // Copying the complete list at each append needs about 100 MB for this input.
            assertTrue(fewestBytes < 5_000_000, "Building and reading a flat AND chain allocated " + fewestBytes + " bytes");
        }

        @Test
        void testComplexJunctionAndOperation() {
            Junction junction = new Junction(Operator.AND, Filters.eq("status", "active"), Filters.between("age", 18, 65), Filters.isNotNull("email"),
                    Filters.like("name", "John%"));

            assertEquals(4, junction.conditions().size());
            String sql = junction.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(sql.contains("AND"));
        }

        @Test
        void testComplexJunctionOrOperation() {
            Junction junction = new Junction(Operator.OR, Filters.eq("priority", 1), Filters.eq("urgent", true), Filters.lt("deadline", "2025-01-01"));

            assertEquals(3, junction.conditions().size());
            String sql = junction.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(sql.contains("OR"));
        }

        @Test
        void testInitializedEmptyJunctionsComposeAsPredicates() {
            Junction junction = new Junction(Operator.OR, Filters.and(), Filters.or());

            assertEquals("((1 = 1) OR (1 = 0))", junction.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(Filters.and().and(Filters.eq("id", 1)).toSql(NamingPolicy.NO_CHANGE).contains("id = 1"));
            assertTrue(Filters.or().or(Filters.eq("id", 1)).toSql(NamingPolicy.NO_CHANGE).contains("id = 1"));
        }

        @Test
        void testJunctionWithSingleCondition() {
            Junction junction = new Junction(Operator.AND, Filters.eq("status", "active"));

            assertEquals(1, junction.conditions().size());
            assertFalse(junction.toSql(NamingPolicy.NO_CHANGE).isEmpty());
        }

        @Test
        void testNestedEmptyJunctionsAreAcceptedEverywhere() {
            assertEquals("((1 = 0))", Filters.and(Filters.or()).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("((1 = 1) OR (id = 1))", Filters.or(Filters.and(), Filters.eq("id", 1)).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("((1 = 1) OR (id = 1))", Filters.and().or(Filters.eq("id", 1)).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("((id = 1) AND (1 = 0))", Filters.eq("id", 1).and(Filters.or()).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("NOT (1 = 1)", Filters.and().not().toSql(NamingPolicy.NO_CHANGE));
            assertEquals("NOT (1 = 0)", new Not(Filters.or()).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("WHERE 1 = 1", new Where(Filters.and()).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("WHERE ((id = 1) AND (1 = 0))", new Where(Filters.and(Filters.eq("id", 1), Filters.or())).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("HAVING 1 = 0", new Having(Filters.or()).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("ON 1 = 1", new On(Filters.and()).toSql(NamingPolicy.NO_CHANGE));
            assertNotNull(Filters.and().xor(Filters.eq("id", 1)));

            // A blank SqlExpression is still an empty predicate and stays rejected in every position.
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.expr("  ")));
            assertThrows(IllegalArgumentException.class, () -> Filters.eq("id", 1).or(Filters.expr("")));
            assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr(" ")));
            // Uninitialized junctions (null operator) stay rejected.
            assertThrows(IllegalArgumentException.class, () -> Filters.and(new Or()));
            assertThrows(IllegalArgumentException.class, () -> new Where(new And()));
        }

        @Test
        void testNestedJunctions() {
            Junction inner1 = new Junction(Operator.AND, Filters.eq("a", 1), Filters.eq("b", 2));
            Junction inner2 = new Junction(Operator.AND, Filters.eq("c", 3), Filters.eq("d", 4));
            Junction outer = new Junction(Operator.OR, inner1, inner2);

            String result = outer.toString();

            assertTrue(result.contains("OR"));
            assertTrue(result.contains("AND"));
            assertTrue(result.contains("a"));
            assertTrue(result.contains("b"));
            assertTrue(result.contains("c"));
            assertTrue(result.contains("d"));
        }
    }

    private static com.sun.management.ThreadMXBean allocationCounter() {
        final java.lang.management.ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
        assumeTrue(threadBean instanceof com.sun.management.ThreadMXBean, "per-thread allocation counter unavailable");
        final com.sun.management.ThreadMXBean allocationBean = (com.sun.management.ThreadMXBean) threadBean;
        assumeTrue(allocationBean.isThreadAllocatedMemorySupported() && allocationBean.isThreadAllocatedMemoryEnabled(),
                "per-thread allocation counter unsupported or disabled");
        return allocationBean;
    }

    /**
     * Asserts that {@code condition} yields exactly {@code expected} as the outermost condition and nested in
     * and / or / not / where / Criteria / exists(subQuery), at several positions and depths.
     */
    private static void assertParametersEverywhere(final List<Object> expected, final Condition condition) {
        final List<Object> withTail = new ArrayList<>(expected);
        withTail.add(2);
        final List<Object> withHead = new ArrayList<>();
        withHead.add(0);
        withHead.addAll(expected);

        assertEquals(expected, condition.parameters());
        assertEquals(withTail, Filters.and(condition, Filters.eq("b", 2)).parameters());
        assertEquals(withHead, Filters.or(Filters.eq("z", 0), condition).parameters());
        assertEquals(expected, Filters.not(condition).parameters());
        assertEquals(withTail, Filters.and(Filters.not(condition), Filters.eq("b", 2)).parameters());
        assertEquals(withHead, Filters.or(Filters.eq("z", 0), Filters.and(Filters.not(Filters.or(condition)))).parameters());
        assertEquals(expected, Filters.where(condition).parameters());
        assertEquals(withTail, Filters.where(Filters.and(condition, Filters.eq("b", 2))).parameters());
        assertEquals(expected, Criteria.builder().where(condition).build().parameters());
        assertEquals(withTail, Criteria.builder().where(Filters.or(condition, Filters.eq("b", 2))).build().parameters());
        assertEquals(withHead, Criteria.builder().where(Filters.eq("z", 0)).having(Filters.not(condition)).build().parameters());
        assertEquals(expected, Filters.exists(Filters.subQuery("t", List.of("id"), Criteria.builder().where(condition).build())).parameters());
        assertEquals(withTail, Filters.and(Filters.exists(Filters.subQuery("t", List.of("id"), condition)), Filters.eq("b", 2)).parameters());
    }

    /** An {@code And} whose {@code parameters()} override is inherited by {@link TaggingAndChild}. */
    private static class TaggingAnd extends And {
        private static final long serialVersionUID = 1L;

        TaggingAnd(final Condition... conditions) {
            super(conditions);
        }

        @Override
        public ImmutableList<Object> parameters() {
            final List<Object> extended = new ArrayList<>();
            extended.add("tagged");
            extended.addAll(super.parameters());
            return ImmutableList.wrap(extended);
        }
    }

    private static final class TaggingAndChild extends TaggingAnd {
        private static final long serialVersionUID = 1L;

        TaggingAndChild(final Condition... conditions) {
            super(conditions);
        }
    }

    private static final class TaggingAndWithDelegatingHook extends TaggingAnd {
        private static final long serialVersionUID = 1L;

        TaggingAndWithDelegatingHook(final Condition... conditions) {
            super(conditions);
        }

        @Override
        protected void appendParametersTo(final List<Object> out) {
            out.addAll(parameters());
        }
    }

    private static final class TestComposableWrapper extends ComposableCell {
        TestComposableWrapper(final Condition condition) {
            super(Operator.NOT, condition);
        }
    }
}
