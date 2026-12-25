package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

/** Join targets and ON and USING operands keep connector boundaries across quoting and comment rules. */
class JoinFragmentTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("exposedConnectors")
    void testJoinRejectsConnectorVisibleInAnyDialect(final String reading, final String target) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new CrossJoin(target));
        assertTrue(failure.getMessage().contains("top-level ON or USING connector"), failure::getMessage);
    }

    @Test
    void testJoinConnectorsExposedByEscapedQuotesAndHashComments() {
        // With backslash escapes the second quote is data and the third closes the string.
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t 'a\\'b' --x ON x = y"));
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t # (\n --x USING (id)"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nestedOrQuotedConnectors")
    void testJoinRetainsQuotedOrNestedConnectors(final String reading, final String target) {
        final Join join = new Join(target, new On("a.id", "b.id"));
        assertEquals(List.of(target), join.joinEntities());
        assertEquals(List.of(), join.parameters());
    }

    @Test
    void testSingleJoinAndUsingKeepValidatedText() {
        final Using using = new Using(" userId ", "[?]]xY]");
        assertEquals("USING (userId, [?]]xY])", using.toSql(null));
        assertEquals("JOIN connections$log USING (userId, [?]]xY])", new Join("connections$log", using).toString());
        assertThrows(IllegalArgumentException.class, () -> new Join("connections$log ON x = y", using));
        assertEquals("JOIN t -- tail\n ON a = 1", new Join("t -- tail", new Equal("a", 1)).toString());
    }

    @Test
    void testJoinRejectsConnectorsAfterNestedComments() {
        final String join = "orders o /* outer /* inner */ -- */ ON o.id = u.id";
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin(join));
        assertThrows(IllegalArgumentException.class, () -> new Join(join, new On("o.id", "u.id")));
    }

    @ParameterizedTest(name = "[{index}] table {0}")
    @ValueSource(strings = { "#temp t", "orders o, #temp t" })
    void testJoinRejectsConnectorsAfterTemporaryTablesAndNestedComments(final String table) {
        final String entity = table + " /* outer /* inner */ -- */ ";
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity + "ON t.id = u.id"));
        assertThrows(IllegalArgumentException.class, () -> new Join(entity + "USING (id)", new On("t.id", "u.id")));
    }

    @Test
    void testOnComparesDecimalExpressionsAndQualifiedNames() {
        // A decimal point at either edge, or an omitted schema, requires general scalar-expression handling.
        assertEquals("ON .5 = 1.", new On(".5", "1.").toString());
        final String name = "c".repeat(64);
        assertEquals("ON db..orders.key = " + name, new On("db..orders.key", name).toString());
        final Map<String, String> keys = new LinkedHashMap<>();
        keys.put("a.tenant", "b.tenant");
        keys.put("a.region", "b.region");
        keys.put("a.id", "b.id");
        final On on = new On(keys);
        assertEquals("ON ((a.tenant = b.tenant) AND (a.region = b.region) AND (a.id = b.id))", on.toString());
        assertEquals(List.of(), on.parameters());
    }

    @Test
    void testOnRejectsMissingColumnsAndBareConnectors() {
        assertThrows(IllegalArgumentException.class, () -> new On(null, "b.id"));
        assertThrows(IllegalArgumentException.class, () -> new On("a.id", null));
        assertThrows(IllegalArgumentException.class, () -> new On("ON", "b.id"));
        assertThrows(IllegalArgumentException.class, () -> new On("a.id", "WHERE"));
    }

    @Test
    void testUsingDistinguishesDollarTagsFromIdentifierCharacters() {
        for (final String name : List.of("$A$foo$A$", "$_x$foo$_x$", "$é$foo$é$", "$1", "##", "#")) {
            assertThrows(IllegalArgumentException.class, () -> new Using(name), name);
        }
        final Using using = new Using("col$1", "$", "$_name", "$name");
        assertEquals(List.of("col$1", "$", "$_name", "$name"), using.columnNames());
        assertEquals(using.columnNames(), new Using(using.columnNames()).columnNames());
        assertEquals("USING (col$1, $, $_name, $name)", using.toString());
    }

    @Test
    void testUsingDistinguishesDollarQuoteOpenersFromDollarNames() {
        assertEquals("USING ($, $tag_name, $tag@name)", new Using("$", "$tag_name", "$tag@name").toString());
        assertThrows(IllegalArgumentException.class, () -> new Using("$tag$name", "id"));
        // A hyphen is an operator, never part of an unquoted name.
        assertThrows(IllegalArgumentException.class, () -> new Using("$tag-name"));
    }

    @Test
    void testUsingChecksEachColumnBeforeRendering() {
        final String nested = "/* outer /* inner */ */";
        assertThrows(IllegalArgumentException.class, () -> Filters.using(nested));
        assertThrows(IllegalArgumentException.class, () -> new Using("id", nested));
        assertThrows(IllegalArgumentException.class, () -> new Using(List.of("id " + nested)));
        assertThrows(IllegalArgumentException.class, () -> new Using("## note"));
        assertEquals("USING (##stage)", new Using("##stage").toString());
        assertThrows(IllegalArgumentException.class, () -> new Using("\"a\\\"", "id -- comment"));
    }

    @ParameterizedTest(name = "[{index}] name {0}")
    @ValueSource(strings = { "[cost/*]", "\"--\"", "`#`", "\"a\"\"/*\"" })
    void testUsingKeepsCommentOpenersInsideDelimitedNames(final String name) {
        assertEquals("USING (" + name + ")", new Using(name).toString());
    }

    @Test
    void testUsingPreservesDelimitedNamesAndTrimsOnlyOuterWhitespace() {
        final Using using = new Using("\t \r\n\f\u00a0accountId\u2002\t ", "\"path\\\\\"", "[item--code]");
        assertEquals(List.of("accountId", "\"path\\\\\"", "[item--code]"), using.columnNames());
        assertEquals("USING (account_id, \"path\\\\\", [item--code])", using.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("USING (accountId, \"path\\\\\", [item--code])", using.toSql(null));
        for (final String text : List.of("a\tb", "a\rb", "a\nb", "a\fb", "[a--b]c")) {
            assertThrows(IllegalArgumentException.class, () -> new Using(text), text);
        }
    }

    @Test
    void testUsingRejectsColumnsWithAmbiguousCommentBoundaries() {
        for (final String name : List.of("E'a\\'' -- x '", "q'!a'b!' -- x '", "arr[']'] -- x '", "\"a\\\"\" -- x \"", "'a\\'' -- x '", "$$a'$$ -- x '",
                "id ##note", "##\0", "##\u200bnote")) {
            assertThrows(IllegalArgumentException.class, () -> new Using(name, "id"), name);
        }
    }

    @Test
    void testUsingRejectsAmbiguousEscapesAndExposedComments() {
        for (final String ambiguous : List.of("\"a\\\"", "'a\\'", "`a\\`", "[a]]--b]", "[a]]/*b*/]", "[a]]#b]", "[a]]//b]", "\0\"a--b\"\0",
                "\u0001\"a--b\"\u0001", "\u007F\"a--b\"\u007F", "\0##stage", "\u0001##stage\u007F", "\u000B\"a--b\"", "\u001C\"a--b\"", "\0id\0",
                "\u0001\"id\"\u0001", "\u007F[id]\u007F", "id\u000B", "\u001Cid", "\u0085id")) {
            assertThrows(IllegalArgumentException.class, () -> new Using(ambiguous, "id"), ambiguous);
        }
    }

    @Test
    void testUsingPreservesEscapedBracketsAndRemovesOnlyOuterPadding() {
        assertEquals("USING (\"a\\\\\", id)", new Using("\"a\\\\\"", "id").toString());
        assertEquals("USING ([account]]id], id)", new Using("[account]]id]", "id").toString());
        assertEquals("USING (id)", new Using("\u00A0id\u00A0").toString());
        final Using paddedQuoted = new Using("\u00A0\"a--b\"\u00A0");
        assertEquals(List.of("\"a--b\""), paddedQuoted.columnNames());
        assertEquals("USING (\"a--b\")", paddedQuoted.toString());
        final Using paddedGlobal = new Using("\u00A0##stage\u00A0");
        assertEquals(List.of("##stage"), paddedGlobal.columnNames());
        assertEquals("USING (##stage)", paddedGlobal.toString());
    }

    @Test
    void testUsingValidatesLongRunsOfEscapedBracketsInLinearTime() {
        // Many escaped brackets after an earlier comment opener must validate in linear time.
        final String manyEscapedBrackets = "[--" + "]]".repeat(32000) + "]";
        assertTimeout(Duration.ofSeconds(1), () -> assertEquals(List.of(manyEscapedBrackets), new Using(manyEscapedBrackets).columnNames()));
    }

    private static Stream<Arguments> exposedConnectors() {
        return Stream.of(Arguments.of("standalone reserved name", "ON"), Arguments.of("tab before USING", "connection_2\tUSING (id)"),
                Arguments.of("literal after e without escape syntax", "(SELECT e'it''s\\') t ON t.id = x.id"),
                Arguments.of("literal after capital E without escape syntax", "(SELECT E'\\') t USING (id)"),
                Arguments.of("triple-quoted apostrophe", "(SELECT '''can't''') t ON x = y"),
                Arguments.of("triple-quoted double quote", "(SELECT \"\"\"a\"b\"\"\") t USING (id)"),
                Arguments.of("nested comment followed by array", "(SELECT /* outer /* inner */ ' */ ARRAY[ARRAY[1]]) t ON t.k = x.k"),
                Arguments.of("nested comment without dollar quoting", "(SELECT /* outer /* inner */ ' */ 1) t $$ ON x = y"),
                Arguments.of("H2 line comment and array", "(SELECT ARRAY[ARRAY[1]] // '\n) t USING (id)"),
                Arguments.of("MySQL hash comment following ON", "t ON#note\n t.k = x.k"), Arguments.of("MySQL hash at end", "t USING#"),
                Arguments.of("operator following connector", "t ON#> predicate"), Arguments.of("MyBatis marker following connector", "t ON#{predicate}"));
    }

    private static Stream<Arguments> nestedOrQuotedConnectors() {
        return Stream.of(Arguments.of("escape and doubled quote inside a triple-quoted string", "(SELECT '''a\\n''b ON''') t"),
                Arguments.of("quoted ON in an escaped literal", "(SELECT E'that\\'s ON') t"),
                Arguments.of("escaped literal before identifier", "(SELECT e'a\\'b', \"connection\") t"),
                Arguments.of("six quotes as an escaped SQL literal", "(SELECT '''''' AS connection) t"),
                Arguments.of("two quotes inside an ordinary literal", "(SELECT 'a''' AS connection) t"),
                Arguments.of("ordinary quote at the end of an escaped literal", "connections e'abc\\'"),
                Arguments.of("doubled quotes in a normal literal", "connections 'a'''"),
                Arguments.of("triple-quote candidate within a doubled quote", "connections ''''"),
                Arguments.of("bracketed name followed by a division expression", "(SELECT [a] / b // 2 AS connection) t"),
                Arguments.of("H2 comment without bracketed names", "(SELECT 1 // ON\n) t"),
                Arguments.of("dash comment containing a sample block opener", "(SELECT 1 -- /* ON\n) t"),
                Arguments.of("H2 comment and column alias", "(SELECT 1 // ON\n) [connection]"),
                Arguments.of("nested comment and dollar-named table", "(SELECT /* /* sample */ note */ * FROM t$) [connection]"),
                Arguments.of("CRLF followed by a trailing CR", "(SELECT 1 -- ON\r\n) t -- USING\r"),
                Arguments.of("DEL ends compact dash lookahead", "connections --\u007f ON\n --"),
                Arguments.of("dash comments with a DEL terminator", "(SELECT 1 --note\n --\u007f ON\n) t --"),
                Arguments.of("bracket escape and unmatched subscript interpretation", "(SELECT 1) [a[b]] ON]"),
                Arguments.of("multiple spaces within a qualified name", "region_1.connections  t"));
    }
}
