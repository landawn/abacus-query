package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SortDirection;
import com.landawn.abacus.util.NamingPolicy;

class ConditionBoundaryTest {
    @Test
    void testJoinConnectorsExposedByEscapedQuotesAndHashComments() {
        // With backslash escapes the second quote is data and the third closes the string.
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t 'a\\'b' --x ON x = y"));
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t # (\n --x USING (id)"));
    }

    @Test
    void testNestedOperandsWithDifferentLengthsAreUnequal() {
        final Equal id = new Equal("id", 1);
        assertNotEquals(new And(new Or(id)), new And(new Or(id, new Equal("id", 2))));
        final Equal data = new Equal("data", new Object[] { 1 });
        assertNotEquals(data, new Equal("data", new Object[] { 1, 2 }));
        assertNotEquals(data, new Equal("data", 1));
        assertNotEquals(new Equal("data", new Object[] { new Object[] { 1 } }), data);
    }

    @Test
    void testRawBindingsRejectColumnReferencesByIndex() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new SubQuery("SELECT ?, ?", List.of(1, NamedProperty.of("firstName"))));
        assertTrue(failure.getMessage().contains("parameters[1]"), failure.getMessage());
    }

    @Test
    void testSnapshotCapturesCustomCellAndItsCurrentChild() {
        final Cell source = new Cell(Operator.NOT, Filters.eq("userId", 7)) {
            @Override
            public String toSql(final NamingPolicy policy) {
                throw new AssertionError("A snapshot must render the captured operator and operand");
            }
        };
        final Condition snapshot = AbstractCondition.snapshotPredicate(source, "WHERE", null);
        assertEquals(Operator.NOT, snapshot.operator());
        assertEquals("NOT user_id = 7", snapshot.toSql(SNAKE_CASE));
        assertEquals(List.of(7), snapshot.parameters());
    }

    @Test
    void testUsingDistinguishesDollarQuoteOpenersFromDollarNames() {
        assertEquals("USING ($, $tag_name, $tag@name)", new Using("$", "$tag_name", "$tag@name").toString());
        assertThrows(IllegalArgumentException.class, () -> new Using("$tag$name", "id"));
        // A hyphen is an operator, never part of an unquoted name.
        assertThrows(IllegalArgumentException.class, () -> new Using("$tag-name"));
    }

    @Test
    void usingChecksEachColumnBeforeRendering() {
        final String nested = "/* outer /* inner */ */";
        assertThrows(IllegalArgumentException.class, () -> Filters.using(nested));
        assertThrows(IllegalArgumentException.class, () -> new Using("id", nested));
        assertThrows(IllegalArgumentException.class, () -> new Using(List.of("id " + nested)));
        assertThrows(IllegalArgumentException.class, () -> new Using("## note"));
        assertEquals("USING (##stage)", new Using("##stage").toString());
        assertThrows(IllegalArgumentException.class, () -> new Using("\"a\\\"", "id -- comment"));
        for (final String name : List.of("[cost/*]", "\"--\"", "`#`", "\"a\"\"/*\"")) {
            assertEquals("USING (" + name + ")", new Using(name).toString());
        }
    }

    @Test
    void retainedCommentsCannotSplitAProjectionOrIntroduceAClause() {
        for (final String content : List.of("AS fake", "--")) {
            final String comment = "/* outer /* inner */ " + content + " */";
            final String column = "firstName " + comment + " AS realAlias";
            // In a flat-comment reading the dash comment needs a line end before AS.
            final String separator = content.equals("--") ? "\n " : " ";
            assertEquals("SELECT first_name " + comment + separator + "AS realAlias FROM t", new SubQuery("t", column, null).toSql(SNAKE_CASE));
        }
        final String join = "orders o /* outer /* inner */ -- */ ON o.id = u.id";
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin(join));
        assertThrows(IllegalArgumentException.class, () -> new Join(join, new On("o.id", "u.id")));
        assertFalse(AbstractCondition.isClause(Filters.expr("/* a /* b */ WHERE x = 1 */ y = 1")));
        assertTrue(AbstractCondition.isClause(Filters.expr("/* a /* b */ */ WHERE x = 1")));
        assertTrue(AbstractCondition.isClause(Filters.expr("ORDER /* a /* b */ c */ BY id")));
        assertFalse(AbstractCondition.isOnOrUsing(Filters.expr("/* a /* b */ ON x = 1 */ y = 1")));
        assertTrue(AbstractCondition.isOnOrUsing(Filters.expr("/* a /* b */ */ USING (id)")));
        assertTrue(AbstractCondition.containsNonPredicateComponent(Filters.expr("/* a /* b */ x */")));
    }

    @Test
    void projectionCommasInsideJoinedMarkersAreNotSeparators() {
        for (final String item : List.of("t.#{col, jdbcType=VARCHAR}", "#{a, jdbcType=VARCHAR}#{b, jdbcType=INTEGER}")) {
            final SubQuery query = new SubQuery("t", List.of(item), null);
            assertEquals(List.of(item), query.selectPropNames());
            assertEquals("SELECT " + item + " FROM t", query.toSql(SNAKE_CASE));
            assertEquals(List.of(item, "id"), new SubQuery("t", List.of(item + ", id"), null).selectPropNames());
        }
        assertEquals(List.of("'#{literal'", "id"), new SubQuery("t", List.of("'#{literal', id"), null).selectPropNames());
        assertEquals(List.of("'#{literal}'", "#{id, jdbcType=INTEGER}"),
                new SubQuery("t", List.of("'#{literal}', #{id, jdbcType=INTEGER}"), null).selectPropNames());
    }

    @Test
    void nestedCommentsAndBracedSuffixesPreserveTokenBoundaries() {
        final String comment = "/* a /* b */ c */";
        for (final String literal : List.of("$$x  y$$", "'x'\n'y'", "'C:\\'")) {
            assertEquals(comment + " first_name = " + literal, SqlExpression.of(comment + " firstName = " + literal).toSql(SNAKE_CASE));
        }
        assertEquals("first_name " + comment, SqlExpression.of("firstName " + comment + " -- note").toSql(SNAKE_CASE));
        assertEquals("first_name", SqlExpression.of("firstName /* ordinary */").toSql(SNAKE_CASE));
        assertEquals("a$E'x\\' || 'myCol' AND firstName = 1", SqlExpression.of("a$E'x\\' || 'myCol' AND firstName = 1").toSql(SNAKE_CASE));
        assertEquals("${schema}.${table}.first_name", SqlExpression.of("${schema}.${table}.firstName").toSql(SNAKE_CASE));
        assertEquals("${table}.first_name:: myType", SqlExpression.of("${table}.firstName:: myType").toSql(SNAKE_CASE));
        assertEquals("${table}.first_name::mySchema . myType", SqlExpression.of("${table}.firstName::mySchema . myType").toSql(SNAKE_CASE));
        assertEquals("#{val}:: myType", SqlExpression.of("#{val}:: myType").toSql(SNAKE_CASE));
    }

    @Test
    void usingAndJoinKeepTheirColumnAndConnectorBoundaries() {
        for (final String name : List.of("E'a\\'' -- x '", "q'!a'b!' -- x '", "arr[']'] -- x '", "\"a\\\"\" -- x \"", "'a\\'' -- x '", "$$a'$$ -- x '",
                "id ##note", "##\0", "##\u200bnote")) {
            assertThrows(IllegalArgumentException.class, () -> new Using(name, "id"), name);
        }
        for (final String table : List.of("#temp t", "orders o, #temp t")) {
            final String entity = table + " /* outer /* inner */ -- */ ";
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity + "ON t.id = u.id"));
            assertThrows(IllegalArgumentException.class, () -> new Join(entity + "USING (id)", new On("t.id", "u.id")));
        }
    }

    @Test
    void markerContentsAndTypeNamesAreNotColumnNames() {
        for (final String name : List.of("t.`#{a`", "t.[#{a]", "\"T\".`#{a`", "\"T\".[#{a]")) {
            assertEquals(name + ", first_name = #{b}", SqlExpression.of(name + ", firstName = #{b}").toSql(SNAKE_CASE));
        }
        for (final String prefix : List.of("${schema}.${table}.arr", "#{a}#{b}")) {
            assertEquals(prefix + "[first_idx][second_idx]", SqlExpression.of(prefix + "[firstIdx][secondIdx]").toSql(SNAKE_CASE));
        }
        for (final String expr : List.of("CAST(x AS ${schema}.myType)", "CAST(x AS ${a}.${b}.myType)", "x :: ${schema}.myType",
                "x collate ${schema}.myCollation")) {
            assertEquals(expr, SqlExpression.of(expr).toSql(SNAKE_CASE));
        }
        assertEquals("#{a}#{b::c} . first_name", SqlExpression.of("#{a}#{b::c} . firstName").toSql(SNAKE_CASE));
        assertEquals("#{items}[sort_idx]:: myType", SqlExpression.of("#{items}[sortIdx]:: myType").toSql(SNAKE_CASE));
    }

    @Test
    void erasedSortKeysCannotLeaveDirectionsBehind() {
        assertEquals("ORDER BY COALESCE(col_name, '#none'), desc", new OrderBy("COALESCE(colName, '#none')", "desc").toSql(SNAKE_CASE));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(Filters.expr("#tmp ## x\n NULLS /* a /* b */ c */ LAST")).toString());
        for (final String key : List.of("#tmp ## x", "#temp.id")) {
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(key, SortDirection.DESC).toString());
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of("a", key), SortDirection.ASC).toString());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("a", SortDirection.ASC, key, SortDirection.DESC).build().toString());
        }
    }

    @Test
    void connectorsInsideAnExistsSubqueryStayInTheirOwnScope() {
        final SubQuery custom = new SubQuery("t", "id", null) {
            @Override
            public Operator operator() {
                return Operator.ON;
            }
        };
        for (final Condition exists : List.of(new Exists(custom), new NotExists(custom))) {
            assertFalse(AbstractCondition.containsNonPredicateComponent(exists));
            assertFalse(AbstractCondition.containsNonPredicateComponent(new And(exists)));
            assertFalse(AbstractCondition.containsNonPredicateComponent(new Not(exists)));
        }
    }

    @Test
    void partiallyInitializedNotFallsBackToCellSemantics() throws ReflectiveOperationException {
        // Simulate incomplete deserialization without relaxing the public constructor checks.
        final Field operator = AbstractCondition.class.getDeclaredField("operator");
        operator.setAccessible(true);
        final Not inner = new Not(Filters.eq("a", 1));
        final Not a = new Not(inner);
        final Not b = new Not(inner);
        operator.set(a, null);
        operator.set(b, null);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals("null (NOT (a = 1))", a.toSql(SNAKE_CASE));

        final Not outer = new Not(inner);
        final And junction = new And(inner, Filters.eq("b", 2));
        final Field operand = ComposableCell.class.getDeclaredField("condition");
        operand.setAccessible(true);
        operand.set(inner, null);
        assertEquals("NOT (NOT ())", outer.toSql(SNAKE_CASE));
        assertTrue(junction.toSql(SNAKE_CASE).contains("NOT ()"));
    }

    @Test
    void usingRejectsAmbiguousEscapesAndBracketCommentExposures() {
        for (final String ambiguous : List.of("\"a\\\"", "'a\\'", "`a\\`", "[a]]--b]", "[a]]/*b*/]", "[a]]#b]", "[a]]//b]", "\0\"a--b\"\0",
                "\u0001\"a--b\"\u0001", "\u007F\"a--b\"\u007F", "\0##stage", "\u0001##stage\u007F", "\u000B\"a--b\"", "\u001C\"a--b\"", "\0id\0",
                "\u0001\"id\"\u0001", "\u007F[id]\u007F", "id\u000B", "\u001Cid", "\u0085id")) {
            assertThrows(IllegalArgumentException.class, () -> new Using(ambiguous, "id"), ambiguous);
        }
        assertEquals("USING (\"a\\\\\", id)", new Using("\"a\\\\\"", "id").toString());
        assertEquals("USING ([account]]id], id)", new Using("[account]]id]", "id").toString());
        assertEquals("USING ( id )", new Using("\u00A0id\u00A0").toString());
        final Using paddedQuoted = new Using("\u00A0\"a--b\"\u00A0");
        assertEquals(List.of("\u00A0\"a--b\"\u00A0"), paddedQuoted.columnNames());
        assertEquals("USING ( \"a--b\" )", paddedQuoted.toString());
        final Using paddedGlobal = new Using("\u00A0##stage\u00A0");
        assertEquals(List.of("\u00A0##stage\u00A0"), paddedGlobal.columnNames());
        assertEquals("USING ( ##stage )", paddedGlobal.toString());

        // Many escaped brackets after an earlier comment opener must validate in linear time.
        final String manyEscapedBrackets = "[--" + "]]".repeat(32000) + "]";
        assertTimeout(Duration.ofSeconds(1), () -> assertEquals(List.of(manyEscapedBrackets), new Using(manyEscapedBrackets).columnNames()));
    }
}
