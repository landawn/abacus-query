package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class JoinTest extends TestBase {

    /** A column-to-column ON predicate: renders {@code ON a.id = b.id} and binds no parameters. */
    private static final On ON_AB = Filters.on("a.id", "b.id");

    @Nested
    class Construction {
        @Test
        void testDefaultConstructor_EmptyState() {
            Join join = new Join();
            Join same = new Join();

            assertTrue(join.joinEntities().isEmpty());
            assertTrue(join.parameters().isEmpty());
            assertEquals(join, same);
            assertEquals(join.hashCode(), same.hashCode());
        }

        @Test
        void testConstructorRejectsNonJoinOperator() {
            assertThrows(IllegalArgumentException.class, () -> new Join(Operator.EQUAL, "t1", null));
        }

        @Test
        void testConstructorValidatesCopiedJoinEntitySnapshotIsNotEmpty() {
            Collection<String> inconsistentCollection = new java.util.AbstractCollection<>() {
                @Override
                public java.util.Iterator<String> iterator() {
                    return java.util.Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> new Join(inconsistentCollection, ON_AB));
        }

        @Test
        @SuppressWarnings("deprecation")
        void testConstructorWithInvalidJoinEntity() {
            assertThrows(IllegalArgumentException.class, () -> new Join((String) null, (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> new Join("", (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> new Join((String) null, Filters.eq("a", "b")));
            assertThrows(IllegalArgumentException.class, () -> new Join("", Filters.eq("a", "b")));
        }

        @Test
        void testConstructorWithJoinEntity() {
            Join join = new Join("products", ON_AB);

            assertNotNull(join);
            assertEquals(Operator.JOIN, join.operator());
            assertEquals(1, join.joinEntities().size());
            assertEquals("products", join.joinEntities().get(0));
            assertSame(ON_AB, join.condition());
        }

        @Test
        void testConstructorWithJoinEntityAndCondition() {
            Condition condition = Filters.eq("customers.id", "orders.customer_id");
            Join join = new Join("orders o", condition);

            assertNotNull(join);
            assertEquals(Operator.JOIN, join.operator());
            assertEquals("orders o", join.joinEntities().get(0));
            assertEquals(condition, join.condition());
        }

        @Test
        @SuppressWarnings("deprecation")
        void testDeprecatedSingleArgConstructorAlwaysThrowsPredicateMessage() {
            // The single-argument qualified-join constructor cannot succeed: a plain JOIN needs an ON/USING predicate.
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Join("orders", (Condition) null));
            assertTrue(ex.getMessage().contains("JOIN requires a non-null ON/USING predicate"), ex.getMessage());
            assertTrue(ex.getMessage().contains("use CROSS JOIN for an unconditional join"), ex.getMessage());

            // The protected condition-less form is rejected for every non-CROSS/NATURAL operator with the same message.
            final IllegalArgumentException left = assertThrows(IllegalArgumentException.class, () -> new TestJoin(Operator.LEFT_JOIN, "orders"));
            assertTrue(left.getMessage().contains("LEFT JOIN requires a non-null ON/USING predicate"), left.getMessage());

            // The advertised alternatives work.
            assertEquals("JOIN orders ON a.id = b.id", new Join("orders", ON_AB).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("CROSS JOIN orders", new CrossJoin("orders").toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testProtectedConstructors() {
            // Test protected constructors through a test subclass. The condition-less 2-arg form succeeds
            // only for CROSS/NATURAL joins.
            TestJoin join1 = new TestJoin(Operator.CROSS_JOIN, "table1");
            assertEquals(Operator.CROSS_JOIN, join1.operator());
            assertEquals("table1", join1.joinEntities().get(0));

            Condition condition = Filters.eq("a", "b");
            TestJoin join2 = new TestJoin(Operator.RIGHT_JOIN, "table2", condition);
            assertEquals(Operator.RIGHT_JOIN, join2.operator());
            assertEquals("table2", join2.joinEntities().get(0));
            assertEquals(condition, join2.condition());

            List<String> entities = Arrays.asList("t1", "t2");
            TestJoin join3 = new TestJoin(Operator.FULL_JOIN, entities, condition);
            assertEquals(Operator.FULL_JOIN, join3.operator());
            assertEquals(2, join3.joinEntities().size());
            assertEquals(condition, join3.condition());
        }

        @Test
        void testProtectedConstructors_NullOperatorThrowsIllegalArgumentException() {
            // A null operator is an IllegalArgumentException (previously threw NullPointerException).
            assertThrows(IllegalArgumentException.class, () -> new TestJoin(null, "orders"));
            assertThrows(IllegalArgumentException.class, () -> new TestJoin(null, "orders", ON_AB));
            assertThrows(IllegalArgumentException.class, () -> new TestJoin(null, Arrays.asList("orders", "items"), ON_AB));
        }

        @Test
        void testConstructorWithSingletonCollectionRetainsConnectorAndBindings() {
            final Join join = new Join(List.of("orders"), Filters.eq("orders.active", true));

            assertEquals(List.of("orders"), join.joinEntities());
            assertEquals(List.of(true), join.parameters());
        }

        @Test
        void testConstructorWithMultipleEntities() {
            List<String> entities = Arrays.asList("orders o", "customers c");
            Condition condition = Filters.eq("o.customer_id", "c.id");
            Join join = new Join(entities, condition);

            assertNotNull(join);
            assertEquals(2, join.joinEntities().size());
            assertTrue(join.joinEntities().containsAll(entities));
            assertEquals(condition, join.condition());
        }

        @Test
        void testConstructorWithMultipleEntitiesRejectsInvalidElements() {
            Condition condition = Filters.eq("o.customer_id", "c.id");

            assertThrows(IllegalArgumentException.class, () -> new Join(Arrays.asList("orders o", null), condition));
            assertThrows(IllegalArgumentException.class, () -> new Join(Arrays.asList("orders o", ""), condition));
            assertThrows(IllegalArgumentException.class, () -> new Join(Arrays.asList("orders o", "   "), condition));
        }

        @Test
        void testProtectedSingleEntityConstructorValidatesOperatorBeforeJoinEntity() {
            final IllegalArgumentException nullOp = assertThrows(IllegalArgumentException.class, () -> new TestJoin(null, "   ", ON_AB));
            assertTrue(nullOp.getMessage().contains("operator"), nullOp.getMessage());

            final IllegalArgumentException nonJoinOp = assertThrows(IllegalArgumentException.class, () -> new TestJoin(Operator.EQUAL, "   ", ON_AB));
            assertTrue(nonJoinOp.getMessage().contains("Join operator"), nonJoinOp.getMessage());
        }
    }

    @Nested
    class EntityValidation {
        @Test
        @SuppressWarnings("deprecation")
        void testConstructorRejectsBlankJoinEntitiesAndBlankExpressionCondition() {
            assertThrows(IllegalArgumentException.class, () -> new Join("   ", (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", Filters.expr("   ")));
            assertThrows(IllegalArgumentException.class, () -> new Join(Arrays.asList("orders", "   "), Filters.eq("a", "b")));
        }

        @SuppressWarnings("deprecation")
        @Test
        void testDeprecatedSingleArgumentCtorsReportUnterminatedBlockCommentFirst() {
            // Documented: an invalid entity "is reported first", before the always-thrown missing-predicate rejection.
            final String expected = "joinEntity must not contain an unterminated block comment: t /* x";
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new Join("t /* x", (Condition) null)).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new InnerJoin("t /* x", (Condition) null)).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new LeftJoin("t /* x", (Condition) null)).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new RightJoin("t /* x", (Condition) null)).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new FullJoin("t /* x", (Condition) null)).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin("t /* x", (Condition) null)).getMessage());

            // A valid entity still gets the missing-predicate rejection.
            assertEquals("JOIN requires a non-null ON/USING predicate; use CROSS JOIN for an unconditional join",
                    assertThrows(IllegalArgumentException.class, () -> new Join("t", (Condition) null)).getMessage());
        }

        @Test
        @SuppressWarnings("deprecation")
        void testEntityValidationPrecedesJoinConditionPolicy() {
            // A null/blank entity must be reported as such, not as a missing (or unexpected) join predicate,
            // regardless of the condition supplied and of the join operator.
            final String entityMessage = "must not be null, empty, or blank";
            final String predicateMessage = "requires a non-null ON/USING predicate";

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Join((String) null, (Condition) null));
            assertTrue(ex.getMessage().contains(entityMessage), ex.getMessage());
            assertFalse(ex.getMessage().contains(predicateMessage), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Join("   ", (Condition) null));
            assertTrue(ex.getMessage().contains(entityMessage), ex.getMessage());
            assertFalse(ex.getMessage().contains(predicateMessage), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Join("", null));
            assertTrue(ex.getMessage().contains(entityMessage), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new Join(Arrays.asList("orders", "  "), null));
            assertTrue(ex.getMessage().contains(entityMessage), ex.getMessage());

            // CROSS/NATURAL with an (unexpected) condition and a blank entity: still the entity message first.
            ex = assertThrows(IllegalArgumentException.class, () -> new TestJoin(Operator.CROSS_JOIN, "   ", ON_AB));
            assertTrue(ex.getMessage().contains(entityMessage), ex.getMessage());
            assertFalse(ex.getMessage().contains("derives its row combinations"), ex.getMessage());

            // An empty entity collection is reported before the condition policy as well.
            ex = assertThrows(IllegalArgumentException.class, () -> new Join(java.util.Collections.emptyList(), null));
            assertFalse(ex.getMessage().contains(predicateMessage), ex.getMessage());
        }

        @Test
        void testUnterminatedBlockCommentInJoinEntityIsRejected() {
            // Regression: "t /* x" was accepted and rendered as "JOIN t /* x ON a.id = b.id", commenting out the join predicate.
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Join("t /* x", ON_AB));
            assertEquals("joinEntity must not contain an unterminated block comment: t /* x", e.getMessage());

            assertThrows(IllegalArgumentException.class, () -> new InnerJoin("t /* x", ON_AB));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t /* x"));
            assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin("t /* x", ON_AB));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().join("t /* x", ON_AB));

            // The collection form names the element of joinEntities.
            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> new Join(List.of("a", "t /* x"), ON_AB));
            assertEquals("joinEntity in joinEntities must not contain an unterminated block comment: t /* x", e2.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin(List.of("a", "t /* x")));

            // A terminated block comment is kept verbatim.
            assertEquals("JOIN t /* x */ u ON a.id = b.id", new Join("t /* x */ u", ON_AB).toString());
            assertEquals("CROSS JOIN (a CROSS JOIN t /* x */)", new CrossJoin(List.of("a", "t /* x */")).toString());
        }

        // NBSP-only, control-only and comment-only join entities were accepted ("LEFT JOIN /* x */ ON a = b").
        @Test
        void testNonAsciiBlankAndCommentOnlyJoinEntitiesAreRejected() {
            final String nbsp = String.valueOf((char) 0xA0);
            final On on = new On("a", "b");

            assertEquals("joinEntity must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> new LeftJoin(nbsp, on)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> new Join(String.valueOf((char) 0x01), on));
            assertEquals("joinEntity must not consist only of SQL comments: /* x */",
                    assertThrows(IllegalArgumentException.class, () -> new LeftJoin("/* x */", on)).getMessage());
            assertEquals("joinEntity in joinEntities must not consist only of SQL comments: -- c",
                    assertThrows(IllegalArgumentException.class, () -> new InnerJoin(List.of("orders", "-- c"), on)).getMessage());
            assertEquals("joinEntity in joinEntities must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> new Join(List.of(nbsp), on)).getMessage());

            // A SQL Server #temp name is not a hash comment.
            assertEquals(List.of("#temp t"), new LeftJoin("#temp t", on).joinEntities());
        }

        @Test
        void testJoinEntityRejectsExecutableCommentsThatHideDelimiters() {
            assertThrows(IllegalArgumentException.class, () -> new LeftJoin("orders o /*! -- */", ON_AB));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("orders o /*! ' */"));
        }

        @Test
        void testMySqlDashReadingOfUnterminatedBlockCommentInJoinEntity() {
            // Regression: MySQL reads "t --/*" as "t - -" plus an open block comment (it needs whitespace after "--"), so the
            // generic line-comment terminator does not help there; the entity was accepted.
            assertEquals("joinEntity must not contain an unterminated block comment: t --/*",
                    assertThrows(IllegalArgumentException.class, () -> new Join("t --/*", ON_AB)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t --/*"));
            assertThrows(IllegalArgumentException.class, () -> new Join(List.of("a", "t --x /* y"), ON_AB));

            // With whitespace after "--" every dialect reads a line comment, which the renderer terminates.
            assertEquals("JOIN t -- /* x\n ON a.id = b.id", new Join("t -- /* x", ON_AB).toString());
            assertEquals("JOIN t --/* x */\n ON a.id = b.id", new Join("t --/* x */", ON_AB).toString());
        }

        @Test
        void testSingleEntityBlankMessageNamesJoinEntity() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Join(" ", Filters.expr("a = b")));
            assertEquals("joinEntity must not be null, empty, or blank", e.getMessage());

            final IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> new InnerJoin((String) null, Filters.expr("a = b")));
            assertEquals("joinEntity must not be null, empty, or blank", e2.getMessage());

            final IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class, () -> new CrossJoin(""));
            assertEquals("joinEntity must not be null, empty, or blank", e3.getMessage());

            // The collection form still names the element of joinEntities.
            final IllegalArgumentException e4 = assertThrows(IllegalArgumentException.class,
                    () -> new Join(Arrays.asList("orders o", " "), Filters.expr("a = b")));
            assertTrue(e4.getMessage().contains("joinEntities"), e4.getMessage());
        }
    }

    @Nested
    class ConnectorDetection {
        // An entity carrying its own top-level ON/USING rendered a second connector ("LEFT JOIN orders o ON a = b ON x = y").
        @Test
        void testJoinEntityWithTopLevelConnectorIsRejected() {
            final String nbsp = String.valueOf((char) 0xA0);
            final On on = new On("a", "b");

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new LeftJoin("orders o ON a = b", Filters.expr("x = y")));
            assertEquals("joinEntity must not contain a top-level ON or USING connector; pass the join predicate as the join condition"
                    + " (a nested join must be parenthesized): orders o ON a = b", ex.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new Join("orders o using (id)", on));
            assertThrows(IllegalArgumentException.class, () -> new RightJoin("orders o" + nbsp + "ON a = b", on));
            assertThrows(IllegalArgumentException.class, () -> new LeftJoin("orders o ON\"o\".id = 1", on));
            assertThrows(IllegalArgumentException.class, () -> new InnerJoin(List.of("a", "orders o ON[o].id = 1"), on));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("orders [a\\]" + nbsp + "ON" + nbsp + "x=y"));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders /* ' */ o" + nbsp + "ON x=y", on));

            final String quoted = "orders [a" + nbsp + "ON" + nbsp + "b]";
            assertEquals("JOIN " + quoted + " ON a = b", new Join(quoted, on).toString());
            assertThrows(IllegalArgumentException.class, () -> new FullJoin("orders o JOIN items i ON o.id = i.oid", on));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new InnerJoin(List.of("a", "orders o ON(a=b)"), on)).getMessage()
                    .startsWith("joinEntity in joinEntities must not contain a top-level ON or USING connector"));

            // A qualified join without a predicate still reports the missing predicate first.
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new TestJoin(Operator.LEFT_JOIN, "orders ON a = b")).getMessage()
                    .contains("requires a non-null ON/USING predicate"));

            // Not top-level, quoted, commented, or merely similar words: accepted.
            assertEquals("LEFT JOIN (orders o JOIN items i ON o.id = i.oid) ON a = b", new LeftJoin("(orders o JOIN items i ON o.id = i.oid)", on).toString());
            assertEquals("JOIN orders on_time ON a = b", new Join("orders on_time", on).toString());
            assertEquals("JOIN [ON] o ON a = b", new Join("[ON] o", on).toString());
            assertEquals("JOIN orders o USE INDEX (i) ON a = b", new Join("orders o USE INDEX (i)", on).toString());
        }

        // MySQL/MariaDB execute the body of /*! ... */ and /*M! ... */, so a connector there is a top-level connector.
        @Test
        void testExecutableCommentConnectorIsRejected() {
            for (final String entity : List.of("orders o /*! ON 1=1 */", "orders o /*!50000 ON 1=1 */", "t /*M! USING (x) */", "t /*m!100000 using (x) */",
                    "fn(#{x}) b /*! ON 1=1 */", "(SELECT #{x} AS x) b /*! USING (id) */", "(SELECT 'a\\'b') AS \"name\\\" ON 1=1")) {
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity), entity);
                assertThrows(IllegalArgumentException.class, () -> new LeftJoin(entity, ON_AB), entity);
                assertThrows(IllegalArgumentException.class, () -> new Join(List.of("a", entity), ON_AB), entity);
            }

            // Ordinary comments and optimizer hints stay opaque, and an executable comment without a connector is accepted.
            assertEquals("CROSS JOIN t /*+ hint ON */", new CrossJoin("t /*+ hint ON */").toString());
            assertEquals("CROSS JOIN t /* ON */", new CrossJoin("t /* ON */").toString());
            assertEquals("LEFT JOIN t /*! STRAIGHT */ ON a.id = b.id", new LeftJoin("t /*! STRAIGHT */", ON_AB).toString());
        }

        // A "/*!" inside a quoted identifier or string opens nothing, so it cannot pair with the real executable comment's "*/".
        @Test
        void testExecutableCommentConnectorAfterQuotedOpenerIsRejected() {
            for (final String entity : List.of("b `/*!` /*! ON 1=1 */", "b \"/*!\" /*! ON 1=1 */", "b 'x/*!' /*M! USING (x) */")) {
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity), entity);
                assertThrows(IllegalArgumentException.class, () -> new LeftJoin(entity, ON_AB), entity);
            }
            assertEquals("CROSS JOIN b `/*!` /*! STRAIGHT */", new CrossJoin("b `/*!` /*! STRAIGHT */").toString());
        }

        @Test
        void testNestedQuotedTempTableAndHintCommentsInJoinEntity() {
            // PostgreSQL and SQL Server nest block comments: a balanced nest is closed, an inner opener alone is not.
            assertEquals("JOIN t /* /* */ */ ON a.id = b.id", new Join("t /* /* */ */", ON_AB).toString());
            assertThrows(IllegalArgumentException.class, () -> new Join("t /* /* */", ON_AB));

            // Quoted identifiers, a SQL Server #temp table and optimizer hints are not unterminated comments.
            assertEquals("JOIN \"t/*\" ON a.id = b.id", new Join("\"t/*\"", ON_AB).toString());
            assertEquals("JOIN `t/*` ON a.id = b.id", new Join("`t/*`", ON_AB).toString());
            assertEquals("JOIN #temp /* x */ ON a.id = b.id", new Join("#temp /* x */", ON_AB).toString());
            assertEquals("JOIN t /*+ INDEX(t i) */ ON a.id = b.id", new Join("t /*+ INDEX(t i) */", ON_AB).toString());
            assertEquals("JOIN t /*! STRAIGHT_JOIN */ ON a.id = b.id", new Join("t /*! STRAIGHT_JOIN */", ON_AB).toString());
        }

        @Test
        void testTopLevelConnectorDetectionCoversDialectLexicalEdgeCases() {
            // Inline ON/USING hidden behind standard-SQL backslash quotes, dollar quotes, marker-led brackets,
            // MySQL compact dashes (--x), and H2 // comments must all be rejected when a condition is also supplied.
            for (final String entityWithInlineConnector : java.util.List.of("orders o ON o.path = 'C:\\' AND o.id = u.id", "orders o $$'$$ ON o.id = u.id",
                    "orders o [:a--] ON o.id = u.id", "orders o --x ON o.id = u.id", "orders o // c\n ON o.id = u.id", "orders o USING (id)")) {
                assertThrows(IllegalArgumentException.class, () -> new InnerJoin(entityWithInlineConnector, new Equal("o.id", 1)), entityWithInlineConnector);
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entityWithInlineConnector), entityWithInlineConnector);
            }

            // Valid escaped ]] inside bracket-quoted table names still accepted on CrossJoin.
            assertEquals("CROSS JOIN [a]]b]", new CrossJoin("[a]]b]").toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testDialectReadingsRejectTopLevelConnectorsAcrossSingleAndMultiEntityJoins() {
            final List<String> rejectedEntities = List.of(
                    // Standard SQL reading closes 'C:\' without backslash escaping, exposing ON/USING.
                    "orders o WHERE x = 'C:\\' ON 1=1", "orders o WHERE x = 'C:\\' USING (id)",
                    // H2 // line comments skip an unmatched quote before ON.
                    "orders // '\n ON 1=1",
                    // H2 does not recognize tagged $a$ dollar quotes, while bare $$...$$ still closes before //.
                    "orders $a$ // '\n ON 1=1", "orders $$'$$ // '\n ON 1=1",
                    // Nested block comments (PostgreSQL / SQL Server / H2) close past inner */ before exposing ON.
                    "orders /* /* */ */ 'C:\\' ON 1=1", "orders /* /* */ ' */ 'C:\\' ON 1=1",
                    // Lone CR terminates a line comment in standard SQL, and does NOT terminate it in MySQL/SQLite.
                    "orders -- c\r ON 1=1", "orders -- c\r'\n ON 1=1",
                    // MySQL NO_BACKSLASH_ESCAPES + non-comment compact dashes (--x / --'x' / --'\n').
                    "orders --x 'C:\\' ON 1=1", "orders --'x' ON 1=1", "orders --'\n' ON 1=1",
                    // Raw NBSP after '--' is not ASCII whitespace in MySQL, so '--\u00A0' does not start a comment.
                    "orders --\u00A0ON 1=1", "orders --\u00A0USING (id)",
                    // PostgreSQL array subscripts / constructors keep nested brackets and quoted ']' balanced.
                    "t WHERE arr[']'] = 1 AND s = 'C:\\' ON 1=1", "t WHERE x = ARRAY[ARRAY[1]] AND s = 'C:\\' ON 1=1",
                    // Dollar + backslash non-dollar-quote pass (Oracle/SQL Server where '$$' does not open a quote).
                    "fn('C:\\', $$x) ON 1=1", "fn('C:\\\\', $$x) ON 1=1", "(SELECT id FROM orders) [ON] ON a.id = b.id",
                    "(SELECT id FROM orders) [a]] ON] ON a.id = b.id", "(SELECT id FROM orders) [a[b]] ON] ON a.id = b.id",
                    "(SELECT id FROM orders) [a]]b] ON 1=1", "\"orders\" [a]] USING] USING (id)", "(SELECT id FROM orders) [a'b] ON 1=1");

            for (final String entity : rejectedEntities) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Join(entity, ON_AB), entity);
                assertTrue(ex.getMessage().startsWith("joinEntity must not contain a top-level ON or USING connector"), entity + " -> " + ex.getMessage());

                final IllegalArgumentException crossEx = assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity), entity);
                assertTrue(crossEx.getMessage().startsWith("joinEntity must not contain a top-level ON or USING connector"),
                        entity + " -> " + crossEx.getMessage());
            }

            // Multi-entity Join(Collection, Condition) validates every entity in joinEntities.
            for (final String badEntity : List.of("orders o WHERE x = 'C:\\' ON 1=1", "orders --\u00A0USING (id)", "orders $a$ // '\n ON 1=1")) {
                final IllegalArgumentException multiEx = assertThrows(IllegalArgumentException.class, () -> new Join(List.of("users u", badEntity), ON_AB),
                        badEntity);
                assertTrue(multiEx.getMessage().startsWith("joinEntity in joinEntities must not contain a top-level ON or USING connector"),
                        badEntity + " -> " + multiEx.getMessage());
            }
        }

        @Test
        void testDollarSignWithoutQuoteCharacterInJoinEntity() {
            // These names contain "on" or "using" and '$' but no quote character. The connector scan used to throw a NullPointerException.
            for (final String entity : List.of("conn$x", "on$ o", "log$using u", "$$on$$ y")) {
                assertEquals("JOIN " + entity + " ON a.id = b.id", new Join(entity, ON_AB).toSql(NamingPolicy.NO_CHANGE), entity);
                assertEquals("LEFT JOIN " + entity + " ON a.id = b.id", new LeftJoin(entity, ON_AB).toSql(NamingPolicy.NO_CHANGE), entity);
                assertEquals("CROSS JOIN " + entity, new CrossJoin(entity).toSql(NamingPolicy.NO_CHANGE), entity);
                assertEquals("INNER JOIN (users u CROSS JOIN " + entity + ") ON a.id = b.id",
                        new InnerJoin(List.of("users u", entity), ON_AB).toSql(NamingPolicy.NO_CHANGE), entity);
            }

            // A real connector is still found. "$t$ on $t$" is one quoted text on PostgreSQL, but not on a server without dollar quotes.
            for (final String entity : List.of("conn$x ON x = y", "conn$x USING (id)", "$t$ on $t$")) {
                assertThrows(IllegalArgumentException.class, () -> new Join(entity, ON_AB), entity);
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity), entity);
                assertThrows(IllegalArgumentException.class, () -> new InnerJoin(List.of("users u", entity), ON_AB), entity);
            }
        }

        @Test
        void testDialectReadingsPositiveControlsDoNotFalselyRejectValidJoinEntities() {
            // Triple-dash line comment: advancing by 1 char on non-comment '--' lets index+1 match '-- note on orders'.
            final Join tripleDash = assertDoesNotThrow(() -> new Join("orders --- note on orders", ON_AB));
            assertEquals(List.of("orders --- note on orders"), tripleDash.joinEntities());
            assertEquals("JOIN orders --- note on orders\n ON a.id = b.id", tripleDash.toSql(NamingPolicy.NO_CHANGE));

            // Multiline derived tables using SQL Server #temp, MyBatis #{id}, and PostgreSQL #> / #- must not treat '#' as a MySQL comment.
            final List<String> derivedTables = List.of("(SELECT * FROM #temp\nWHERE id = #{id} AND doc #> '{a}' = '1') t",
                    "(SELECT * FROM #temp WHERE x IN (\n1) JOIN b ON b.id = 1) t", "(SELECT * FROM a WHERE id = #{id} AND x IN (\n1) JOIN b ON a.id = b.id) t",
                    "(SELECT * FROM a WHERE doc #> '{a}' = '1' AND x IN (\n1) JOIN b ON a.id = b.id) t",
                    "(SELECT * FROM a WHERE doc #- '{a}' = '{}' AND x IN (\n1) JOIN b ON a.id = b.id) t");

            for (final String derived : derivedTables) {
                final Join join = assertDoesNotThrow(() -> new Join(derived, ON_AB), derived);
                assertEquals(List.of(derived), join.joinEntities());
                assertEquals("JOIN " + derived + " ON a.id = b.id", join.toSql(NamingPolicy.NO_CHANGE));
            }

            // Supplementary letters, combining marks and SQL Server variable prefixes are part of the identifier.
            for (final String unicodeEntity : List.of("orders \uD801\uDC00on", "orders on\uD801\uDC00", "orders \uD801\uDC00using", "orders using\uD801\uDC00",
                    "orders e\u0301on", "orders on\u0301", "orders x\u2160using", "orders using\u2160", "@on", "@using")) {
                final Join join = assertDoesNotThrow(() -> new Join(unicodeEntity, ON_AB), unicodeEntity);
                assertEquals(List.of(unicodeEntity), join.joinEntities());
                assertEquals("JOIN " + unicodeEntity + " ON a.id = b.id", join.toSql(NamingPolicy.NO_CHANGE));
            }
            assertThrows(IllegalArgumentException.class, () -> new Join("@on ON a.x = b.x", ON_AB));
            assertThrows(IllegalArgumentException.class, () -> new Join("@using USING (id)", ON_AB));

            // SQL Server bracket-quoted aliases after ')' or '"' (e.g. "(SELECT id FROM orders) [ON]") must not be
            // misclassified as PostgreSQL array subscripts exposing ON/USING as top-level join connectors.
            for (final String bracketAliasEntity : List.of("(SELECT id FROM orders) [ON]", "(SELECT id FROM orders) [USING]", "(SELECT id FROM orders) AS [ON]",
                    "(SELECT id FROM orders) [a]] ON]", "(SELECT id FROM orders) AS [a]] ON]", "(SELECT id FROM orders) [a]] b]] USING]",
                    "(SELECT id FROM orders) [a[b]] ON]", "(SELECT id FROM orders) AS [a[b]] ON]", "(SELECT id FROM orders) [a[b]] ON 'x]",
                    "\"orders\" [a]] USING]", "(SELECT id FROM orders) [a'b]", "\"orders\" [ON]", "\"orders\" [USING]")) {
                final Join join = assertDoesNotThrow(() -> new Join(bracketAliasEntity, ON_AB), bracketAliasEntity);
                assertEquals(List.of(bracketAliasEntity), join.joinEntities());
                assertEquals("JOIN " + bracketAliasEntity + " ON a.id = b.id", join.toSql(NamingPolicy.NO_CHANGE));
            }
        }

        // Plain aliased names that merely contain the letters "on"/"using" take the cheap path, and stay accepted; a real
        // connector word in plain text is still rejected.
        @Test
        void testPlainWordEntitiesContainingConnectorLetters() {
            for (final String entity : List.of("transactions t", "sessions AS s", "locations l", "db.regions r", "connections", "usings u")) {
                assertEquals("LEFT JOIN " + entity + " ON a.id = b.id", new LeftJoin(entity, ON_AB).toString(), entity);
            }

            for (final String entity : List.of("t ON x", "t.on", "t using", "t On")) {
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity), entity);
            }
        }

        @Test
        void testConnectorTextInsideAHashOrAtNameIsNoConnector() {
            for (final String entity : List.of("a##ON", "@@on t", "##using")) {
                assertEquals("JOIN " + entity, new Join(entity, ON_AB).toSql(NamingPolicy.NO_CHANGE).substring(0, 5 + entity.length()));
            }
            // A '#' line comment that a lone CR ends does not hide the connector behind it.
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t # c\r ON 1=1"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("t # it's\r ON 1=1"));
            // A comment or marker glued to the connector is no part of a name either.
            for (final String entity : List.of("o ON#- c\n 1=1", "o ON#> c\n 1=1", "o USING#--- c\n(id)", "o ON#{x} = 1")) {
                assertThrows(IllegalArgumentException.class, () -> new CrossJoin(entity), entity);
            }
            // A connector without a predicate never reaches the rendering checks.
            assertThrows(IllegalArgumentException.class, () -> new Join("t", new On()));
        }

        @Test
        void testJoinEntityAcceptsProtectedConnectorText() {
            assertEquals("JOIN [ON] ON a.id = b.id", new Join("[ON]", ON_AB).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("JOIN on_col ON a.id = b.id", new Join("on_col", ON_AB).toSql(NamingPolicy.NO_CHANGE));
        }

        @ParameterizedTest(name = "[{index}] bypass entity {0}")
        @ValueSource(strings = { "t 'a\\' ON 1=1", "t \"a\\\" ON 1=1", "t /* /* */ ON 1=1 */", "t --noSpace ON 1=1", "t -- note\rON 1=1",
                "t (SELECT 1 #)\n ON 1=1" })
        void testJoinEntityRejectsConnectorsExposedByQuotingOrCommentRules(final String bypassEntity) {
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin(bypassEntity), bypassEntity);
            assertThrows(IllegalArgumentException.class, () -> new LeftJoin(bypassEntity, ON_AB), bypassEntity);
        }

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

        @ParameterizedTest(name = "[{index}] prefix {0}")
        @ValueSource(strings = { "$$x$$$$", "$a$x$a$$b$" })
        void testAdjacentDollarQuotesLeaveJoinConnectorsVisible(final String prefix) {
            final String close = prefix.endsWith("$$") ? "$$" : "$b$";
            final String table = "f(" + prefix + "' " + close + ") o";
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin(table + " ON o.id = t.id"));
            assertThrows(IllegalArgumentException.class, () -> new Join(table + " USING (id)", new Equal("o.id", 1)));
        }

        static Stream<Arguments> exposedConnectors() {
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

        static Stream<Arguments> nestedOrQuotedConnectors() {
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

    @Nested
    class PredicateValidation {
        @Test
        void testConstructorRejectsClauseCondition() {
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", Filters.where(Filters.eq("a", 1))));
        }

        @Test
        void testConstructorRejectsConnectorsWithMismatchedOperators() {
            final On on = new On("a.id", "b.id") {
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
            for (final Condition connector : List.of(on, using)) {
                assertThrows(IllegalArgumentException.class, () -> new Join("orders", connector));
                assertThrows(IllegalArgumentException.class, () -> new Where(connector));
                assertThrows(IllegalArgumentException.class, () -> new And(connector));
            }
        }

        @Test
        void testConstructorRejectsNestedOnConnectorCondition() {
            Condition nestedOn = new Junction(Operator.AND, Arrays.asList(Filters.on("sales.product_id", "products.id"), Filters.eq("products.active", true)),
                    true);

            assertThrows(IllegalArgumentException.class, () -> new Join("products", nestedOn));
        }

        @Test
        void testConstructorRejectsQuantifiedSubQueryOperand() {
            // ANY/ALL/SOME are quantified-subquery operands (valid only on the RHS of a comparison);
            // "JOIN t1 ON ANY (SELECT ...)" is invalid SQL in every dialect, so the constructor must
            // reject them, consistent with Clause and the composable and()/or()/not() operations.
            SubQuery sub = Filters.subQuery("SELECT id FROM users");

            assertThrows(IllegalArgumentException.class, () -> new Join("t1", Filters.any(sub)));
            assertThrows(IllegalArgumentException.class, () -> new Join("t1", Filters.all(sub)));
            assertThrows(IllegalArgumentException.class, () -> new Join("t1", Filters.some(sub)));
            assertThrows(IllegalArgumentException.class, () -> new Join(Arrays.asList("t1", "t2"), Filters.any(sub)));
            assertThrows(IllegalArgumentException.class, () -> Filters.join("t1", Filters.any(sub)));
            assertThrows(IllegalArgumentException.class, () -> Filters.innerJoin("t1", Filters.all(sub)));
            assertThrows(IllegalArgumentException.class, () -> Filters.leftJoin("t1", Filters.some(sub)));
            assertThrows(IllegalArgumentException.class, () -> Filters.rightJoin("t1", Filters.any(sub)));
            assertThrows(IllegalArgumentException.class, () -> Filters.fullJoin("t1", Filters.all(sub)));

            // On/Using instances are still accepted; a null condition is rejected for a qualified JOIN.
            assertNotNull(new Join("t1", new On("a.id", "b.id")));
            assertNotNull(new Join("t1", new Using("id")));
            assertThrows(IllegalArgumentException.class, () -> new Join("t1", null));
        }

        @Test
        void testConstructorRejectsRawOnUsingExpressionsButAllowsExplicitConnectors() {
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", Filters.expr("ON users.id = orders.user_id")));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", Filters.expr("USING (id)")));

            assertDoesNotThrow(() -> new Join("orders", Filters.on("users.id", "orders.user_id")));
            assertDoesNotThrow(() -> new Join("orders", Filters.using("id")));
        }

        @Test
        void testConstructorRejectsWrappedNonPredicateComponents() {
            final SubQuery subQuery = new SubQuery("SELECT id FROM users");

            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new TestComposableWrapper(new OrderBy("name"))));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new TestComposableWrapper(new Any(subQuery))));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new TestComposableWrapper(new SqlExpression(" "))));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new Equal()));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new On()));
            assertDoesNotThrow(() -> new Join("orders", new TestComposableWrapper(new Equal("customers.id", "orders.customer_id"))));
        }

        @Test
        void testProtectedConstructorRejectsConditionsForConditionlessJoinTypes() {
            Condition condition = Filters.eq("a.id", Filters.expr("b.id"));

            assertThrows(IllegalArgumentException.class, () -> new TestJoin(Operator.CROSS_JOIN, "b", condition));
            assertThrows(IllegalArgumentException.class, () -> new TestJoin(Operator.NATURAL_JOIN, Arrays.asList("b", "c"), condition));

            assertDoesNotThrow(() -> new TestJoin(Operator.CROSS_JOIN, "b", null));
            assertDoesNotThrow(() -> new TestJoin(Operator.NATURAL_JOIN, Arrays.asList("b", "c"), null));
        }

        @Test
        void testValidateJoinConditionMessageMatchesOnWording() {
            // The Join rejection uses the same wording as On.validateOnCondition (a blank expression is not a predicate).
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new Join("orders", Filters.expr("  ")));

            assertTrue(ex.getMessage().contains("use a predicate without clause, quantified, ON, or USING operators (a blank expression is not a predicate)"),
                    ex.getMessage());
            assertFalse(ex.getMessage().contains("non-empty predicate"), ex.getMessage());
        }

        @Test
        void testJoinHonorsOverriddenOperatorAndRejectsUninitializedJoinCondition() {
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new On()));
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", new Using()));

            // Both instances of a pair share one runtime class and identical operands, so only the operator() they report can
            // make them unequal (comparing a base Join with a subclass would be decided by the exact-class check).
            final class ReportedJoin extends Join {
                private final Operator reported;

                ReportedJoin(final Operator reported) {
                    super("orders", ON_AB);
                    this.reported = reported;
                }

                @Override
                public Operator operator() {
                    return reported;
                }
            }

            final ReportedJoin join = new ReportedJoin(Operator.JOIN);
            final ReportedJoin sameJoin = new ReportedJoin(Operator.JOIN);
            final ReportedJoin leftJoin = new ReportedJoin(Operator.LEFT_JOIN);
            assertEquals(join, sameJoin);
            assertEquals(join.hashCode(), sameJoin.hashCode());
            assertNotEquals(join, leftJoin);
            assertNotEquals(leftJoin, join);
        }

        @Test
        void testUninitializedSubclassFailsSnapshotAndStateValidation() {
            final LeftJoin uninitLeft = new LeftJoin();
            assertThrows(IllegalArgumentException.class, () -> uninitLeft.snapshotForRendering(null));
            assertThrows(IllegalArgumentException.class, () -> uninitLeft.validateCurrentState(Operator.LEFT_JOIN));
        }

        @Test
        void testOnWithACustomOperandIsRecheckedAtJoinConstruction() {
            final Operator[] role = { Operator.EQUAL };
            final On on = new On(new Not(new Equal("id", 1) {
                @Override
                public Operator operator() {
                    return role[0];
                }
            }));
            assertEquals("JOIN items ON NOT (id = 1)", new Join("items", on).toString());
            role[0] = Operator.WHERE;
            assertThrows(IllegalArgumentException.class, () -> new Join("items", on));
        }

        // Only an On/Using built by its own constructor skips the re-walk; a subclass that overrides condition() is still validated.
        @Test
        void testOnSubclassOverridingConditionIsStillValidated() {
            final On overriding = new On(Filters.expr("a = b")) {
                @Override
                public Condition condition() {
                    return new Where(Filters.eq("x", 1));
                }
            };

            assertThrows(IllegalArgumentException.class, () -> new Join("orders", overriding));
            assertEquals("JOIN orders ON a = b", new Join("orders", new On(Filters.expr("a = b"))).toString());
            assertEquals("JOIN orders USING (id)", new Join("orders", new Using("id")).toString());
        }
    }

    @Nested
    class Accessors {
        @Test
        void testGetJoinEntities() {
            Join join = new Join(Arrays.asList("table1", "table2"), Filters.on("table1.id", "table2.id"));
            List<String> entities = join.joinEntities();
            assertEquals(2, entities.size());
            assertTrue(entities.contains("table1"));
            assertTrue(entities.contains("table2"));
        }

        @Test
        void testGetCondition() {
            Equal condition = new Equal("a.id", "b.a_id");
            Join join = new Join("table_b b", condition);
            Condition retrieved = join.condition();
            assertEquals(condition, retrieved);
        }

        @Test
        void testGetCondition_Null() {
            // Only the conditionless join types (CROSS/NATURAL) can be built without a predicate.
            Join join = new TestJoin(Operator.CROSS_JOIN, "orders");
            assertNull(join.condition());
        }

        @Test
        void testHasCondition_NullConditionPassedExplicitly() {
            Join join = new TestJoin(Operator.NATURAL_JOIN, Arrays.asList("table1", "table2"), null);
            assertFalse(join.hasCondition());
        }

        @Test
        void testHasCondition_WithCondition() {
            Join join = new Join("orders o", new Equal("customers.id", "o.customer_id"));
            assertTrue(join.hasCondition());
            assertNotNull(join.condition());
        }

        @Test
        void testHasCondition_WithoutCondition() {
            Join join = new TestJoin(Operator.CROSS_JOIN, "orders");
            assertFalse(join.hasCondition());
            assertNull(join.condition());
        }

        @Test
        void testOverriddenEntitiesAndConditionDriveSqlBindingsAndEquality() {
            final class DynamicJoin extends LeftJoin {
                private final com.landawn.abacus.util.ImmutableList<String> entities;
                private final Condition cond;

                DynamicJoin(final com.landawn.abacus.util.ImmutableList<String> entities, final Condition cond) {
                    super("placeholder", ON_AB);
                    this.entities = entities;
                    this.cond = cond;
                }

                @Override
                public com.landawn.abacus.util.ImmutableList<String> joinEntities() {
                    return entities;
                }

                @Override
                public Condition condition() {
                    return cond;
                }
            }
            final Condition cond1 = new On(Filters.eq("o.status", "OPEN"));
            final Condition cond2 = new On(Filters.eq("o.status", "OPEN"));
            final DynamicJoin dj1 = new DynamicJoin(com.landawn.abacus.util.ImmutableList.of("orders o"), cond1);
            final DynamicJoin dj2 = new DynamicJoin(com.landawn.abacus.util.ImmutableList.of("orders o"), cond2);
            final DynamicJoin dj3 = new DynamicJoin(com.landawn.abacus.util.ImmutableList.of("invoices i"), cond1);
            assertEquals("LEFT JOIN orders o ON o.status = 'OPEN'", dj1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of("OPEN"), dj1.parameters());
            assertEquals(dj1, dj2);
            assertEquals(dj1.hashCode(), dj2.hashCode());
            assertNotEquals(dj1, dj3);
        }
    }

    @Nested
    class Parameters {
        @Test
        void testParameters() {
            Condition condition = Filters.and(Filters.eq("status", "active"), Filters.gt("amount", 100));
            Join join = new Join("orders", condition);

            List<Object> params = join.parameters();

            assertNotNull(params);
            assertEquals(2, params.size());
            assertTrue(params.contains("active"));
            assertTrue(params.contains(100));
        }

        @Test
        void testParameters_Empty() {
            // A column-to-column ON predicate binds no parameters.
            Join join = new Join("orders", ON_AB);
            assertTrue(join.parameters().isEmpty());
        }

        @Test
        void testParameters_WithCondition() {
            Join join = new Join("orders o", new Equal("status", "active"));
            List<Object> params = join.parameters();
            assertEquals(1, params.size());
            assertEquals("active", params.get(0));
        }

        @Test
        void testParametersArrayCopyIsNotSharedAcrossCalls() {
            // Join.parameters() is not memoized: each call must hand out the join condition's fresh defensive copy.
            final Join join = new Join("orders", Filters.eq("payload", new byte[] { 1 }));

            final byte[] first = (byte[]) join.parameters().get(0);
            first[0] = 9;

            assertTrue(Arrays.equals(new byte[] { 1 }, (byte[]) join.parameters().get(0)));
            assertEquals("JOIN orders ON payload = '[1]'", join.toString());

            // Date variant: mutating a returned Date must not leak into the next caller.
            final Join dateJoin = new Join("orders", Filters.eq("created", new Date(1000L)));

            final Date firstDate = (Date) dateJoin.parameters().get(0);
            firstDate.setTime(5000L);

            assertEquals(1000L, ((Date) dateJoin.parameters().get(0)).getTime());
        }

        @Test
        void testParametersNoCondition() {
            Join join = new TestJoin(Operator.CROSS_JOIN, "products");
            List<Object> params = join.parameters();

            assertNotNull(params);
            assertTrue(params.isEmpty());
        }

        @Test
        void testAppendParametersTo() {
            final byte[] payload = { 1, 2 };
            final Join join = new Join("orders o", Filters.and(Filters.eq("o.status", "open"), Filters.eq("o.payload", payload)));
            final List<Object> out = new java.util.ArrayList<>();
            out.add("existing");

            join.appendParametersTo(out);

            assertEquals(3, out.size());
            assertEquals("existing", out.get(0));
            assertEquals("open", out.get(1));
            assertTrue(Arrays.equals(new byte[] { 1, 2 }, (byte[]) out.get(2)));

            // Mutating appended array copy must not leak into subsequent calls.
            ((byte[]) out.get(2))[0] = 9;
            assertTrue(Arrays.equals(new byte[] { 1, 2 }, (byte[]) join.parameters().get(1)));

            // Conditionless join contributes nothing.
            final List<Object> crossOut = new java.util.ArrayList<>();
            new CrossJoin("products").appendParametersTo(crossOut);
            assertTrue(crossOut.isEmpty());

            // Criteria collects join parameters through appendParametersTo.
            final Criteria criteria = Criteria.builder().join(join).where(Filters.eq("active", true)).build();
            final List<Object> criteriaParams = criteria.parameters();
            assertEquals(3, criteriaParams.size());
            assertEquals("open", criteriaParams.get(0));
            assertTrue(Arrays.equals(new byte[] { 1, 2 }, (byte[]) criteriaParams.get(1)));
            assertEquals(true, criteriaParams.get(2));
        }
    }

    @Nested
    class Rendering {
        @Test
        void testJoinConditionCombinesCustomerAndMinimumOrderTotal() {
            And andCondition = new And(Arrays.asList(new Equal("o.customer_id", "c.id"), new GreaterThan("o.total", 100)));
            Join join = new Join("orders o", andCondition);
            assertEquals(2, join.parameters().size());
        }

        @Test
        void testJoinPrefixesPlainPredicatesWithoutRereadingTheirOperators() {
            final SqlExpression predicate = new SqlExpression("orders.id = items.order_id") {
                private int reads;

                @Override
                public Operator operator() {
                    return ++reads == 1 ? Operator.EMPTY : Operator.USING;
                }
            };
            assertEquals("JOIN orders ON orders.id = items.order_id", new Join("orders", predicate).toString());
        }

        @Test
        void testTableLineCommentsDoNotConsumeJoinBoundaries() {
            assertEquals("JOIN orders o -- trailing comment\n ON o.id = a.id", new Join("orders o -- trailing comment", new On("o.id", "a.id")).toString());
            assertEquals("JOIN (orders o -- trailing comment\n CROSS JOIN products p) ON o.id = p.id",
                    new Join(List.of("orders o -- trailing comment", "products p"), new On("o.id", "p.id")).toString());
            assertEquals("CROSS JOIN (orders o CROSS JOIN products p -- trailing comment\n)",
                    new CrossJoin(List.of("orders o", "products p -- trailing comment")).toString());
        }

        @Test
        void testDefaultConstructorToStringHasNoTrailingSpace() {
            // Bug fix: previously rendered "null " (literal null + trailing space) when both operator
            // and join entities were null. The trailing space combined with the "null" placeholder
            // produced invalid SQL fragments. Now should render as plain "null" with no trailing space.
            Join join = new Join();

            String rendered = join.toSql(NamingPolicy.NO_CHANGE);
            assertEquals("null", rendered);
            assertEquals("null", join.toString());
            assertEquals("null", join.toSql(null));
            assertFalse(rendered.endsWith(" "), "toString() must not end with a trailing space");
        }

        @Test
        void testNullNamingPolicyIsNormalizedBeforeRenderingPredicate() {
            final SqlExpression predicate = new SqlExpression("customerId = id") {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return java.util.Objects.requireNonNull(namingPolicy, "namingPolicy").convert("customerId") + " = id";
                }
            };
            final Join join = new Join("orders", predicate);

            assertEquals("JOIN orders ON customerId = id", join.toSql(null));
            assertEquals("JOIN orders ON customer_id = id", join.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToSqlRendersExplicitOnAndPlainPredicates() {
            Join j1 = new Join("orders", ON_AB);
            assertEquals("JOIN orders ON a.id = b.id", j1.toSql(NamingPolicy.NO_CHANGE));

            Join j2 = new Join("orders o", new Equal("c.id", "o.cid"));
            String r2 = j2.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(r2.startsWith("JOIN orders o"));
            assertTrue(r2.contains("c.id"));

            InnerJoin ij = new InnerJoin("orders o", ON_AB);
            assertEquals("INNER JOIN orders o ON a.id = b.id", ij.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToString() {
            Join join = new Join("orders", ON_AB);
            String result = join.toString();

            assertTrue(result.contains("JOIN"));
            assertTrue(result.contains("orders"));
            assertFalse(result.contains("INNER"));
            assertFalse(result.contains("LEFT"));
        }

        @Test
        void testToStringAddsOnForPlainPredicateCondition() {
            Join plainPredicate = new Join("orders", Filters.expr("customers.id = orders.customer_id"));
            Join explicitOn = new Join("orders", Filters.on("customers.id", "orders.customer_id"));

            assertEquals("JOIN orders ON customers.id = orders.customer_id", plainPredicate.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("JOIN orders ON customers.id = orders.customer_id", explicitOn.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToStringOperatorOnlyHasNoTrailingSpace() throws Exception {
            // Bug fix: when joinEntities is null/empty but operator is set, the output should not have
            // a trailing space (which would yield "INNER JOIN " instead of "INNER JOIN").
            Join join = new Join();
            java.lang.reflect.Field operatorField = AbstractCondition.class.getDeclaredField("operator");
            operatorField.setAccessible(true);
            operatorField.set(join, Operator.INNER_JOIN);

            String rendered = join.toSql(NamingPolicy.NO_CHANGE);
            assertEquals("INNER JOIN", rendered);
            assertFalse(rendered.endsWith(" "), "toString() must not end with a trailing space");
        }

        @Test
        void testToStringWithCondition() {
            Condition condition = Filters.eq("customers.id", "orders.customer_id");
            Join join = new Join("orders o", condition);
            String result = join.toString();

            assertTrue(result.contains("JOIN"));
            assertTrue(result.contains("orders o"));
            assertTrue(result.contains("customers.id"));
            assertTrue(result.contains("orders.customer_id"));
        }

        @Test
        void testToStringWithMultipleEntities() {
            List<String> entities = Arrays.asList("t1", "t2", "t3");
            Condition condition = Filters.eq("t1.id", "t2.t1_id");
            Join join = new Join(entities, condition);

            // Multiple entities render as a parenthesized CROSS JOIN tree (a standard joined-table operand).
            String result = join.toString();
            assertTrue(result.contains("(t1 CROSS JOIN t2 CROSS JOIN t3)"));
            assertFalse(result.contains("t1, t2, t3"));
        }

        @Test
        void testToStringWithNamingPolicy() {
            Condition condition = Filters.eq("customerId", Filters.expr("orderId"));
            Join join = new Join("orderTable", condition);
            String result = join.toSql(NamingPolicy.SCREAMING_SNAKE_CASE);

            assertTrue(result.contains("JOIN"));
            assertTrue(result.contains("orderTable"));
            assertTrue(result.contains("CUSTOMER_ID"));
            assertTrue(result.contains("ORDER_ID"));
        }

        @Test
        void testDefaultJoinRendersAConditionWhenEntitiesAreEmpty() throws Exception {
            final Equal predicate = new Equal("a", 1);
            final Join join = new Join();
            final java.lang.reflect.Field condition = Join.class.getDeclaredField("condition");
            condition.setAccessible(true);
            condition.set(join, predicate);

            assertEquals("null " + predicate.toSql(NamingPolicy.NO_CHANGE), join.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testDefaultJoinRendersNullOperatorWhenEntitiesArePresent() throws Exception {
            final Join join = new Join();
            final java.lang.reflect.Field joinEntities = Join.class.getDeclaredField("joinEntities");
            joinEntities.setAccessible(true);
            joinEntities.set(join, List.of("orders"));

            assertEquals("null orders", join.toSql(NamingPolicy.NO_CHANGE));
        }
    }

    @Nested
    class Equality {
        @Test
        void testHashCode() {
            Join join1 = new Join("orders", new Equal("a", "b"));
            Join join2 = new Join("orders", new Equal("a", "b"));
            assertEquals(join1.hashCode(), join2.hashCode());
        }

        @Test
        void testHashCodeAndEqualsSnapshotMutableValueInJoinCondition() {
            // Array values are snapshotted at construction: later external mutation of the source array
            // changes neither equality nor the hash code, and two joins built from equal-content arrays are equal.
            final byte[] value = { 1 };
            final Join join = new Join("orders", Filters.eq("payload", value));
            final int h = join.hashCode();

            value[0] = 2;

            final Join sameContent = new Join("orders", Filters.eq("payload", new byte[] { 1 }));
            assertEquals(join, sameContent);
            assertEquals(h, join.hashCode());
            assertEquals(join.hashCode(), sameContent.hashCode());
            assertNotEquals(join, new Join("orders", Filters.eq("payload", new byte[] { 2 })));
        }

        @Test
        void testEquals() {
            Condition condition = Filters.eq("a", "b");
            Join join1 = new Join("table", condition);
            Join join2 = new Join("table", condition);
            Join join3 = new Join("other", condition);
            Join join4 = new Join("table", Filters.eq("a", "c"));

            assertEquals(join1, join1);
            assertEquals(join1, join2);
            assertNotEquals(join1, join3);
            assertNotEquals(join1, join4);
            assertNotEquals(join1, null);
            assertNotEquals(join1, "string");
        }

        @Test
        void testEqualsWithDifferentOperators() {
            TestJoin join1 = new TestJoin(Operator.CROSS_JOIN, "table");
            TestJoin join2 = new TestJoin(Operator.NATURAL_JOIN, "table");

            assertNotEquals(join1, join2);
        }
    }

    @Nested
    class DialectConnectorAndDeserializationGuards {
        @Test
        void testRejectsTopLevelConnectorHiddenByDialectSpecificQuoting() {
            // Non-Oracle standard quote where q'!...' is ordinary identifier + string literal.
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT q'!a') t ON 1=1 AND x = '!'"));
            // PostgreSQL E'...' with non-Oracle q'...'.
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT E'\\'', q'!a') t ON 1=1 AND x = '!'"));
            // H2 '$$'-only dollar quotes without '//' (where '$a$' is not a dollar quote).
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT $a$, $$')$$) t ON 1=1"));
            // BigQuery triple-quoted string with backslash escape, backslash-escaped backtick, and compact --x / # comments.
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT '''a\\'b''') t ON 1=1"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT `a\\`b`) t ON 1=1"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 'a\\'' --x\n) t ON 1=1"));
            // CockroachDB byte strings b'...' with nested block comments and LF-only '--' comments.
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT /* /* c */ */ b'\\'') t ON 1=1"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT /* /* */ ( */ 1 -- c\r'\n) t ON 1=1"));

            // Legitimate SQL Server bracket alias containing ON stays accepted.
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 1) [a ON 1=1]"));

            // Array-subscript reading combined with disabled escape strings / non-Oracle q'...' (hits array-subscript retry arms L417, L422-425).
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT arr[']'], E'\\') session ON 1=1"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT arr[']'], E'\\') session"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT arr[']('], E'\\'', Q'!a') session ON 1=1"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT arr[']'], E'\\'', Q'!a') session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT q'!a!') session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 'a\\') session"));

            // CockroachDB array-subscript reading with b'...' / B'...' byte strings (L462/L464), leading quote (quoteIndex == 0),
            // quoteIndex == 1, and non-standalone prefix (ab'...').
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT arr[']('], b'\\'') session ON 1=1"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT arr[']'], B'\\'', ab'ok', x'ok') session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT b'\\'') session"));
            assertDoesNotThrow(() -> new CrossJoin("'a' (SELECT b'\\'') session"));
            assertDoesNotThrow(() -> new CrossJoin("b'\\'' (SELECT 1) session"));

            // Nested block comment that is unclosed under nested-comment dialects is rejected upfront by entity validation.
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT /* /* */ 1) session"));

            // BigQuery unclosed backslash-escaped quote beside triple-quoted literal, plus backslash + hash / compact-dash triggers.
            assertDoesNotThrow(() -> new CrossJoin("(SELECT '''ok''', 'a\\') session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 'a\\', 1 # c\n) session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 'a\\', 1 --x\n) session"));

            // Hash comment terminated by lone CR (both exposing and not exposing a top-level connector).
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 1 # c\r) session ON 1=1"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 1 # c\r) session"));

            // Double-quoted identifier under disabled escape strings, nested arrays, BigQuery array literal,
            // trailing punctuation ('-', '/', ']', ')'), and unbalanced trailing array bracket after ON.
            assertDoesNotThrow(() -> new CrossJoin("(SELECT \"col\", E'\\') session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT ARRAY[ARRAY[1]]) session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT '''x''', [1, 2]) session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 1 - 2) session-"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 4 / 2, $$a$$) session/"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 1) session]"));
            assertDoesNotThrow(() -> new CrossJoin("session)"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT arr[']']) session ON arr[1"));

            // Hash-prefixed operators/markers/identifiers, keyword-boundary code points, and ON at end or glued to # comment / marker.
            assertDoesNotThrow(() -> new CrossJoin("(SELECT #{id}, a #> b, a #- b, #tmp) session"));
            assertDoesNotThrow(() -> new CrossJoin("(SELECT 1) session $ON #ON ON$"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 1) session ON"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 1) session ON#c\n 1=1"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 1) session ON#{id}"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 1 --x )\n session ON#{id}"));
            assertThrows(IllegalArgumentException.class, () -> new CrossJoin("(SELECT 1) session ON\u0007"));
        }

        @Test
        void testSnapshotForRenderingAndNullJoinEntitiesOverride() {
            // Exercise snapshotForRendering with non-null prepare on CROSS JOIN (null condition),
            // validated USING, and ON join.
            final Join cross = new CrossJoin("orders");
            assertSame(cross, cross.snapshotForRendering(s -> s));
            final Join usingJoin = new InnerJoin("orders", new Using("id"));
            assertSame(usingJoin, usingJoin.snapshotForRendering(s -> s));
            final Join onJoin = new InnerJoin("orders", ON_AB);
            assertSame(onJoin, onJoin.snapshotForRendering(s -> s));

            // Subclass overriding joinEntities() to return null exercises null-entities branches in toSql, hashCode, equals.
            class NullEntitiesJoin extends Join {
                private final List<String> overrideEntities;

                NullEntitiesJoin(final List<String> overrideEntities) {
                    super(Operator.CROSS_JOIN, "orders", null);
                    this.overrideEntities = overrideEntities;
                }

                @Override
                public com.landawn.abacus.util.ImmutableList<String> joinEntities() {
                    return overrideEntities == null ? null : com.landawn.abacus.util.ImmutableList.wrap(overrideEntities);
                }
            }

            final NullEntitiesJoin nullEntities1 = new NullEntitiesJoin(null);
            final NullEntitiesJoin nullEntities2 = new NullEntitiesJoin(null);
            final NullEntitiesJoin emptyEntities = new NullEntitiesJoin(List.of());
            final NullEntitiesJoin nonEmptyEntities = new NullEntitiesJoin(List.of("orders"));

            assertEquals("CROSS JOIN", nullEntities1.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(nullEntities1.hashCode(), nullEntities2.hashCode());
            assertEquals(nullEntities1.hashCode(), emptyEntities.hashCode());
            assertEquals(nullEntities1, nullEntities2);
            assertEquals(nullEntities1, emptyEntities);
            assertNotEquals(nullEntities1, nonEmptyEntities);
            assertNotEquals(nonEmptyEntities, nullEntities1);
        }

        @Test
        void testDeserializedOnAndUsingDoNotBypassValidation() throws Exception {
            final java.lang.reflect.Field opField = AbstractCondition.class.getDeclaredField("operator");
            final java.lang.reflect.Field condField = Cell.class.getDeclaredField("condition");
            opField.setAccessible(true);
            condField.setAccessible(true);

            // Deserialized On holding a clause SqlExpression (SqlExpression is in STABLE_PREDICATES).
            final On deserializedOn = new On();
            opField.set(deserializedOn, Operator.ON);
            condField.set(deserializedOn, Filters.expr("WHERE 1 = 1"));
            assertFalse(deserializedOn.hasValidatedState());
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", deserializedOn));
            assertThrows(IllegalArgumentException.class, () -> Join.snapshotJoinCondition(deserializedOn, null));

            // Deserialized Using holding a clause SqlExpression.
            final Using deserializedUsing = new Using();
            opField.set(deserializedUsing, Operator.USING);
            condField.set(deserializedUsing, Filters.expr("WHERE 1 = 1"));
            assertFalse(deserializedUsing.hasValidatedColumns());
            assertThrows(IllegalArgumentException.class, () -> new Join("orders", deserializedUsing));
            assertThrows(IllegalArgumentException.class, () -> Join.snapshotJoinCondition(deserializedUsing, null));
        }
    }

    private static final class TestComposableWrapper extends ComposableCell {
        TestComposableWrapper(final Condition condition) {
            super(Operator.NOT, condition);
        }
    }

    // Test subclass to access protected constructors
    private static class TestJoin extends Join {
        public TestJoin(Operator operator, String joinEntity) {
            super(operator, joinEntity);
        }

        public TestJoin(Operator operator, String joinEntity, Condition condition) {
            super(operator, joinEntity, condition);
        }

        public TestJoin(Operator operator, Collection<String> joinEntities, Condition condition) {
            super(operator, joinEntities, condition);
        }
    }
}
