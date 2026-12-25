package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/** Construction defaults and uninitialized states shared across condition implementations. */
class ConditionInitializationContractTest extends TestBase {

    // Regression: Using.columnNames, AbstractBetween.minValue/maxValue, AbstractIn.values, AbstractInSubQuery.subQuery and
    // SubQuery.propNames/condition were not final, so a condition published through a data race could expose them unset
    // (Using.columnNames() returned an empty list while toSql() still rendered the columns). Conditions are immutable
    // and shared freely; the Java memory model guarantees safe publication only for final fields.
    @ParameterizedTest(name = "{0} publishes final condition state")
    @ValueSource(classes = { AbstractCondition.class, AbstractBetween.class, AbstractIn.class, AbstractInSubQuery.class, Binary.class, Cell.class,
            ComposableCell.class, Junction.class, Join.class, Limit.class, On.class, Using.class, SubQuery.class, SqlExpression.class, Criteria.class,
            GroupBy.class, OrderBy.class })
    void testConditionStateFieldsAreFinalForSafePublication(final Class<?> cls) {
        for (final java.lang.reflect.Field field : cls.getDeclaredFields()) {
            final int modifiers = field.getModifiers();

            if (!java.lang.reflect.Modifier.isStatic(modifiers) && !java.lang.reflect.Modifier.isTransient(modifiers)) {
                assertTrue(java.lang.reflect.Modifier.isFinal(modifiers), cls.getSimpleName() + "." + field.getName());
            }
        }
    }

    @ParameterizedTest(name = "{0}: serialization constructor")
    @ValueSource(classes = { All.class, Any.class, CrossJoin.class, Exists.class, FullJoin.class, GreaterThan.class, GreaterThanOrEqual.class, Having.class,
            In.class, InnerJoin.class, InSubQuery.class, IsInfinite.class, IsNaN.class, IsNotInfinite.class, IsNotNaN.class, IsNotNull.class, IsNull.class,
            LeftJoin.class, LessThan.class, LessThanOrEqual.class, Like.class, NaturalJoin.class, Not.class, NotEqual.class, NotExists.class, NotIn.class,
            NotInSubQuery.class, NotLike.class, OrderBy.class, RightJoin.class, Some.class, Using.class, Where.class })
    void testSerializationConstructorLeavesConditionUninitialized(final Class<? extends Condition> type) throws Exception {
        // Serializers create these shells before restoring fields; no operator or binding may be fabricated.
        final Condition condition = type.getDeclaredConstructor().newInstance();
        assertNull(condition.operator());
        assertEquals(List.of(), condition.parameters());
        final Condition equivalent = type.getDeclaredConstructor().newInstance();
        assertEquals(condition, equivalent);
        assertEquals(condition.hashCode(), equivalent.hashCode());
    }

    @Test
    void testSerializationConstructorsRetainUnsetBetweenBounds() {
        for (final AbstractBetween condition : List.of(new Between(), new NotBetween())) {
            assertNull(condition.operator());
            assertNull(condition.propName());
            assertNull(condition.minValue());
            assertNull(condition.maxValue());
            assertTrue(condition.parameters().isEmpty());
        }
        assertNull(new Exists().subQuery());
        assertNull(new NotExists().subQuery());
        assertTrue(new Using().columnNames().isEmpty());
        assertEquals(0, new SqlExpression().hashCode());
    }

    @Test
    void testNullDefaultsAndEmptyInputsKeepTheirExistingMeaning() {
        assertEquals("age IS NULL", new Equal("age", null).toSql(null));
        assertEquals("age IS NOT NULL", SqlExpression.notEqual("age", null));
        assertEquals("SELECT id FROM users", new SubQuery("users", List.of("id"), null).toSql(null));
        assertEquals("1 = 1", new And((Condition[]) null).toString());
        assertEquals("1 = 0", new Or((Collection<Condition>) null).toString());
        assertEquals("", SqlExpression.allOf((String[]) null));
        assertEquals("", SqlExpression.plus((Object[]) null));
        assertNull(Operator.of(null));
        assertTrue(Criteria.builder().build().findConditions(null).isEmpty());
        assertFalse(new Equal("age", null).equals(null));
    }
}
