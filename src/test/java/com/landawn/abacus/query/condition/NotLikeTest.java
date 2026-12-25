package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

public class NotLikeTest extends TestBase {

    @Test
    void testConstructor() {
        NotLike condition = new NotLike("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.NOT_LIKE, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new NotLike(property, 25));
    }

    @Test
    void testConstructorRejectsNullPattern() {
        // A null pattern is rejected at construction: `x NOT LIKE NULL` can never be true under three-valued logic.
        IllegalArgumentException directEx = assertThrows(IllegalArgumentException.class, () -> new NotLike("field", null));
        assertEquals("propValue must not be null for NOT LIKE; use an IS NULL/IS NOT NULL condition instead", directEx.getMessage());

        IllegalArgumentException factoryEx = assertThrows(IllegalArgumentException.class, () -> Filters.notLike("name", null));
        assertEquals("propValue must not be null for NOT LIKE; use an IS NULL/IS NOT NULL condition instead", factoryEx.getMessage());
    }

    @ParameterizedTest(name = "[{index}] {0} NOT LIKE {1}")
    @MethodSource("wildcardPatternCases")
    void testConstructorWithWildcardPatterns(final String propName, final String pattern) {
        NotLike notLike = Filters.notLike(propName, pattern);

        assertEquals(propName, notLike.propName());
        assertEquals(Operator.NOT_LIKE, notLike.operator());
        assertEquals(pattern, notLike.propValue());
    }

    @Test
    void testOperator() {
        NotLike condition = new NotLike("field", "value");
        assertEquals(Operator.NOT_LIKE, condition.operator());
    }

    @Test
    void testPropName() {
        NotLike condition = new NotLike("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueAsInteger() {
        NotLike condition = new NotLike("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        NotLike condition = new NotLike("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testPropValueComplexPatterns() {
        NotLike pattern1 = Filters.notLike("path", "/temp/%/%.tmp");
        NotLike pattern2 = Filters.notLike("email", "%@%.%");
        NotLike pattern3 = Filters.notLike("code", "A_B_C%");

        assertEquals("/temp/%/%.tmp", pattern1.propValue());
        assertEquals("%@%.%", pattern2.propValue());
        assertEquals("A_B_C%", pattern3.propValue());
    }

    @Test
    void testParametersWithStringValue() {
        NotLike condition = new NotLike("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        NotLike condition = new NotLike("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} NOT LIKE {1} -> {2}")
    @MethodSource("excludePatternSqlCases")
    void testToSqlExcludePatterns(final String propName, final String pattern, final String expectedSql) {
        NotLike condition = new NotLike(propName, pattern);
        assertEquals(expectedSql, condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @ParameterizedTest(name = "[{index}] {0} NOT LIKE {1} ({2}) -> {3}")
    @MethodSource("toSqlNamingPolicyCases")
    void testToSqlWithNamingPolicy(final String propName, final String pattern, final NamingPolicy policy, final String expectedSql) {
        NotLike condition = new NotLike(propName, pattern);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        NotLike notLike = Filters.notLike("description", "%important%");

        assertEquals("description NOT LIKE '%important%'", notLike.toString());
    }

    @Test
    void testHashCode() {
        NotLike cond1 = new NotLike("age", 25);
        NotLike cond2 = new NotLike("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        NotLike cond1 = new NotLike("age", 25);
        NotLike cond2 = new NotLike("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        NotLike notLike1 = Filters.notLike("name", "%test%");
        NotLike notLike2 = Filters.notLike("name", "%test%");
        NotLike notLike3 = Filters.notLike("name", "%demo%");
        NotLike notLike4 = Filters.notLike("email", "%test%");

        assertTrue(notLike1.equals(notLike1));
        assertTrue(notLike1.equals(notLike2));
        assertFalse(notLike1.equals(notLike3));
        assertFalse(notLike1.equals(notLike4));
        assertFalse(notLike1.equals(null));
        assertFalse(notLike1.equals("not a NotLike"));
    }

    @Test
    void testEqualsDifferentOperator() {
        NotLike notLike = new NotLike("field", "%test%");
        Like like = new Like("field", "%test%");
        assertNotEquals(notLike, like);
    }

    @Test
    void testNot() {
        NotLike condition = new NotLike("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        NotLike cond1 = new NotLike("a", 1);
        NotLike cond2 = new NotLike("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        NotLike cond1 = new NotLike("a", 1);
        NotLike cond2 = new NotLike("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> wildcardPatternCases() {
        return Stream.of(Arguments.of("productName", "%temp%"), Arguments.of("email", "%@gmail.com"), Arguments.of("code", "___"));
    }

    private static Stream<Arguments> excludePatternSqlCases() {
        return Stream.of(Arguments.of("productName", "%temp%", "productName NOT LIKE '%temp%'"), Arguments.of("filename", "%.tmp", "filename NOT LIKE '%.tmp'"),
                Arguments.of("code", "TEST%", "code NOT LIKE 'TEST%'"));
    }

    private static Stream<Arguments> toSqlNamingPolicyCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName NOT LIKE 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name NOT LIKE 'Bob'"),
                Arguments.of("user_name", "admin%", NamingPolicy.SCREAMING_SNAKE_CASE, "USER_NAME NOT LIKE 'admin%'"));
    }
}
