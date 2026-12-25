package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.NamingPolicy;

/** Projection boundaries, custom clause types and positional bindings in raw and structured subqueries. */
class SubQueryFragmentTest {

    @ParameterizedTest(name = "[{index}] quoted {0}")
    @ValueSource(strings = { "\"last,name\"", "'last,name'", "[last,name]", "`last,name`" })
    void testProjectionPreservesCommasInQuotedNamesBeforeBindings(final String quoted) {
        final String marker = "#{value, jdbcType=VARCHAR}";
        final String projection = quoted + ", " + marker;
        final SubQuery query = new SubQuery("users", projection, null);
        assertEquals(List.of(quoted, marker), query.selectPropNames());
        assertEquals(2, AbstractCondition.scanProjectionItems(projection, null));
        assertEquals("SELECT " + projection + " FROM users", query.toString());
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", query));
    }

    @ParameterizedTest(name = "[{index}] content {0}")
    @ValueSource(strings = { "AS fake", "--" })
    void testProjectionRetainsNestedCommentsBeforeTheRealAlias(final String content) {
        final String comment = "/* outer /* inner */ " + content + " */";
        final String column = "firstName " + comment + " AS realAlias";
        // In a flat-comment reading the dash comment needs a line end before AS.
        final String separator = content.equals("--") ? "\n " : " ";
        assertEquals("SELECT first_name " + comment + separator + "AS realAlias FROM t", new SubQuery("t", column, null).toSql(SNAKE_CASE));
    }

    @ParameterizedTest(name = "EXCLUDE followed by {0}")
    @ValueSource(strings = { "_private", "\"hidden\"", "[hidden]", "`hidden`" })
    void testProjectionWildcardExclusionsHaveUnknownWidth(final String column) {
        final SubQuery allButOne = new SubQuery("users", "TOP 10 * EXCLUDE " + column, null);
        final InSubQuery comparison = new InSubQuery(List.of("id", "name"), allButOne);
        assertSame(allButOne, comparison.subQuery());
        assertEquals("(id, name) IN (SELECT TOP 10 * EXCLUDE " + column + " FROM users)", comparison.toString());
    }

    @Test
    void testProjectionCommasInsideSlashCommentsStayOnTheSameLine() {
        final String projection = "firstName // source, omitted";
        final SubQuery query = new SubQuery("users", projection, null);
        assertEquals(List.of(projection), query.selectPropNames());
        assertEquals("SELECT firstName // source, omitted\n FROM users", query.toString());
        assertEquals("id = (SELECT first_name // source, omitted\n FROM users)", new Equal("id", query).toSql(NamingPolicy.SNAKE_CASE));

        final SubQuery multiline = new SubQuery("users", projection + "\n, lastName", null);
        assertEquals("SELECT firstName // source, omitted\n, lastName FROM users", multiline.toString());
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "'//, text'", "[a//,b]", "id /* //, text */", "id -- //, text" })
    void testProjectionSeparatesItemsAfterQuotedSlashCommentTokens(final String item) {
        final SubQuery unambiguous = new SubQuery("users", item + "\n, name", null);
        assertEquals(List.of(item, "name"), unambiguous.selectPropNames());
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", unambiguous));
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "t.#{col, jdbcType=VARCHAR}", "#{a, jdbcType=VARCHAR}#{b, jdbcType=INTEGER}" })
    void testProjectionRetainsCommasInsideAdjacentBindings(final String item) {
        final SubQuery query = new SubQuery("t", List.of(item), null);
        assertEquals(List.of(item), query.selectPropNames());
        assertEquals("SELECT " + item + " FROM t", query.toSql(SNAKE_CASE));
        assertEquals(List.of(item, "id"), new SubQuery("t", List.of(item + ", id"), null).selectPropNames());
    }

    @Test
    void testProjectionSeparatesQuotedMarkerTextFromBindings() {
        assertEquals(List.of("'#{literal'", "id"), new SubQuery("t", List.of("'#{literal', id"), null).selectPropNames());
        assertEquals(List.of("'#{literal}'", "#{id, jdbcType=INTEGER}"),
                new SubQuery("t", List.of("'#{literal}', #{id, jdbcType=INTEGER}"), null).selectPropNames());
    }

    @ParameterizedTest(name = "Subscript with {0}")
    @ValueSource(strings = { "'AS value'", "\"AS value\"", "`AS value`", "$$AS value$$", "1 - 2", "2 / 1", ":_position", "?" })
    void testSubscriptAliasDoesNotChangeProjectionBoundary(final String index) {
        final String projection = "myArray[" + index + "] AS userAlias";
        final SubQuery query = new SubQuery("userLog", projection, null);
        assertEquals("SELECT my_array[" + index + "] AS userAlias FROM user_log", query.toSql(SNAKE_CASE));
    }

    @Test
    void testUnterminatedQuotedSubscriptKeepsAliasTextInsideTheExpression() {
        final SubQuery query = new SubQuery("t", "myArray['broken AS aliasName]", null);
        assertEquals("SELECT my_array['broken AS aliasName] FROM t", query.toSql(SNAKE_CASE));
    }

    @Test
    void testRawBindingsRejectColumnReferencesByIndex() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new SubQuery("SELECT ?, ?", List.of(1, NamedProperty.of("firstName"))));
        assertTrue(failure.getMessage().contains("parameters[1]"), failure.getMessage());
    }

    @Test
    void testRawBindingsStaySeparateFromNeighboringOperators() {
        final SubQuery products = new SubQuery("SELECT ?*?, ? FROM products", List.of(SqlExpression.of("price/"), 3, 5));
        assertEquals("SELECT price/ *?, ? FROM products", products.rawSql());
        assertEquals(List.of(3, 5), products.parameters());

        for (final String quote : List.of("'", "\"", "`")) {
            final String literal = quote + "a" + quote;
            final SubQuery adjacent = new SubQuery("SELECT ?" + literal + ", ?", List.of(SqlExpression.of(literal), 7));
            assertEquals("SELECT " + literal + " " + literal + ", ?", adjacent.rawSql());
            assertEquals(List.of(7), adjacent.parameters());
        }
    }

    @ParameterizedTest(name = "[{index}] line ending")
    @ValueSource(strings = { "\n", "\r", "\r\n" })
    void testRawQuestionMarksInsideHashCommentsAreAmbiguousAcrossLineEndings(final String eol) {
        final String sql = "SELECT /* outer /* nested */ tail */ 1 # ignored ?" + eol + "FROM logs WHERE id = ?";
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, List.of(42)));
        assertTrue(failure.getMessage().contains("Ambiguous '#'"), failure::getMessage);
    }

    @Test
    void testClauseRevalidatesCurrentOperandAndOperator() {
        final Clause offset = new Clause(Operator.OFFSET, SqlExpression.of("10 ROWS")) {
        };
        final SubQuery query = new SubQuery("records", "recordId", offset);
        assertSame(offset, query.condition());
        assertEquals("SELECT record_id FROM records OFFSET 10 ROWS", query.toSql(SNAKE_CASE));
        assertEquals(List.of(), query.parameters());

        final Clause changed = new Clause(Operator.OFFSET, SqlExpression.of("10 ROWS")) {
            @Override
            public Condition condition() {
                return new Limit(5);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> new SubQuery("records", "id", changed));
        assertThrows(IllegalArgumentException.class, () -> offset.validateCurrentOperand(null, offset.condition()));
        assertThrows(IllegalArgumentException.class, () -> offset.validateCurrentOperand(Operator.OFFSET, null));

        final Where disguised = new Where(new Equal("id", 3)) {
            @Override
            public Operator operator() {
                return Operator.OFFSET;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> new SubQuery("records", "id", disguised));
    }

    @Test
    void testFilterChecksConnectorAndQuantifierTypesBeforeReportedOperator() {
        final On on = new On("t.id", "u.id") {
            @Override
            public Operator operator() {
                return Operator.EQUAL;
            }
        };
        final Using using = new Using("id") {
            @Override
            public Operator operator() {
                return Operator.EMPTY;
            }
        };
        final All all = new All(new SubQuery("SELECT id FROM users")) {
            @Override
            public Operator operator() {
                return Operator.ANY;
            }
        };
        final Some some = new Some(new SubQuery("SELECT id FROM users")) {
            @Override
            public Operator operator() {
                return Operator.EQUAL;
            }
        };
        for (final Condition filter : List.of(on, using, all, some)) {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", "id", filter));
        }
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", all));
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", some));
    }
}
