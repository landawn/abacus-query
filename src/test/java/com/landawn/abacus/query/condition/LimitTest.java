package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;

public class LimitTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testDefaultConstructor_EmptyState() {
            Limit limit = new Limit();
            Limit same = new Limit();

            assertNull(limit.expression());
            assertEquals(0, limit.count());
            assertEquals(0, limit.offset());
            assertTrue(limit.parameters().isEmpty());
            assertEquals(limit, same);
            assertEquals(limit.hashCode(), same.hashCode());
        }

        @Test
        void testConstructorWithCount() {
            Limit limit = new Limit(10);

            assertNotNull(limit);
            assertEquals(10, limit.count());
            assertEquals(0, limit.offset());
            assertNull(limit.expression());
        }

        @Test
        void testConstructorWithOffsetAndCount() {
            Limit limit = new Limit(10, 20);

            assertNotNull(limit);
            assertEquals(10, limit.count());
            assertEquals(20, limit.offset());
            assertNull(limit.expression());
        }

        @Test
        void testEdgeCaseLargeValues() {
            Limit limit = new Limit(Integer.MAX_VALUE - 1, Integer.MAX_VALUE - 1);
            assertEquals(Integer.MAX_VALUE - 1, limit.offset());
            assertEquals(Integer.MAX_VALUE - 1, limit.count());
        }

        @Test
        void testEdgeCaseZeroCount() {
            Limit limit = new Limit(0);
            assertEquals(0, limit.count());
            assertEquals(0, limit.offset());
        }

        @Test
        void testLargeCount() {
            Limit limit = new Limit(Integer.MAX_VALUE);

            assertEquals(Integer.MAX_VALUE, limit.count());
        }

        @Test
        void testLargeOffset() {
            Limit limit = new Limit(50, 1000000);

            assertEquals(1000000, limit.offset());
            assertEquals(50, limit.count());
        }

        @Test
        void testZeroOffset() {
            Limit limit = new Limit(10, 0);

            assertEquals(0, limit.offset());
            assertEquals(10, limit.count());
        }

        @Test
        void testStateFieldsAreFinalForSafePublication() {
            // Like every other condition, Limit must be safe to share across threads without synchronization,
            // which the Java memory model guarantees only for final fields.
            for (final java.lang.reflect.Field field : Limit.class.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    assertTrue(java.lang.reflect.Modifier.isFinal(field.getModifiers()), field.getName());
                }
            }

            final Limit uninitialized = new Limit();
            assertEquals(0, uninitialized.count());
            assertEquals(0, uninitialized.offset());
            assertFalse(uninitialized.isResolved());
        }
    }

    @Nested
    class Expressions {
        @Test
        void testConstructorWithExpression() {
            Limit limit = new Limit("10 OFFSET 20");

            assertNotNull(limit);
            assertEquals(SK.LIMIT + SK.SPACE + "10 OFFSET 20", limit.expression());
            // The recognized integer form is parsed into concrete count/offset (literal is still retained).
            assertEquals(10, limit.count());
            assertEquals(20, limit.offset());
        }

        @Test
        void testConstructorWithExpression_FetchNextWithoutOffset() {
            Limit limit = new Limit("FETCH NEXT 8 ROWS ONLY");
            assertEquals("FETCH NEXT 8 ROWS ONLY", limit.expression());
            assertEquals(8, limit.count());
            assertEquals(0, limit.offset());
        }

        @Test
        void testConstructorWithExpression_FloatThrows() {
            assertThrows(IllegalArgumentException.class, () -> new Limit("LIMIT 1.0"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("1.0"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("LIMIT 10 OFFSET 2.5"));
        }

        @Test
        void testConstructorWithExpression_IntegerOverflowStaysOpaque() {
            // A well-formed LIMIT whose number overflows int is accepted but left opaque (no exception).
            Limit limit = new Limit("LIMIT 9999999999");
            assertEquals("LIMIT 9999999999", limit.expression());
            assertEquals(Integer.MAX_VALUE, limit.count());
            assertEquals(0, limit.offset());
        }

        @Test
        void testConstructorWithExpression_InvalidFormatThrows() {
            // OFF is a typo of OFFSET.
            assertThrows(IllegalArgumentException.class, () -> new Limit("OFF 5 ROWS FETCH NEXT 20 ROWS ONLY"));
            // NEXT without a preceding FETCH.
            assertThrows(IllegalArgumentException.class, () -> new Limit("OFFSET 5 ROWS NEXT 20 ROWS ONLY"));
            // Missing trailing ONLY.
            assertThrows(IllegalArgumentException.class, () -> new Limit("FETCH FIRST 5 ROWS"));
            // Not a limit expression at all.
            assertThrows(IllegalArgumentException.class, () -> new Limit("SAMPLE(5)"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("FIRST 10 ROWS"));
        }

        @Test
        void testConstructorWithExpression_MybatisPlaceholder() {
            assertThrows(IllegalArgumentException.class, () -> new Limit("#{limit} OFFSET #{offset}"));
        }

        @Test
        void testConstructorWithExpression_NegativeThrows() {
            assertThrows(IllegalArgumentException.class, () -> new Limit("LIMIT -1"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("-1"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("LIMIT 10 OFFSET -5"));
        }

        @Test
        void testConstructorWithExpression_NullInput() {
            assertThrows(IllegalArgumentException.class, () -> new Limit((String) null));
        }

        @Test
        void testConstructorWithExpression_ParsesFetchForms() {
            Limit offsetFetch = new Limit("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY");
            assertEquals("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY", offsetFetch.expression());
            assertEquals(20, offsetFetch.count());
            assertEquals(5, offsetFetch.offset());

            Limit fetchFirst = new Limit("FETCH FIRST 15 ROWS ONLY");
            assertEquals("FETCH FIRST 15 ROWS ONLY", fetchFirst.expression());
            assertEquals(15, fetchFirst.count());
            assertEquals(0, fetchFirst.offset());
        }

        @Test
        void testConstructorWithExpression_ParsesMySqlCommaForm() {
            Limit limit = new Limit("20, 10");

            // MySQL "LIMIT offset, count" -> offset=20, count=10; literal kept verbatim.
            assertEquals(SK.LIMIT + SK.SPACE + "20, 10", limit.expression());
            assertEquals(10, limit.count());
            assertEquals(20, limit.offset());
        }

        @Test
        void testConstructorWithExpression_RejectsUnboundPlaceholders() {
            assertThrows(IllegalArgumentException.class, () -> new Limit("?"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("? OFFSET ?"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("?, ?"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("OFFSET ? ROWS FETCH NEXT ? ROWS ONLY"));
            assertThrows(IllegalArgumentException.class, () -> new Limit(":count"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("#{count}"));
        }

        @Test
        void testConstructorWithExpression_RowSingular() {
            Limit fetchOnly = new Limit("FETCH NEXT 5 ROW ONLY");
            assertEquals("FETCH NEXT 5 ROW ONLY", fetchOnly.expression());
            assertEquals(5, fetchOnly.count());
            assertEquals(0, fetchOnly.offset());

            Limit offsetFetch = new Limit("OFFSET 3 ROW FETCH FIRST 7 ROW ONLY");
            assertEquals(7, offsetFetch.count());
            assertEquals(3, offsetFetch.offset());
        }

        @Test
        void testConstructorWithPlaceholderExpression() {
            assertThrows(IllegalArgumentException.class, () -> Filters.limit("? OFFSET ?"));
        }

        @Test
        void testConstructorWithWhitespaceExpressionThrows() {
            assertThrows(IllegalArgumentException.class, () -> Filters.limit("   "));
        }

        @Test
        void testFactoryResolvesOffsetAndFetchNextRows() throws Exception {
            String literal = "OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY";
            final Limit limit = Filters.limit(literal);

            assertEquals("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY", limit.expression());
            assertEquals(5, limit.offset());
            assertEquals(20, limit.count());
        }

        @Test
        void testCustomExpressionFormats() {
            Limit mysqlStyle = new Limit("10, 20");
            assertEquals(SK.LIMIT + SK.SPACE + "10, 20", mysqlStyle.expression());

            Limit standardStyle = new Limit("20 OFFSET 10");
            assertEquals(SK.LIMIT + SK.SPACE + "20 OFFSET 10", standardStyle.expression());
        }
    }

    @Nested
    class Accessors {
        @Test
        void testLiteral() {
            Limit limit = new Limit("FETCH FIRST 10 ROWS ONLY");

            assertEquals("FETCH FIRST 10 ROWS ONLY", limit.expression());
        }

        @Test
        void testLiteralWithoutExpression() {
            Limit limit = new Limit(10);

            assertNull(limit.expression());
        }

        @Test
        void testHasLiteral() {
            // String-expression constructor retains a validated numeric expression.
            assertTrue(new Limit("10 OFFSET 20").hasExpression());
            assertThrows(IllegalArgumentException.class, () -> new Limit("? OFFSET ?"));

            // Numeric constructors: no literal.
            assertFalse(new Limit(10).hasExpression());
            assertFalse(new Limit(10, 20).hasExpression());
        }

        @Test
        void testGetCount() {
            Limit limit = new Limit(50);

            assertEquals(50, limit.count());
        }

        @Test
        void testGetOffset() {
            Limit limit = new Limit(25, 100);

            assertEquals(100, limit.offset());
            assertEquals(25, limit.count());
        }

        @Test
        void testIsResolvedDoesNotUseSentinelInference() {
            Limit numeric = new Limit(Integer.MAX_VALUE);
            assertTrue(numeric.isResolved());
            assertEquals(Integer.MAX_VALUE, numeric.resolvedCount().orElseThrow());
            assertEquals(0, numeric.resolvedOffset().orElseThrow());

            Limit parsed = new Limit(String.valueOf(Integer.MAX_VALUE));
            assertTrue(parsed.isResolved());
            assertEquals(Integer.MAX_VALUE, parsed.resolvedCount().orElseThrow());

            Limit opaque = new Limit("2147483648 OFFSET 2147483649");
            assertFalse(opaque.isResolved());
            assertTrue(opaque.resolvedCount().isEmpty());
            assertTrue(opaque.resolvedOffset().isEmpty());
        }

        @Test
        void testIsResolvedIsAHardRename() throws NoSuchMethodException {
            assertEquals(boolean.class, Limit.class.getMethod("isResolved").getReturnType());
            assertThrows(NoSuchMethodException.class, () -> Limit.class.getMethod("resolved"));
        }

        @Test
        void testLiteralAccessorsPreserveValidatedDigitsForEverySyntax() {
            final String count = "009223372036854775808";
            for (final String expr : List.of("LIMIT " + count + " OFFSET 000", "000," + count, "offset 000 row fetch first " + count + " rows only")) {
                final Limit limit = new Limit(expr);
                assertFalse(limit.isResolved());
                assertEquals(count, limit.countLiteral());
                assertEquals("000", limit.offsetLiteral());
            }
            assertEquals("2", new Limit(2).countLiteral());
            assertNull(new Limit(2).offsetLiteral());
            assertEquals("3", new Limit(2, 3).offsetLiteral());
            assertNull(new Limit().countLiteral());
            assertNull(new Limit().offsetLiteral());
        }

        @Test
        void testLiteralAccessorsUseTheConstructedLimitWithACustomConditionView() {
            final Limit limit = new Limit("LIMIT 0003, 9999999999") {
                @Override
                public Condition condition() {
                    return new Equal("id", 1);
                }
            };
            assertEquals("9999999999", limit.countLiteral());
            assertEquals("0003", limit.offsetLiteral());
        }

        @Test
        void testConditionReflectsExpressionValue() {
            Limit limit = Filters.limit("10 OFFSET 20");
            assertEquals("10 OFFSET 20", limit.condition().toString());
        }

        @Test
        void testOperatorType() {
            Limit limit = new Limit(10);

            assertEquals(Operator.LIMIT, limit.operator());
            assertNotEquals(Operator.WHERE, limit.operator());
        }
    }

    @Nested
    class Parameters {
        @Test
        void testParameters() {
            Limit limit = new Limit(10);

            assertNotNull(limit.parameters());
            assertTrue(limit.parameters().isEmpty());
        }

        @Test
        void testSubclassOverridingParametersIsHonouredInsideCriteria() {
            // Limit's own appendParametersTo hook appends nothing; a subclass that overrides only parameters() must
            // still be authoritative when Criteria aggregates its clauses
            final Limit custom = new Limit(5) {
                @Override
                public ImmutableList<Object> parameters() {
                    return ImmutableList.of("lim");
                }
            };

            assertEquals(List.of("lim"), custom.parameters());
            assertEquals(List.of(), new Limit(5).parameters());

            final Criteria criteria = Criteria.builder().where(Filters.eq("w", 1)).limit(custom).build();
            assertEquals(List.of(1, "lim"), criteria.parameters());
            assertEquals(List.of("lim"), Criteria.builder().limit(custom).build().parameters());
            assertEquals(List.of(1, "lim"), Filters.exists(Filters.subQuery("t", List.of("id"), criteria)).parameters());
            assertEquals(List.of(0, 1, "lim", 2),
                    Filters.and(Filters.eq("z", 0), Filters.not(Filters.exists(Filters.subQuery("t", List.of("id"), criteria))), Filters.eq("b", 2))
                            .parameters());
            assertEquals(List.of(1), Criteria.builder().where(Filters.eq("w", 1)).limit(new Limit(5)).build().parameters());
        }
    }

    @Nested
    class Rendering {
        @Test
        void testDefaultConstructor_ToStringDoesNotPretendToBeLimitZero() {
            // Regression: previously toString() on a default-constructed (Kryo) Limit returned
            // "LIMIT 0", which falsely implies a fully-formed "limit zero rows" clause despite the
            // operator being null. It should now render the "null" marker, consistent with Cell.toString.
            Limit limit = new Limit();

            assertNull(limit.operator());
            String rendered = limit.toSql(NamingPolicy.NO_CHANGE);
            assertFalse(rendered.contains("LIMIT"), "Default-constructed Limit toString must not advertise a LIMIT clause; was: " + rendered);
            assertEquals("null", rendered);

            // A properly initialised LIMIT 0 still renders correctly.
            Limit zeroRows = new Limit(0);
            assertEquals("LIMIT 0", zeroRows.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testPagination() {
            // Page 1: First 10 records
            Limit page1 = new Limit(10, 0);
            assertEquals(0, page1.offset());
            assertEquals(10, page1.count());

            // Page 2: Next 10 records
            Limit page2 = new Limit(10, 10);
            assertEquals(10, page2.offset());
            assertEquals(10, page2.count());

            // Page 3: Next 10 records
            Limit page3 = new Limit(10, 20);
            assertEquals(20, page3.offset());
            assertEquals(10, page3.count());
        }

        @Test
        void testToString_NoArgsWithCountOnly() {
            Limit limit = new Limit(15);
            String result = limit.toString();

            assertTrue(result.contains("LIMIT"));
            assertTrue(result.contains("15"));
        }

        @Test
        void testToString_NoArgsWithExpression() {
            Limit limit = new Limit("FETCH FIRST 5 ROWS ONLY");
            String result = limit.toString();

            assertEquals("FETCH FIRST 5 ROWS ONLY", result);
        }

        @Test
        void testToString_NoArgsWithOffset() {
            Limit limit = new Limit(20, 10);
            String result = limit.toString();

            assertTrue(result.contains("LIMIT"));
            assertTrue(result.contains("20"));
            assertTrue(result.contains("OFFSET"));
            assertTrue(result.contains("10"));
        }

        @Test
        void testToStringFormat() {
            Limit limit = new Limit(100);
            String result = limit.toSql(NamingPolicy.SNAKE_CASE);

            assertNotNull(result);
            assertTrue(result.contains("100"));
        }

        @Test
        void testToStringWithCountOnly() {
            Limit limit = new Limit(10);
            String result = limit.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(result.contains("LIMIT"));
            assertTrue(result.contains("10"));
            assertFalse(result.contains("OFFSET"));
        }

        @Test
        void testToStringWithDifferentNamingPolicy() {
            Limit limit = new Limit(10);
            String result1 = limit.toSql(NamingPolicy.NO_CHANGE);
            String result2 = limit.toSql(NamingPolicy.SNAKE_CASE);

            // Naming policy shouldn't affect LIMIT clause output significantly
            assertNotNull(result1);
            assertNotNull(result2);
            assertTrue(result1.contains("10"));
            assertTrue(result2.contains("10"));
        }

        @Test
        void testToStringWithExpression() {
            Limit limit = new Limit("FETCH FIRST 5 ROWS ONLY");
            String result = limit.toSql(NamingPolicy.NO_CHANGE);

            assertEquals("FETCH FIRST 5 ROWS ONLY", result);
        }

        @Test
        void testToStringWithOffsetAndCount() {
            Limit limit = new Limit(10, 20);
            String result = limit.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(result.contains("LIMIT"));
            assertTrue(result.contains("10"));
            assertTrue(result.contains("OFFSET"));
            assertTrue(result.contains("20"));
        }
    }

    @Nested
    class Equality {
        @Test
        void testDefaultConstructorNotEqualToInitializedLimitZero() {
            Limit emptyState = new Limit();
            Limit zeroRows = new Limit(0);

            assertNotEquals(emptyState, zeroRows);
            assertNotEquals(emptyState.hashCode(), zeroRows.hashCode());
        }

        @Test
        void testHashCode() {
            Limit limit1 = new Limit(10);
            Limit limit2 = new Limit(10);

            assertEquals(limit1.hashCode(), limit2.hashCode());
        }

        @Test
        void testHashCodeConsistency() {
            Limit limit = new Limit(10, 50);
            int hash1 = limit.hashCode();
            int hash2 = limit.hashCode();

            assertEquals(hash1, hash2);
        }

        @Test
        void testHashCodeReadsTheOperatorOnce() {
            final Limit limit = new Limit(10) {
                private int reads;

                @Override
                public Operator operator() {
                    return ++reads == 1 ? Operator.LIMIT : null;
                }
            };
            assertEquals(new Limit(10).hashCode(), limit.hashCode());
        }

        @Test
        void testHashCodeWithExpression() {
            Limit limit1 = new Limit("LIMIT 10");
            Limit limit2 = new Limit("LIMIT 10");

            assertEquals(limit1.hashCode(), limit2.hashCode());
        }

        @Test
        void testHashCodeWithOffset() {
            Limit limit1 = new Limit(10, 20);
            Limit limit2 = new Limit(10, 20);

            assertEquals(limit1.hashCode(), limit2.hashCode());
        }

        @Test
        void testHashCodeWithoutExpression() {
            Limit limit1 = Filters.limit(50, 20);
            Limit limit2 = Filters.limit(50, 20);
            assertEquals(limit1.hashCode(), limit2.hashCode());

            Limit limit3 = Filters.limit(50, 10);
            assertNotEquals(limit1.hashCode(), limit3.hashCode());
        }

        @Test
        void testEquals() {
            Limit limit1 = new Limit(10);
            Limit limit2 = new Limit(10);
            Limit limit3 = new Limit(20);

            assertEquals(limit1, limit2);
            assertNotEquals(limit1, limit3);
            assertEquals(limit1, limit1);
        }

        @Test
        void testEquals_SameValues() {
            Limit limit1 = new Limit(50, 100);
            Limit limit2 = new Limit(50, 100);

            assertEquals(limit1, limit2);
            assertEquals(limit1.hashCode(), limit2.hashCode());
        }

        @Test
        void testEqualsWithDifferentClass() {
            Limit limit = new Limit(10);
            OrderBy orderBy = new OrderBy("id");

            assertNotEquals(limit, orderBy);
        }

        @Test
        void testEqualsWithExpression() {
            Limit limit1 = new Limit("LIMIT 10");
            Limit limit2 = new Limit("LIMIT 10");
            Limit limit3 = new Limit("LIMIT 20");

            assertEquals(limit1, limit2);
            assertNotEquals(limit1, limit3);
        }

        @Test
        void testEqualsWithMixedExpressionAndNumeric() {
            Limit limit1 = new Limit("10");
            Limit limit2 = new Limit(10);

            // These should not be equal as one uses expression and one uses numeric
            assertNotEquals(limit1, limit2);
        }

        @Test
        void testEqualsWithNull() {
            Limit limit = new Limit(10);

            assertNotEquals(limit, null);
        }

        @Test
        void testEqualsWithOffset() {
            Limit limit1 = new Limit(5, 10);
            Limit limit2 = new Limit(5, 10);
            Limit limit3 = new Limit(5, 20);

            assertEquals(limit1, limit2);
            assertNotEquals(limit1, limit3);
        }

        @Test
        void testEqualsWithoutExpression() {
            Limit limit1 = Filters.limit(50, 20);
            Limit limit2 = Filters.limit(50, 20);
            Limit limit3 = Filters.limit(60, 20);
            Limit limit4 = Filters.limit(50, 30);

            assertTrue(limit1.equals(limit2));
            assertFalse(limit1.equals(limit3));
            assertFalse(limit1.equals(limit4));
        }

        @Test
        void testEqualsWithSameObject() {
            Limit limit = Filters.limit(10);
            assertTrue(limit.equals(limit));
        }

        @Test
        void testNumericConstructorInstancesEqualAndRenderIdentically() {
            // Regression: the numeric constructors must not intern their derived "count OFFSET offset"
            // expression through SqlExpression.of(...) — that cache is unbounded, so every distinct
            // (count, offset) pair from dynamic pagination would be retained forever. Fresh instances
            // must still compare equal and render identically without any shared interned instance.
            Limit limit1 = new Limit(10, 20);
            Limit limit2 = new Limit(10, 20);

            assertEquals(limit1, limit2);
            assertEquals(limit1.hashCode(), limit2.hashCode());
            assertEquals("LIMIT 10 OFFSET 20", limit1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(limit1.toSql(NamingPolicy.NO_CHANGE), limit2.toSql(NamingPolicy.NO_CHANGE));

            // Wrapped conditions are structurally equal but deliberately not the same interned object.
            assertEquals(limit1.condition(), limit2.condition());
            assertNotSame(limit1.condition(), limit2.condition());
        }
    }

    @Nested
    class Normalization {
        @Test
        void testConstructorWithExpression_CaseInsensitiveUpcasesKeywords() {
            Limit limit = new Limit("limit 10 offset 20");
            assertEquals("LIMIT 10 OFFSET 20", limit.expression());
            assertEquals(10, limit.count());
            assertEquals(20, limit.offset());

            Limit fetch = new Limit("offset 5 rows fetch next 20 rows only");
            assertEquals("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY", fetch.expression());
            assertEquals(20, fetch.count());
            assertEquals(5, fetch.offset());
        }

        @Test
        void testConstructorWithExpression_CollapsesWhitespace() {
            // Leading/trailing trimmed; internal runs collapsed to a single space.
            assertEquals("LIMIT 10 OFFSET 20", new Limit("   10    OFFSET    20   ").expression());
            assertEquals("FETCH FIRST 5 ROWS ONLY", new Limit("FETCH   FIRST  5   ROWS   ONLY").expression());
        }

        // The MySQL comma form kept the caller's spacing, so "LIMIT 10,5" and "LIMIT 10, 5" rendered and compared differently.
        @Test
        void testConstructorWithExpression_CanonicalizesMySqlCommaSpacing() {
            assertEquals("LIMIT 10, 5", new Limit("10 ,5").expression());
            assertEquals("LIMIT 10, 5", new Limit("LIMIT 10 , 5").toString());
            assertEquals("LIMIT 10, 5", new Limit("limit   10,5").toSql(NamingPolicy.NO_CHANGE));

            final Limit compact = new Limit("LIMIT 10,5");
            final Limit spaced = new Limit("LIMIT 10, 5");
            assertEquals(spaced, compact);
            assertEquals(spaced.hashCode(), compact.hashCode());
            assertEquals(5, compact.count());
            assertEquals(10, compact.offset());

            // Unresolved (int-overflowing) slots are spelled the same way.
            assertEquals("LIMIT 5, 99999999999", new Limit("LIMIT 5 ,99999999999").expression());
        }

        @Test
        void testConstructorWithExpressionTrims() {
            String expr = "  10 OFFSET 20  ";
            Limit limit = Filters.limit(expr);
            assertEquals(SK.LIMIT + SK.SPACE + "10 OFFSET 20", limit.expression());
        }

        @Test
        void testNonWhitespaceControlCharsAndNonAsciiDigitsAreRejected() {
            for (final String bad : java.util.List.of("\u0000LIMIT 10", "LIMIT 10\u0000", "\u0007LIMIT 10", "LIMIT 10\u001B", "\u0661\u0660")) {
                assertThrows(IllegalArgumentException.class, () -> new Limit(bad), bad);
            }
        }

        @Test
        void testControlCharacterBoundariesAndNbspAreRejected() {
            // '\u0008' (just below '\t'), '\u000E' (just above '\r'), '\u001F' (just below ' '), and '\u00A0' (NBSP).
            for (final char ch : new char[] { '\u0008', '\u000E', '\u001F', '\u00A0' }) {
                final String label = String.format("U+%04X", (int) ch);

                for (final String bad : List.of(ch + "LIMIT 10", "LIMIT 10" + ch, ch + "10", "10" + ch, "LIMIT" + ch + "10", "LIMIT 10 OFFSET" + ch + "5")) {
                    final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Limit(bad), label + ": " + bad);
                    assertTrue(ex.getMessage().startsWith("Invalid LIMIT expression."), ex.getMessage());
                }
            }
        }

        @ParameterizedTest(name = "[{index}] SQL {0}")
        @ValueSource(strings = { "LIMIT \u0661\u0660", "LIMIT 10 OFFSET \u0661\u0660", "\u0661\u0660 OFFSET 5", "10 OFFSET \u0665", "LIMIT \u0661, 5",
                "LIMIT 5, \u0661", "\u0661, 5", "5, \u0661", "OFFSET \u0665 ROWS FETCH NEXT 10 ROWS ONLY", "OFFSET 5 ROWS FETCH NEXT \u0661\u0660 ROWS ONLY",
                "FETCH FIRST \u0661 ROW ONLY", "LIMIT \uFF11\uFF10" })
        void testNonAsciiDigitsInMultiTokenFormsAreRejected(final String bad) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Limit(bad), bad);
            assertTrue(ex.getMessage().startsWith("Invalid LIMIT expression."), ex.getMessage());
        }

        @Test
        void testKeywordNormalizationPreservesBoundaryWhitespace() throws Exception {
            final var normalize = Limit.class.getDeclaredMethod("collapseAndUpperCaseKeywords", String.class);
            normalize.setAccessible(true);
            assertEquals("", normalize.invoke(null, ""));
            assertEquals(" ", normalize.invoke(null, "\t\n"));
            assertEquals(" LIMIT 10 OFFSET :page ", normalize.invoke(null, "\tlimit\n 10 offset\t:page \r\n"));
            final var parse = Limit.class.getDeclaredMethod("toInt", String.class);
            parse.setAccessible(true);
            assertNull(parse.invoke(null, ":page"));
            assertNull(parse.invoke(null, ""));
        }

        @Test
        void testKeywordNormalizationLengthBoundariesAndFormFeedWhitespace() throws Exception {
            final Limit resolved = new Limit("offset\f10\trows\nfetch\fnext 5 row only");
            assertTrue(resolved.isResolved());
            assertEquals(5, resolved.count());
            assertEquals(10, resolved.offset());

            // Tokens of length 2 ("by"), 3 ("row"), 6 ("offset"), and 7 ("percent") exercise the 3..6 keyword-length guard.
            final var normalize = Limit.class.getDeclaredMethod("collapseAndUpperCaseKeywords", String.class);
            normalize.setAccessible(true);
            assertEquals("FETCH FIRST :n ROW ONLY by percent", normalize.invoke(null, "fetch\ffirst :n row\tonly by percent"));
        }

        @Test
        void testKeywordsAreNotRecognizedThroughUnicodeCaseFolding() throws Exception {
            // Regression: only the first token character was required to be ASCII, so U+0131 (dotless i, upper-cases to 'I')
            // still turned "l\u0131m\u0131t" into LIMIT, while the U+FB01 ligature in "\uFB01rst" ("FI") was rejected.
            // Whole tokens must now be ASCII before keyword up-casing, consistent across both shapes.
            final var normalize = Limit.class.getDeclaredMethod("collapseAndUpperCaseKeywords", String.class);
            normalize.setAccessible(true);
            assertEquals("l\u0131m\u0131t 10", normalize.invoke(null, "l\u0131m\u0131t 10"));
            assertEquals("FETCH \uFB01rst 10 ROWS ONLY", normalize.invoke(null, "fetch \uFB01rst 10 rows only"));
            assertEquals("LIMIT 10 OFFSET 5", normalize.invoke(null, "limit 10 offset 5"));

            assertThrows(IllegalArgumentException.class, () -> new Limit("l\u0131m\u0131t 10"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("fetch \uFB01rst 10 rows only"));
            assertThrows(IllegalArgumentException.class, () -> new Limit("\u017Fkip 10"));

            final Limit ascii = new Limit("limit 10");
            assertTrue(ascii.isResolved());
            assertEquals(10, ascii.count());
        }

        @Test
        void testLeadingAndTrailingAsciiWhitespaceCharactersAreTrimmed() {
            for (final char ws : new char[] { '\u000B', '\f', '\t', '\r', '\n' }) {
                final String label = String.format("U+%04X", (int) ws);

                final Limit leading = new Limit(ws + "10");
                assertEquals("LIMIT 10", leading.expression(), label);
                assertEquals(10, leading.count(), label);
                assertEquals(0, leading.offset(), label);
                assertTrue(leading.isResolved(), label);

                final Limit trailing = new Limit("10" + ws);
                assertEquals("LIMIT 10", trailing.expression(), label);
                assertEquals(10, trailing.count(), label);
                assertTrue(trailing.isResolved(), label);

                final Limit wrappedLimit = new Limit(ws + "limit" + ws + "10" + ws + "offset" + ws + "20" + ws);
                assertEquals("LIMIT 10 OFFSET 20", wrappedLimit.expression(), label);
                assertEquals(10, wrappedLimit.count(), label);
                assertEquals(20, wrappedLimit.offset(), label);
                assertTrue(wrappedLimit.isResolved(), label);

                final Limit wrappedFetch = new Limit(ws + "fetch" + ws + "first" + ws + "5" + ws + "rows" + ws + "only" + ws);
                assertEquals("FETCH FIRST 5 ROWS ONLY", wrappedFetch.expression(), label);
                assertEquals(5, wrappedFetch.count(), label);
                assertEquals(0, wrappedFetch.offset(), label);
                assertTrue(wrappedFetch.isResolved(), label);
            }
        }

        @Test
        void testWhitespaceOnlyAndUnicodeSpaceOnlyExpressionsThrow() {
            // ASCII whitespace-only strings trigger the blank-expression error.
            for (final String asciiBlank : List.of("", " ", "   ", "\t", "\n", "\r", "\f", "\u000B", " \t\n\r\f\u000B ")) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Limit(asciiBlank));
                assertEquals("Limit expression must not be null, empty, or blank", ex.getMessage());
            }

            // Unicode space-only strings are not ASCII \s whitespace and are rejected as invalid LIMIT expressions.
            for (final String unicodeSpace : List.of("\u00A0", "\u2003", "\u3000", " \u00A0\t ")) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Limit(unicodeSpace));
                assertTrue(ex.getMessage().startsWith("Invalid LIMIT expression."), ex.getMessage());
            }
        }
    }
}
