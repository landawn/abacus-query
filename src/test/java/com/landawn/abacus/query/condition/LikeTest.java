package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.NamingPolicy;

public class LikeTest extends TestBase {

    @Test
    void testConstructor() {
        Like condition = new Like("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.LIKE, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new Like(property, 25));
    }

    @Test
    void testConstructorRejectsNullPattern() {
        // `field LIKE null` is no longer renderable: the constructor rejects the null pattern with a pointed message.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Like("field", null));
        assertEquals("propValue must not be null for LIKE; use an IS NULL/IS NOT NULL condition instead", ex.getMessage());
    }

    @ParameterizedTest(name = "[{index}] {0} LIKE {1}")
    @MethodSource("wildcardPatternCases")
    void testConstructorWithWildcardPatterns(final String propName, final String pattern) {
        Like condition = new Like(propName, pattern);

        assertNotNull(condition);
        assertEquals(propName, condition.propName());
        assertEquals(Operator.LIKE, condition.operator());
        assertEquals(pattern, condition.propValue());
    }

    @Test
    void testOperator() {
        Like condition = new Like("field", "value");
        assertEquals(Operator.LIKE, condition.operator());
    }

    @Test
    void testPropName() {
        Like condition = new Like("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueAsInteger() {
        Like condition = new Like("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        Like condition = new Like("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testPropValuePreservesCase() {
        // Note: LIKE is typically case-insensitive in many databases,
        // but the pattern itself is preserved as-is
        Like upperCase = new Like("name", "JOHN%");
        Like lowerCase = new Like("name", "john%");
        Like mixedCase = new Like("name", "JoHn%");

        assertEquals("JOHN%", upperCase.propValue());
        assertEquals("john%", lowerCase.propValue());
        assertEquals("JoHn%", mixedCase.propValue());
    }

    @Test
    void testPropValueCommonPatterns() {
        Like startsWith = new Like("title", "The%");
        Like endsWith = new Like("filename", "%.pdf");
        Like contains = new Like("description", "%important%");
        Like exactLength = new Like("code", "___");
        Like complexPattern = new Like("product_code", "P_%_2023");

        assertEquals("The%", startsWith.propValue());
        assertEquals("%.pdf", endsWith.propValue());
        assertEquals("%important%", contains.propValue());
        assertEquals("___", exactLength.propValue());
        assertEquals("P_%_2023", complexPattern.propValue());
    }

    @Test
    void testParametersWithStringValue() {
        Like condition = new Like("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        Like condition = new Like("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} LIKE {1} -> {2}")
    @MethodSource("patternMatchingSqlCases")
    void testToSqlPatternMatching(final String propName, final String pattern, final String expectedSql) {
        Like condition = new Like(propName, pattern);
        assertEquals(expectedSql, condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @ParameterizedTest(name = "[{index}] {0} LIKE {1} ({2}) -> {3}")
    @MethodSource("toSqlNamingPolicyCases")
    void testToSqlWithNamingPolicy(final String propName, final String pattern, final NamingPolicy policy, final String expectedSql) {
        Like condition = new Like(propName, pattern);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        Like condition = new Like("code", "A_B_C");
        assertEquals("code LIKE 'A_B_C'", condition.toString());
    }

    @Test
    void testToStringWithEmptyPattern() {
        Like condition = new Like("field", "");

        assertEquals("", condition.propValue());
        assertEquals("field LIKE ''", condition.toString());
    }

    @Test
    void testToStringWithMultipleWildcards() {
        Like condition = new Like("address", "%Street%Apt%");

        assertEquals("%Street%Apt%", condition.propValue());
        assertEquals("address LIKE '%Street%Apt%'", condition.toString());
    }

    @Test
    void testHashCode() {
        Like cond1 = new Like("age", 25);
        Like cond2 = new Like("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        Like cond1 = new Like("age", 25);
        Like cond2 = new Like("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        Like condition1 = new Like("name", "John%");
        Like condition2 = new Like("name", "John%");
        Like condition3 = new Like("name", "Jane%");
        Like condition4 = new Like("title", "John%");

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, condition4);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testEqualsDifferentOperator() {
        Like like = new Like("field", "%pattern%");
        NotLike notLike = new NotLike("field", "%pattern%");
        assertNotEquals(like, notLike);
    }

    @Test
    void testNot() {
        Like condition = new Like("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        Like cond1 = new Like("a", 1);
        Like cond2 = new Like("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        Like cond1 = new Like("a", 1);
        Like cond2 = new Like("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> wildcardPatternCases() {
        return Stream.of(Arguments.of("name", "John%"), Arguments.of("email", "%@example.com"), Arguments.of("product_name", "%phone%"),
                Arguments.of("word", "A___E"), Arguments.of("path", "%\\_%"));
    }

    private static Stream<Arguments> patternMatchingSqlCases() {
        return Stream.of(Arguments.of("name", "John%", "name LIKE 'John%'"), Arguments.of("email", "%@example.com", "email LIKE '%@example.com'"),
                Arguments.of("description", "%important%", "description LIKE '%important%'"));
    }

    private static Stream<Arguments> toSqlNamingPolicyCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName LIKE 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name LIKE 'Bob'"),
                Arguments.of("firstName", "J%", NamingPolicy.SCREAMING_SNAKE_CASE, "FIRST_NAME LIKE 'J%'"));
    }
}
