package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class BetweenTest extends TestBase {

    @Test
    void testConstructor() {
        Between condition = new Between("age", 18, 65);
        assertEquals("age", condition.propName());
        assertEquals(Integer.valueOf(18), condition.minValue());
        assertEquals(Integer.valueOf(65), condition.maxValue());
        assertEquals(Operator.BETWEEN, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "   ", "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new Between(property, 10, 20));
    }

    @Test
    void testConstructorRejectsNullBounds() {
        assertThrows(IllegalArgumentException.class, () -> new Between("field", null, 10));
        assertThrows(IllegalArgumentException.class, () -> new Between("field", 1, null));
    }

    @Test
    void testFactoryRejectsNullValues() {
        assertThrows(IllegalArgumentException.class, () -> Filters.between("value", null, 100));
        assertThrows(IllegalArgumentException.class, () -> Filters.between("value", 0, null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("typedRangeBounds")
    void testConstructorWithTypedBounds(final String description, final Between condition, final Object expectedMin, final Object expectedMax) {
        assertEquals(expectedMin, condition.minValue());
        assertEquals(expectedMax, condition.maxValue());
    }

    @Test
    void testPredicateBoundsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Between("value", Filters.eq("x", 1), 100));
        assertThrows(IllegalArgumentException.class, () -> new Between("value", 0, Filters.exists(Filters.subQuery("SELECT 1"))));
    }

    // A NamedProperty bound was rendered as a string literal ('lo') instead of the column it names.
    @Test
    void testNamedPropertyBoundIsRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Between("a", NamedProperty.of("lo"), 5));
        assertEquals("minValue must not be a NamedProperty; for a column reference use Filters.expr(\"lo\")", ex.getMessage());

        ex = assertThrows(IllegalArgumentException.class, () -> new NotBetween("a", 1, NamedProperty.of("hi")));
        assertEquals("maxValue must not be a NamedProperty; for a column reference use Filters.expr(\"hi\")", ex.getMessage());

        assertEquals("a BETWEEN lo AND 5", new Between("a", Filters.expr("lo"), 5).toString());
    }

    @Test
    void testGetOperator() {
        Between condition = new Between("field", 1, 10);
        assertEquals(Operator.BETWEEN, condition.operator());
    }

    @Test
    void testGetPropName() {
        Between condition = new Between("salary", 50000, 100000);
        assertEquals("salary", condition.propName());
    }

    @Test
    void testGetMinValue() {
        Between condition = new Between("price", 10.0, 50.0);
        Double min = condition.minValueAs(Double.class);
        assertEquals(10.0, min);
        assertEquals(10.0, condition.minValue());
    }

    @Test
    void testGetMaxValue() {
        Between condition = new Between("price", 10.0, 50.0);
        Double max = condition.maxValueAs(Double.class);
        assertEquals(50.0, max);
        assertEquals(50.0, condition.maxValue());
    }

    @Test
    void testParameters() {
        Between condition = new Between("age", 18, 65);
        List<Object> params = condition.parameters();
        assertEquals(2, params.size());
        assertEquals(18, (int) params.get(0));
        assertEquals(65, (int) params.get(1));
    }

    @Test
    void testParametersWithConditionValues() {
        SubQuery minQuery = Filters.subQuery("SELECT MIN(price) FROM products");
        SubQuery maxQuery = Filters.subQuery("SELECT MAX(price) FROM products");
        Between between = new Between("price", minQuery, maxQuery);

        List<Object> params = between.parameters();
        assertNotNull(params);
        assertTrue(params.isEmpty());
    }

    @Test
    void testToString() {
        Between between = Filters.between("age", 18, 65);
        assertEquals("age BETWEEN 18 AND 65", between.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final Between condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testBetweenWithSubQueries() {
        SubQuery minSalary = Filters.subQuery("SELECT MIN(salary) FROM employees WHERE department = 'IT'");
        SubQuery maxSalary = Filters.subQuery("SELECT MAX(salary) FROM employees WHERE department = 'IT'");

        Between between = new Between("salary", minSalary, maxSalary);

        String result = between.toString();
        assertTrue(result.contains("BETWEEN"));
        assertTrue(result.contains("SELECT MIN(salary)"));
        assertTrue(result.contains("SELECT MAX(salary)"));
    }

    // An expression property name was converted as one identifier ("sum(unit_price_*_qty)"); only its identifiers
    // are converted now, while identifier names render as before.
    @Test
    void testExpressionPropNameConvertsOnlyItsIdentifiers() {
        assertEquals("SUM(unit_price * qty) BETWEEN 1 AND 9", Filters.between("SUM(unitPrice * qty)", 1, 9).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("SUM(unit_price * qty) NOT BETWEEN 1 AND 9", Filters.notBetween("SUM(unitPrice * qty)", 1, 9).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("#temp.first_name BETWEEN 1 AND 9", Filters.between("#temp.firstName", 1, 9).toSql(NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testHashCode() {
        Between cond1 = new Between("age", 18, 65);
        Between cond2 = new Between("age", 18, 65);
        Between cond3 = new Between("age", 21, 65);

        assertEquals(cond1.hashCode(), cond2.hashCode());
        assertNotEquals(cond1.hashCode(), cond3.hashCode());
    }

    @Test
    void testEquals() {
        Between between1 = Filters.between("age", 18, 65);
        Between between2 = Filters.between("age", 18, 65);
        Between between3 = Filters.between("age", 21, 65);
        Between between4 = Filters.between("age", 18, 60);
        Between between5 = Filters.between("height", 18, 65);

        assertEquals(between1, between1);
        assertEquals(between1, between2);
        assertNotEquals(between1, between3); // Different min
        assertNotEquals(between1, between4); // Different max
        assertNotEquals(between1, between5); // Different property
        assertNotEquals(between1, null);
        assertNotEquals(null, between1);
        assertNotEquals(between1, "string");
    }

    @Test
    void testDateAndCalculatedPriceRangesInPredicates() {
        Between dateRange = Filters.between("createdDate", LocalDate.of(2023, 1, 1), LocalDate.of(2023, 12, 31));

        SqlExpression minPrice = SqlExpression.of("base_price * 0.9");
        SqlExpression maxPrice = SqlExpression.of("base_price * 1.1");
        Between priceRange = new Between("offer_price", minPrice, maxPrice);

        And complexCondition = dateRange.and(priceRange).and(Filters.eq("status", "active")).and(Filters.between("quantity", 0, 5).not());

        assertNotNull(complexCondition);
        assertEquals(4, complexCondition.conditions().size());
    }

    @Test
    void testNot() {
        Between condition = new Between("age", 18, 65);
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        Between cond1 = new Between("age", 18, 65);
        Between cond2 = new Between("salary", 30000, 100000);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        Between cond1 = new Between("age", 18, 30);
        Between cond2 = new Between("age", 50, 65);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> typedRangeBounds() {
        Date startDate = new Date(1_700_000_000_000L);
        Date endDate = new Date(startDate.getTime() + 86_400_000L);
        return Stream.of(Arguments.of("Integer bounds via constructor", new Between("score", 0, 100), 0, 100),
                Arguments.of("Double bounds via constructor", new Between("price", 9.99, 99.99), 9.99, 99.99),
                Arguments.of("Double bounds via factory", Filters.between("price", 10.0, 50.0), 10.0, 50.0),
                Arguments.of("Date bounds via factory", Filters.between("createdDate", startDate, endDate), startDate, endDate),
                Arguments.of("String bounds via constructor", new Between("name", "A", "M"), "A", "M"),
                Arguments.of("String bounds via factory", Filters.between("lastName", "A", "M"), "A", "M"));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("Numeric NO_CHANGE", new Between("age", 18, 65), NamingPolicy.NO_CHANGE, "age BETWEEN 18 AND 65"),
                Arguments.of("Numeric SNAKE_CASE", new Between("userAge", 18, 65), NamingPolicy.SNAKE_CASE, "user_age BETWEEN 18 AND 65"),
                Arguments.of("String NO_CHANGE", Filters.between("grade", "A", "C"), NamingPolicy.NO_CHANGE, "grade BETWEEN 'A' AND 'C'"),
                Arguments.of("Date-string SNAKE_CASE", Filters.between("orderDate", "2023-01-01", "2023-12-31"), NamingPolicy.SNAKE_CASE,
                        "order_date BETWEEN '2023-01-01' AND '2023-12-31'"));
    }
}
