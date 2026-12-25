package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Comprehensive test class for SubQuery.
 * Tests all public methods including constructors, getters, parameters, copying, and SQL generation.
 */
public class SubQueryTest extends TestBase {

    private static final NamingPolicy[] SELECT_ITEM_POLICIES = { NamingPolicy.SNAKE_CASE, NamingPolicy.CAMEL_CASE, NamingPolicy.SCREAMING_SNAKE_CASE,
            NamingPolicy.UPPER_CAMEL_CASE, NamingPolicy.NO_CHANGE };

    @Nested
    class Construction {
        // The default constructor exists for serialization and should only expose empty state safely.
        @Test
        void testDefaultConstructor_EmptyState() {
            SubQuery subQuery = new SubQuery();

            assertNull(subQuery.entityName());
            assertNull(subQuery.entityClass());
            assertNull(subQuery.rawSql());
            assertTrue(subQuery.parameters().isEmpty());
        }

        @Test
        void testDefaultConstructorToStringDoesNotEmitFromNull() {
            // Bug fix: previously rendered "SELECT * FROM null" when the default Kryo constructor
            // left entityName/entityClass null. That is invalid SQL containing the literal "null"
            // for the table name. The FROM clause should be omitted entirely in that case.
            SubQuery subQuery = new SubQuery();

            String rendered = subQuery.toSql(NamingPolicy.NO_CHANGE);
            assertFalse(rendered.contains("FROM null"), "toString() must not include 'FROM null'; got: " + rendered);
            assertFalse(rendered.contains("from null"), "toString() must not include 'from null'; got: " + rendered);
            // The rendered string should look like a benign placeholder, e.g. just "SELECT *".
            assertTrue(rendered.startsWith("SELECT"), "Should still start with SELECT");
        }

        @Test
        void testConstructorRejectsWhitespaceOnlyRawSql() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("   "));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", "   "));
        }

        @Test
        void testConstructorWithEmptySql() {
            assertThrows(IllegalArgumentException.class, () -> {
                Filters.subQuery("");
            });
        }

        @Test
        void testConstructorWithEmptySQLThrowsException() {
            assertThrows(IllegalArgumentException.class, () -> {
                new SubQuery("");
            });
        }

        @Test
        void testConstructorWithEntityNameAndSQL() {
            String entityName = "orders";
            String sql = "SELECT order_id FROM orders WHERE total > 1000";
            SubQuery subQuery = Filters.subQuery(entityName, sql);

            assertNotNull(subQuery);
            assertEquals(entityName, subQuery.entityName());
            assertEquals(sql, subQuery.rawSql());
        }

        @Test
        void testConstructorWithNullEntityNameAndRawSqlUsesEmptyEntityName() {
            SubQuery subQuery = new SubQuery((String) null, "SELECT id FROM users");
            assertEquals("", subQuery.entityName());
        }

        @Test
        void testConstructorWithNullSql() {
            assertThrows(IllegalArgumentException.class, () -> {
                Filters.subQuery((String) null);
            });
        }

        @Test
        void testConstructorWithNullSQLThrowsException() {
            assertThrows(IllegalArgumentException.class, () -> {
                new SubQuery((String) null);
            });
        }

        @Test
        void testConstructorWithRawSql() {
            String sql = "SELECT id FROM users WHERE status = 'active'";
            SubQuery subQuery = Filters.subQuery(sql);

            assertNotNull(subQuery);
            assertEquals(sql, subQuery.rawSql());
            assertEquals("", subQuery.entityName());
            assertNull(subQuery.entityClass());
            assertNull(subQuery.selectPropNames());
            assertNull(subQuery.condition());
            assertEquals(Operator.EMPTY, subQuery.operator());
        }

        // Comment-only, NBSP-only and control-only raw text rendered an empty subquery such as "a = (-- c\n)".
        @Test
        @SuppressWarnings("deprecation")
        void testRawTextMustNotBeCommentOnlyOrNonAsciiBlank() {
            final String nbsp = String.valueOf((char) 0xA0);
            final String control = String.valueOf((char) 0x01);

            for (final String blank : List.of(nbsp, nbsp + " " + nbsp, control, String.valueOf((char) 0x2003))) {
                assertEquals("SQL statement must not be null, empty, or blank",
                        assertThrows(IllegalArgumentException.class, () -> new SubQuery(blank)).getMessage());
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(blank, List.of()));
                assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", blank));
            }

            for (final String commentOnly : List.of("-- c", "/* c */", "-- c\n/* d */ ", "/* ? */")) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new SubQuery(commentOnly, List.of()));
                assertEquals("Raw subquery text must not consist only of SQL comments: " + commentOnly, ex.getMessage());
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(commentOnly));
                assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", commentOnly));
                assertThrows(IllegalArgumentException.class, () -> Filters.eq("a", new SubQuery(commentOnly)));
            }

            // Text after the comments is still a subquery; a leading #temp name is not a hash comment.
            assertEquals("SELECT id FROM t -- c", new SubQuery("SELECT id FROM t -- c").rawSql());
            assertEquals("/* c */ SELECT 1", new SubQuery("/* c */ SELECT 1", List.of()).rawSql());
            assertEquals("#temp", new SubQuery("#temp").rawSql());
            assertTrue(new SubQuery("-- Keep comments\n/* ? */ FROM t SELECT id", List.of()).parameters().isEmpty());
        }

        @Test
        void testBuilderBackedConstructionRequiresExplicitTrustAndSnapshotsBindings() {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT 1", false, null));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(" \u00a0", true, List.of()));
            assertTrue(new SubQuery("SELECT 1", true, List.of()).parameters().isEmpty());
            assertTrue(new SubQuery("SELECT 1", true, null).parameters().isEmpty());

            final byte[] data = { 7 };
            final SubQuery snapshot = new SubQuery("SELECT :data", true, List.of(data));
            data[0] = 8;
            final byte[] copy = (byte[]) snapshot.parameters().getFirst();
            assertEquals(7, copy[0]);
            copy[0] = 9;
            assertEquals(7, ((byte[]) snapshot.parameters().getFirst())[0]);
        }

        @Test
        void testBuilderBackedSnapshotRejectsFalseFlagBlankSqlAndCyclicParameters() {
            final class BuilderSnapshotSubQuery extends SubQuery {
                BuilderSnapshotSubQuery(final String sql, final boolean builderBackedSnapshot, final Collection<?> parameters) {
                    super(sql, builderBackedSnapshot, parameters);
                }
            }

            // builderBackedSnapshot=false must fail fast.
            assertEquals("builderBackedSnapshot must be true",
                    assertThrows(IllegalArgumentException.class, () -> new BuilderSnapshotSubQuery("SELECT 1", false, List.of())).getMessage());
            assertEquals("builderBackedSnapshot must be true",
                    assertThrows(IllegalArgumentException.class, () -> new BuilderSnapshotSubQuery("SELECT 1", false, null)).getMessage());

            // Blank, empty, null, or NBSP-only SQL must fail fast even with builderBackedSnapshot=true.
            for (final String blankSql : Arrays.asList(null, "", "   ", "\u00A0")) {
                assertEquals("SQL statement must not be null, empty, or blank",
                        assertThrows(IllegalArgumentException.class, () -> new BuilderSnapshotSubQuery(blankSql, true, List.of())).getMessage());
            }

            // Cyclic object array in builder-backed snapshot parameters must fail fast.
            final Object[] cyclic = new Object[1];
            cyclic[0] = cyclic;
            assertThrows(IllegalArgumentException.class, () -> new BuilderSnapshotSubQuery("SELECT ?", true, List.of((Object) cyclic)));

            // Valid builder-backed snapshot with null parameters normalizes to empty parameters.
            final SubQuery validSnapshot = new BuilderSnapshotSubQuery("SELECT 1 FROM t", true, null);
            assertEquals("SELECT 1 FROM t", validSnapshot.toSql(NamingPolicy.NO_CHANGE));
            assertTrue(validSnapshot.parameters().isEmpty());
        }

        @Test
        void testConstructorWithEntityNameAndEmptyPropertiesThrowsException() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList(), (Condition) null));
        }

        @Test
        void testConstructorWithEntityNameAndEntityClass() {
            Collection<String> props = Arrays.asList("id", "name");

            SubQuery subQuery = Filters.subQuery(TestEntity.class, props, (Condition) null);

            assertEquals(TestEntity.class, subQuery.entityClass());
            assertEquals("TestEntity", subQuery.entityName());
        }

        @Test
        void testConstructorWithEntityNamePropertiesCondition() {
            String entityName = "users";
            Collection<String> props = Arrays.asList("id", "email");
            Condition condition = Filters.eq("active", true);

            SubQuery subQuery = Filters.subQuery(entityName, props, condition);

            assertNotNull(subQuery);
            assertEquals(entityName, subQuery.entityName());
            assertEquals(props, subQuery.selectPropNames());
            assertNotNull(subQuery.condition());
            assertNull(subQuery.rawSql());
        }

        @Test
        void testSinglePropertyStructuredConstructorsAndRawSqlAccessor() throws Exception {
            SubQuery byName = new SubQuery("users", "id", Filters.eq("active", true));
            assertEquals(Arrays.asList("id"), byName.selectPropNames());
            assertNull(byName.rawSql());

            SubQuery byClass = new SubQuery(SinglePropEntity.class, "id", Filters.eq("active", true));
            assertEquals(Arrays.asList("id"), byClass.selectPropNames());

            SubQuery raw = new SubQuery("SELECT id FROM users");
            assertEquals("SELECT id FROM users", raw.rawSql());
            assertEquals(raw.rawSql(), raw.rawSql());
            assertTrue(SubQuery.class.getConstructor(String.class, String.class).isAnnotationPresent(Deprecated.class));
        }

        @Test
        void testConstructorWithEntityClassAndEmptyPropertiesThrowsException() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(TestEntity.class, Arrays.asList(), (Condition) null));
        }

        @Test
        void testConstructorWithEntityClassPropertiesCondition() {
            Collection<String> props = Arrays.asList("id", "name");
            Condition condition = Filters.like("name", "%test%");

            SubQuery subQuery = Filters.subQuery(TestEntity.class, props, condition);

            assertNotNull(subQuery);
            assertEquals("TestEntity", subQuery.entityName());
            assertEquals(TestEntity.class, subQuery.entityClass());
            assertEquals(props, subQuery.selectPropNames());
            assertNotNull(subQuery.condition());
        }

        @Test
        void testConstructorDoesNotDoubleWrapWhereExpression() {
            SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Filters.expr("WHERE active = true"));

            assertEquals("SELECT id FROM users WHERE active = true", subQuery.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testConstructorDoesNotWrapWhereCondition() {
            String entityName = "products";
            Collection<String> props = Arrays.asList("id");
            Condition condition = Filters.where(Filters.gt("price", 100));

            SubQuery subQuery = Filters.subQuery(entityName, props, condition);

            assertNotNull(subQuery.condition());
            assertEquals(Operator.WHERE, subQuery.condition().operator());
        }

        @Test
        void testConstructorRejectsBlankEntityAndPropertyNames() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("   ", Arrays.asList("id"), (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList("id", "   "), (Condition) null));
        }

        @Test
        void testConstructorRejectsCollectionThatBecomesEmptyWhileSnapshotting() {
            Collection<String> unstablePropNames = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", unstablePropNames, null));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(TestEntity.class, unstablePropNames, null));
        }

        @Test
        void testConstructorReadsRawFilterTextOnceWhenChoosingWhere() {
            final SqlExpression predicate = new SqlExpression("active = 1") {
                private int reads;

                @Override
                public String literal() {
                    return ++reads == 1 ? super.literal() : "";
                }
            };
            final SubQuery query = new SubQuery("users", "id", predicate);
            assertEquals("SELECT id FROM users WHERE active = 1", query.toString());
        }

        @Test
        void testConstructorRejectsCommentOnlyClauseEvenWithAnExplicitClauseOperator() {
            final SqlExpression comment = new SqlExpression("/* WHERE active = 1 */") {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", "id", comment));
        }

        @Test
        void testConstructorRejectsConnectorOrQuantifierEvenWhenFilterLooksLikeAClause() {
            for (final Operator op : List.of(Operator.ON, Operator.USING, Operator.ALL, Operator.ANY, Operator.SOME)) {
                for (final String text : List.of("WHERE active = 1", " ")) {
                    final SqlExpression invalid = new SqlExpression(text) {
                        @Override
                        public Operator operator() {
                            return op;
                        }
                    };
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", "id", invalid), op.name());
                }
            }
            assertEquals("SELECT id FROM users WHERE active = 1", new SubQuery("users", "id", Filters.expr("WHERE active = 1")).toString());
        }

        @Test
        void testConstructorRejectsCriteriaConditionWithSelectModifier() {
            Criteria criteria = Criteria.builder().distinct().where(Filters.eq("active", true)).build();

            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList("id"), criteria));
        }

        @Test
        void testConstructorRejectsInvalidSelectPropNames() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList("id", null), (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList("id", ""), (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(TestEntity.class, Arrays.asList("id", null), (Condition) null));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(TestEntity.class, Arrays.asList("id", ""), (Condition) null));
        }

        @Test
        void testConstructorRejectsMisreportedClauseAsAPredicate() {
            final Where disguisedClause = new Where(Filters.eq("active", true)) {
                @Override
                public Operator operator() {
                    return Operator.EQUAL;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", "id", disguisedClause));
        }

        @Test
        void testConstructorRejectsOnCondition() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("products", Arrays.asList("id"), Filters.on("a", "b")));
        }

        @Test
        void testConstructorRejectsRawOnUsingExpressions() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList("id"), Filters.expr("ON users.id = orders.user_id")));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("users", Arrays.asList("id"), Filters.expr("USING (id)")));
        }

        @Test
        void testConstructorRejectsStandaloneNonPredicateOperands() {
            SubQuery nested = new SubQuery("SELECT id FROM accounts");

            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", Arrays.asList("id"), nested));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", Arrays.asList("id"), new Some(nested)));

            // EXISTS is a complete predicate and remains valid even though it owns a subquery.
            SubQuery valid = new SubQuery("users", Arrays.asList("id"), new NotExists(nested));
            assertEquals("SELECT id FROM users WHERE NOT EXISTS (SELECT id FROM accounts)", valid.toString());
        }

        @Test
        void testConstructorRejectsUsingCondition() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("products", Arrays.asList("id"), Filters.using("id")));
        }

        @Test
        void testConstructorWithBlankStringConditionTreatsAsNoCondition() {
            SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), "   ");
            assertNull(subQuery.condition());
        }

        @Test
        void testConstructorWithNullCondition() {
            String entityName = "users";
            Collection<String> props = Arrays.asList("id");

            SubQuery subQuery = Filters.subQuery(entityName, props, (Condition) null);

            assertNotNull(subQuery);
            assertNull(subQuery.condition());
        }

        @Test
        void testConstructorWrapsNonClauseConditionInWhere() {
            String entityName = "products";
            Collection<String> props = Arrays.asList("id");
            Condition condition = Filters.gt("price", 100);

            SubQuery subQuery = Filters.subQuery(entityName, props, condition);

            // Condition should be wrapped in WHERE
            assertNotNull(subQuery.condition());
            assertEquals(Operator.WHERE, subQuery.condition().operator());
        }

        // A comment-only or unclosed-comment entity name or select item swallowed FROM/WHERE when rendered.
        @Test
        void testStructuredNamesMustNotBeCommentOnlyOrOpenAComment() {
            final String nbsp = String.valueOf((char) 0xA0);

            assertEquals("Property name in propNames must not contain an unterminated block comment: \"id /* c\"",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id /* c"), null)).getMessage());
            assertEquals("Property name in propNames must not consist only of SQL comments: \"/* c */\"",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("/* c */"), null)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id", "-- c"), Filters.eq("a", 1)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(SinglePropEntity.class, List.of("id /* c"), null));
            assertEquals("Property name in propNames must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of(nbsp), null)).getMessage());

            assertEquals("Entity name must not contain an unterminated block comment: \"t /* c\"",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("t /* c", List.of("id"), null)).getMessage());
            assertEquals("Entity name must not consist only of SQL comments: \"-- t\"",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("-- t", List.of("id"), null)).getMessage());
            assertEquals("Entity name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery(nbsp, "id", null)).getMessage());

            // Still accepted: trailing line comments, wildcards, expressions with aliases, dollar-quoted text and #temp names.
            assertEquals("SELECT id -- trailing comment\n FROM users", new SubQuery("users", "id -- trailing comment", null).toString());
            assertEquals("#temp", new SubQuery("#temp", "*", null).entityName());
            assertEquals(List.of("COUNT(*) AS cnt", "$$text$$", "id /* c */", "#t.id"),
                    new SubQuery("t", List.of("COUNT(*) AS cnt", "$$text$$", "id /* c */", "#t.id"), null).selectPropNames());
        }

        // An NBSP- or control-only SqlExpression filter is absent, like a blank one; a non-predicate filter names the problem.
        @Test
        void testNonAsciiBlankFilterIsAbsentAndNonPredicateFilterMessage() {
            final String nbsp = String.valueOf((char) 0xA0);

            assertEquals("SELECT id FROM users", new SubQuery("users", "id", Filters.expr(nbsp)).toString());
            assertEquals("SELECT id FROM users", new SubQuery("users", List.of("id"), Filters.expr(nbsp + String.valueOf((char) 0x01))).toString());
            assertNull(new SubQuery("users", "id", Filters.expr(nbsp)).condition());

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> new SubQuery("users", "id", Filters.expr("/* only a comment */")));
            assertTrue(ex.getMessage().startsWith("A subquery filter must be a complete predicate, a clause, or a Criteria: SqlExpression"), ex.getMessage());
        }

        @Test
        void testConstructorReportsUnterminatedTableComment() {
            final IllegalArgumentException commentErr = assertThrows(IllegalArgumentException.class, () -> new SubQuery("/* unclosed", List.of("id"), null));
            assertTrue(commentErr.getMessage().toLowerCase().contains("unterminated block comment"), commentErr.getMessage());
        }
    }

    @Nested
    class Accessors {
        @Test
        void testGetSql() {
            String sql = "SELECT * FROM users";
            SubQuery subQuery = Filters.subQuery(sql);

            assertEquals(sql, subQuery.rawSql());
        }

        @Test
        void testGetEntityName() {
            String entityName = "orders";
            SubQuery subQuery = Filters.subQuery(entityName, Arrays.asList("id"), (Condition) null);

            assertEquals(entityName, subQuery.entityName());
        }

        @Test
        void testGetEntityClass() {
            SubQuery subQuery = Filters.subQuery(TestEntity.class, Arrays.asList("id"), (Condition) null);

            assertEquals(TestEntity.class, subQuery.entityClass());
        }

        @Test
        void testGetSelectPropNames() {
            Collection<String> props = Arrays.asList("id", "name", "email");
            SubQuery subQuery = Filters.subQuery("users", props, (Condition) null);

            assertEquals(props, subQuery.selectPropNames());
        }

        /**
         * Second-pass locking test: selectPropNames returns an unmodifiable view of the
         * underlying list (callers cannot mutate the SubQuery's internal state).
         */
        @Test
        void testGetSelectPropNamesIsUnmodifiable() {
            SubQuery subQuery = new SubQuery("users", Arrays.asList("id", "name"), null);

            java.util.Collection<String> props = subQuery.selectPropNames();

            assertEquals(2, props.size());
            assertThrows(UnsupportedOperationException.class, () -> props.add("extra"));
        }

        @Test
        void testSelectPropNamesAreDefensivelyCopiedAndUnmodifiable() {
            List<String> props = new ArrayList<>(Arrays.asList("id", "name"));
            SubQuery subQuery = Filters.subQuery("users", props, (Condition) null);

            props.set(0, "mutated");

            Collection<String> selectProps = subQuery.selectPropNames();
            assertEquals(Arrays.asList("id", "name"), selectProps);
            assertThrows(UnsupportedOperationException.class, () -> selectProps.add("email"));
            assertEquals(Arrays.asList("id", "name"), subQuery.selectPropNames());
        }

        @Test
        void testGetCondition() {
            Condition condition = Filters.eq("status", "active");
            SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), condition);

            assertNotNull(subQuery.condition());
        }

        @Test
        void testGetOperatorReturnsEmptyOrNull() {
            SubQuery subQuery = Filters.subQuery("SELECT * FROM users");

            // SubQuery doesn't have a specific operator, verify it returns empty or null
            Operator op = subQuery.operator();
            assertTrue(op == null || op.toString().isEmpty());
        }
    }

    @Nested
    class ProjectionRendering {
        @ParameterizedTest(name = "[{index}] SQL {0}")
        @ValueSource(strings = { "firstNameE'abc' AS label", "_E'abc' AS x", "$E'abc' AS x", "\u00e9E'abc' AS label" })
        void testEscapeStringPrefixRejectsLetterUnderscoreDollarAndNonAscii(final String item) {
            assertEquals("SELECT " + item + " FROM t", new SubQuery("t", List.of(item), null).toSql(NamingPolicy.NO_CHANGE), item);
        }

        // A select item with a comment was converted as one identifier, which turned the comment into part of a column
        // name ("first_name_c", "count(*)_/*_n_*/"); it is rendered like SqlExpression.toSql now (comment stripped), and kept
        // as written under NO_CHANGE.
        @Test
        void testCommentedSelectItemConvertsOnlyItsIdentifiers() {
            final List<String> items = List.of("firstName -- c", "lastName /* d */ AS ln");

            assertEquals("SELECT first_name, last_name AS ln FROM account WHERE id = 1",
                    Filters.subQuery("account", items, Filters.eq("id", 1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT COUNT(*) AS cnt FROM account WHERE id = 1",
                    Filters.subQuery("account", List.of("COUNT(*) /* n */ AS cnt"), Filters.eq("id", 1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT firstName -- c\n, lastName /* d */ AS ln FROM account WHERE id = 1",
                    Filters.subQuery("account", items, Filters.eq("id", 1)).toSql(NamingPolicy.NO_CHANGE));

            // A set-operation operand whose rendered item reveals SELECT ... INTO is still rejected by the builders (fail closed),
            // and a temporary-table item has only its identifiers converted.
            for (final String item : List.of("a /* x */ into evil", "a -- x\n into evil", "##g.a into evil")) {
                final SubQuery operand = new SubQuery("user_account", List.of(item), null);
                assertThrows(IllegalArgumentException.class, () -> Dsl.PSC.select("id").from("t").append(Filters.union(operand)), item);
            }

            assertEquals("SELECT ##g.a into evil FROM user_account",
                    new SubQuery("user_account", List.of("##g.a into evil"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testCommentedProjectionKeepsExplicitMapping() {
            for (final String comment : List.of("/* note */", "/* strategy #1 */", "/* #temp */")) {
                final SubQuery query = new SubQuery(MappedEmailEntity.class, List.of("u.emailAddress " + comment + " AS em"), null);
                assertEquals("SELECT u.email_col " + comment + " AS em FROM users u", query.toSql(NamingPolicy.NO_CHANGE));
                assertEquals("SELECT u.email_col AS em FROM users u", query.toSql(NamingPolicy.SNAKE_CASE));
            }
            final SubQuery line = new SubQuery(MappedEmailEntity.class, List.of("emailAddress -- #1\nAS em"), null);
            assertEquals("SELECT email_col -- #1\n AS em FROM users u", line.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT email_col AS em FROM users u", line.toSql(NamingPolicy.SNAKE_CASE));
            final SubQuery literal = new SubQuery(MappedEmailEntity.class, List.of("concat(emailAddress, '#') /* note */ AS em"), null);
            assertEquals("SELECT concat(email_col, '#') AS em FROM users u", literal.toSql(NamingPolicy.SNAKE_CASE));
            final SubQuery alias = new SubQuery(MappedEmailEntity.class, List.of("SUM(emailAddress)[Bob's total] /* note */"), null);
            assertEquals("SELECT SUM(email_col)[Bob's total] /* note */ FROM users u", alias.toSql(NamingPolicy.NO_CHANGE));
            final SubQuery qualified = new SubQuery(MappedEmailEntity.class, List.of("u. /* mapping */ emailAddress AS em"), null);
            assertEquals("SELECT u. /* mapping */ email_col AS em FROM users u", qualified.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT u.email_col AS em FROM users u", qualified.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionKeepsBracketsAfterParenthesizedArrays() {
            // A bracket after a parenthesized array is scanned like any other bracketed name.
            assertEquals("SELECT (ARRAY[a, b])[idx[1]] AS firstName FROM u",
                    new SubQuery("u", List.of("(ARRAY[a, b])[idx[1]] AS firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT CARDINALITY(ARRAY[first_name])[ResultAlias] FROM u",
                    new SubQuery("u", List.of("CARDINALITY(ARRAY[firstName])[ResultAlias]"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] name {0}")
        @ValueSource(strings = { "e\u0301Name", "\u2160column" })
        void testImplicitAliasesPreserveCombiningMarksAndLetterNumbers(final String name) {
            assertEquals("SELECT " + QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE) + " myAlias FROM users",
                    new SubQuery("users", List.of(name + " myAlias"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name " + name + "Alias FROM users",
                    new SubQuery("users", List.of("firstName " + name + "Alias"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] literal {0}")
        @ValueSource(strings = { "q'[it's   as   if firstName, ?]'", "NQ'!isn't  as  expected!'", "Q'{don't /* hide */ firstName}'",
                "nq'\uD83C\uDF15it's  as  written\uD83C\uDF15'" })
        void testOracleLiteralContentsAreNotAliasesOrComments(final String literal) {
            assertEquals("SELECT " + literal + " FROM people", new SubQuery("people", literal, null).toSql(NamingPolicy.NO_CHANGE));
            final String first = literal + " AS givenName";
            final SubQuery query = new SubQuery("people", first + ", lastName AS displayName", null);
            assertEquals(List.of(first, "lastName AS displayName"), query.selectPropNames());
            assertEquals("SELECT " + first + ", last_name AS displayName FROM people", query.toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] table {0}")
        @ValueSource(strings = { "tempdb..#recentOrders", "dbo.##recentOrders", "[my db].[my schema].#recentOrders", "\"my db\"..#recentOrders" })
        void testQualifiedTemporaryTablesKeepTheirAliases(final String table) {
            final String converted = table.replace("recentOrders", "recent_orders");
            for (final String separator : List.of(" ", " AS ", "\tAS ")) {
                final String reference = table + separator + "orderAlias";
                final SubQuery query = new SubQuery(reference, "orderAlias.userId", null);
                assertEquals("SELECT order_alias.user_id FROM " + converted + (separator.contains("AS") ? " AS " : " ") + "order_alias",
                        query.toSql(NamingPolicy.SNAKE_CASE), reference);
                assertEquals("SELECT orderAlias.userId FROM " + reference, query.toSql(NamingPolicy.NO_CHANGE), reference);
            }
        }

        @Test
        void testStructuredItemKeepsTheLineBreakThatEndsAComment() {
            assertEquals("SELECT a // c\n AS x, id FROM t", new SubQuery("t", List.of("a // c\n AS x", "id"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT a // c\n, id FROM t", new SubQuery("t", List.of("a // c\n", "id"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT ?# c\n AS x, id FROM t", new SubQuery("t", List.of("?# c\n as x", "id"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT ?#c\n AS /**/x, id FROM t", new SubQuery("t", List.of("?#c\nAS/**/x", "id"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT a AS x, id FROM t", new SubQuery("t", List.of("a\n AS x", "id"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT a // c\n AS x FROM t", new SubQuery("t", List.of("a // c\r AS x"), null).toSql(NamingPolicy.NO_CHANGE));

            // Also inside the item, or MySQL would read only the first name.
            assertEquals("SELECT first_name # c\n+ last_name AS x FROM t",
                    new SubQuery("t", List.of("firstName # c\n + lastName AS x"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name # c d\n+ last_name + age FROM t",
                    new SubQuery("t", List.of("firstName # c d\r\n + lastName\n + age"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("unit_price # net\n+ shipping_fee = 1", new Equal("unitPrice # net\n + shippingFee", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM tab_name # c\nx", new SubQuery("tabName # c\n x", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionSubqueryCanShadowEntityAlias() {
            final String local = "(SELECT p.emailAddress FROM audit p) AS localEmail";
            final String correlated = "(SELECT p.emailAddress FROM audit a) AS outerEmail";
            assertEquals("SELECT (SELECT p.email_address FROM audit p) AS localEmail, (SELECT p.EMAIL FROM audit a) AS outerEmail FROM person p",
                    new SubQuery(PersonEntity.class, List.of(local, correlated), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionLineCommentsDoNotHideFollowingSql() {
            for (final String end : List.of("", "\n", "\r", "\r\n")) {
                assertEquals("SELECT first_name AS x // note\n, id FROM t",
                        new SubQuery("t", List.of("firstName AS x // note" + end, "id"), null).toSql(NamingPolicy.SNAKE_CASE));
            }
            for (final String comment : List.of("// note", "# note")) {
                final String expression = "firstName " + comment + "\n+ lastName AS x";
                assertEquals("SELECT first_name " + comment + "\n+ last_name AS x, id FROM t",
                        new SubQuery("t", List.of(expression, "id"), null).toSql(NamingPolicy.SNAKE_CASE));
                final String alias = "firstName " + comment + " AS abc\n AS x";
                assertEquals("SELECT first_name " + comment + " AS abc\n AS x, id FROM t",
                        new SubQuery("t", List.of(alias, "id"), null).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("SELECT " + alias + ", id FROM t", new SubQuery("t", List.of(alias, "id"), null).toSql(NamingPolicy.NO_CHANGE));
            }
            assertEquals("SELECT 'https://host' AS url, id FROM t",
                    new SubQuery("t", List.of("'https://host' AS url", "id"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        // '#' is an operator on PostgreSQL and "//" on DuckDB. On the last line nothing shows that they start a comment.
        @Test
        void testAliasBehindAnOperatorThatCanStartAComment() {
            final Map<String, String> expected = new LinkedHashMap<>();
            expected.put("flagBits # userMask AS maskedFlags", "flag_bits # user_mask AS maskedFlags\n");
            expected.put("flagBits # userMask as maskedFlags\n", "flag_bits # user_mask AS maskedFlags\n");
            expected.put("(flagBits # 1) AS maskedFlags", "(flag_bits # 1) AS maskedFlags\n");
            expected.put("totalQty // unitQty AS avgQty", "total_qty // unit_qty AS avgQty\n");
            expected.put("totalQty // unitQty\n + taxRate // baseRate AS allRates", "total_qty // unit_qty\n + tax_rate // base_rate AS allRates\n");
            // An alias on a later line still comes first, and text behind the alias is not an alias.
            expected.put("flagBits # note AS hidden\n + userMask AS shownName", "flag_bits # note AS hidden\n+ user_mask AS shownName");
            expected.put("firstName AS fN // my AS note", "first_name AS fN // my AS note\n");
            expected.forEach((item, sql) -> assertEquals("SELECT " + sql + ", id FROM t",
                    new SubQuery("t", List.of(item, "id"), null).toSql(NamingPolicy.SNAKE_CASE), item));
            assertEquals("SELECT flagBits # userMask AS maskedFlags\n, totalQty // unitQty AS avgQty\n FROM t",
                    new SubQuery("t", List.of("flagBits # userMask AS maskedFlags", "totalQty // unitQty AS avgQty"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 1 // EMAIL AS mailPart\n, id FROM person p",
                    new SubQuery(PersonEntity.class, List.of("1 // emailAddress AS mailPart", "id"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] end {0}")
        @ValueSource(strings = { "\n", "\r", "\r\n" })
        void testOperatorAliasCanWrapWithoutRenamingOrExposingCommentText(final String end) {
            for (final String operator : List.of("#", "//")) {
                final String item = "totalQty " + operator + " unitQty AS" + end + "  maskedFlags";
                assertEquals("SELECT total_qty " + operator + " unit_qty AS" + end + "  maskedFlags\n, id FROM t",
                        new SubQuery("t", List.of(item, "id"), null).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals("SELECT " + item + "\n, id FROM t", new SubQuery("t", List.of(item, "id"), null).toSql(NamingPolicy.NO_CHANGE));
            }
            for (final String hash : List.of("#note", " #note", "# note")) {
                final String item = "firstName" + hash + " AS hidden" + end + " AS shownName";
                for (final NamingPolicy policy : List.of(NamingPolicy.SNAKE_CASE, NamingPolicy.NO_CHANGE)) {
                    final String sql = new SubQuery("t", List.of(item, "id"), null).toSql(policy);
                    assertTrue(sql.contains(hash + " AS hidden"), sql);
                    assertTrue(sql.endsWith("\n AS shownName, id FROM t"), sql);
                }
            }
        }

        @Test
        void testNamesAfterTheDuckDbDivisionAreConverted() {
            final Map<String, String> expected = new LinkedHashMap<>();
            expected.put("totalQty // unitQty", "total_qty // unit_qty\n");
            expected.put("totalQty // max(unitQty) + 'unitQty'", "total_qty // max(unit_qty) + 'unitQty'\n");
            expected.put("totalQty // \"unitQty\" * taxRate", "total_qty // \"unitQty\" * tax_rate\n");
            for (final String end : List.of("\n", "\r\n", "\r")) {
                expected.put("totalQty // unitQty" + end + " + taxRate", "total_qty // unit_qty" + end + " + tax_rate");
            }
            // An open quote, another comment or an escape could go on after the line, so this text is copied.
            for (final String note : List.of("isn't unitQty", "unitQty -- itemNote", "unitQty /* itemNote */", "unitQty */ itemNote", "unitQty # itemNote",
                    "$1 unitQty", "'it\\'s' unitQty")) {
                expected.put("totalQty // " + note, "total_qty // " + note + "\n");
            }
            expected.forEach((item, sql) -> assertEquals("SELECT " + sql + ", id FROM t",
                    new SubQuery("t", List.of(item, "id"), null).toSql(NamingPolicy.SNAKE_CASE), item));
        }

        @Test
        void testStructuredTableAliasesRemainSeparateFromTheName() {
            final SubQuery simple = new SubQuery("customerOrder o", "o.firstName", new Equal("o.orderId", 42));
            assertEquals("SELECT o.first_name FROM customer_order o WHERE o.order_id = 42", simple.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT o.firstName FROM customerOrder o WHERE o.orderId = 42", simple.toString());

            final SubQuery qualified = new SubQuery("mySchema.userRole AS userAlias", "userAlias.roleId", null);
            assertEquals("SELECT user_alias.role_id FROM my_schema.user_role AS user_alias", qualified.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT u.user_id FROM #user_info AS u", new SubQuery("#userInfo AS u", "u.userId", null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT u.user_id FROM ##user_info u", new SubQuery("##userInfo u", "u.userId", null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM customer_order WHERE active = true",
                    new SubQuery("customerOrder -- note", "id", new Equal("active", true)).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testClosedBlockCommentIsNotAnAlias() {
            final String item = "expr /* AS fake */ AS real";
            assertEquals("SELECT " + item + " FROM t", new SubQuery("t", List.of(item), null).toSql(NamingPolicy.NO_CHANGE));
        }

        @ParameterizedTest(name = "[{index}] name {0}")
        @ValueSource(strings = { "[?:x ]]  as  foo]", "[:x' AS foo]", "[? -- comment]" })
        void testQualifiedBracketNamesKeepMarkerTextAcrossWhitespaceAndComments(final String name) {
            for (final String separator : List.of(" ", " /* gap */ ", " -- gap\n ")) {
                final String projection = "t." + separator + name + " AS outputAlias";
                assertEquals("SELECT t. " + name + " AS outputAlias FROM t", new SubQuery("t", projection, null).toSql(NamingPolicy.SNAKE_CASE), projection);
            }
        }

        @ParameterizedTest(name = "[{index}] SQL {0}")
        @ValueSource(strings = { "\uD835\uDC00[']  as  b']", "[:\u2160, ']  as  b']", "[:$x]]  as  b]" })
        void testSubscriptAliasesRespectUnicodeIdentifierBoundaries(final String item) {
            assertEquals("SELECT " + item + " AS outputAlias FROM t", new SubQuery("t", item + " AS outputAlias", null).toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testTrailingHashIsACommentToken() {
            assertEquals("SELECT firstName#\n FROM t", new SubQuery("t", List.of("firstName#"), null).toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testBracketQuotedIdentifiersWithEscapedClosingBrackets() {
            assertEquals("SELECT [a]]  AS  b] FROM t", new SubQuery("t", List.of("[a]]  AS  b]"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT [a]]b] myAlias FROM t", new SubQuery("t", List.of("[a]]b] myAlias"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT [a]] /*x*/] + first_name FROM t", new SubQuery("t", List.of("[a]] /*x*/] + firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testGluedSubscriptsSkipQuotedBracketsAndComments() {
            final String subscript = "[myIndex /* outside /* inner */ ] AS wrong */ ]";
            assertEquals("SELECT my_tags" + subscript + " + camel_case AS ok FROM t",
                    new SubQuery("t", List.of("myTags" + subscript + " + camelCase AS ok"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT my_tags[1]" + subscript + " + camel_case AS ok FROM t",
                    new SubQuery("t", List.of("myTags[1]" + subscript + " + camelCase AS ok"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT matrix[[1], $$] AS wrong$$] + first_name AS ok FROM t",
                    new SubQuery("t", List.of("matrix[[1], $$] AS wrong$$] + firstName AS ok"), null).toSql(NamingPolicy.SNAKE_CASE));

            assertEquals("SELECT ARRAY[']'] AS myAlias FROM t", new SubQuery("t", List.of("ARRAY[']'] AS myAlias"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT ARRAY[']/*x*/'] + first_name FROM t",
                    new SubQuery("t", List.of("ARRAY[']/*x*/'] + firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
            // QueryUtil.terminateLineComment is dialect-agnostic/fail-closed on "--", so it appends '\n',
            // while SubQuery itself still converts firstName -> first_name instead of treating it as commented out.
            assertEquals("SELECT ARRAY[']--'] + first_name\n FROM t",
                    new SubQuery("t", List.of("ARRAY[']--'] + firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testCommaSeparatedAliasesApplyMappingsToEveryColumn() {
            final SubQuery query = new SubQuery("people", "firstName AS givenName, lastName AS familyName", new Equal("active", true));
            final SubQuery separate = new SubQuery("people", List.of("firstName AS givenName", "lastName AS familyName"), new Equal("active", true));
            assertEquals(separate.selectPropNames(), query.selectPropNames());
            assertEquals(separate, query);
            assertEquals("SELECT first_name AS givenName, last_name AS familyName FROM people WHERE active = true", query.toSql(NamingPolicy.SNAKE_CASE));
            final var statement = Dsl.PSC.select("id").from("accounts").where(new InSubQuery(List.of("firstName", "lastName"), query)).build();
            assertEquals(
                    "SELECT id FROM accounts WHERE (first_name, last_name) IN (SELECT first_name AS givenName, last_name AS familyName FROM people WHERE active = ?)",
                    statement.query());
            assertEquals(List.of(true), statement.parameters());
            assertThrows(IllegalArgumentException.class, () -> new Equal("name", query));
        }

        @Test
        void testJsonPathsAndDollarSignsPreserveProjectionWidth() {
            for (final String item : List.of("JSON_VALUE(payload, '$.firstName')", "JSON_VALUE(payload, '$[1]')", "'$5,000'", "unit$price", "'$$'", "'$tag$'",
                    "CONCAT('$$', firstName)", "q'[it's $$]'", "ARRAY['$$', 1]", "firstName /* $$ */", "firstName /* \\' */")) {
                final String first = item + " AS displayName";
                final SubQuery query = new SubQuery("people", first + ", lastName AS familyName", null);
                assertEquals(List.of(first, "lastName AS familyName"), query.selectPropNames(), item);
                assertTrue(query.toSql(NamingPolicy.SNAKE_CASE).endsWith(", last_name AS familyName FROM people"));
                assertThrows(IllegalArgumentException.class, () -> new Equal("id", query));
                assertSame(query, new InSubQuery(List.of("firstName", "lastName"), query).subQuery());
            }

            // If an actual dollar quote appears after a comma, keep the original projection intact.
            final String ambiguous = "firstName, $tag$a, b$tag$ AS displayName";
            assertEquals(List.of(ambiguous), new SubQuery("people", ambiguous, null).selectPropNames());
        }

        @Test
        void testLineCommentEndsAtLoneCarriageReturnBeforeAliasKeyword() throws Exception {
            // A "--" comment ends at a lone '\r' as well as at '\n' (as the query builders split lines), so the AS after it is
            // the item's top-level alias keyword; earlier the scan ran on to '\n' and missed it.
            assertEquals(15, aliasKeywordIndex("firstName -- c\rAS x"));
            assertEquals(15, aliasKeywordIndex("firstName -- c\nAS x"));
            assertEquals(16, aliasKeywordIndex("firstName -- c\r\nAS x"));
            // An AS inside the comment itself is still text.
            assertEquals(-1, aliasKeywordIndex("firstName -- c AS x"));

            final String sql = new SubQuery("t", List.of("firstName -- c\rAS x"), (Condition) null).toSql(NamingPolicy.NO_CHANGE);
            assertEquals("SELECT firstName -- c\n AS x FROM t", sql);
        }

        @Test
        void testProjectionListsKeepInternalCommasAndRejectMissingItems() {
            for (final String expression : List.of("COALESCE(firstName, 'a,b')", "ARRAY[1, 2]", "displayName /* a, b */", "[a,b]", "\"a,b\"",
                    "#{val, jdbcType=INTEGER}", "'it''s, here'")) {
                final SubQuery query = new SubQuery("t", List.of(expression + " AS x, lastName AS y", "userId"), null);
                assertEquals(List.of(expression + " AS x", "lastName AS y", "userId"), query.selectPropNames(), expression);
            }
            for (final String invalid : List.of("id,", ",id", "id, ,name", "id, /* missing */, name", "id, -- missing")) {
                assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", invalid, null), invalid);
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(TestEntity.class, List.of(invalid), null), invalid);
            }
            for (final String uncertain : List.of("$$a, b$$", "$tag$a, b$tag$", "${expression, option}", "'a\\' , b'",
                    "firstName /* a /* b */ , hidden */ AS displayName")) {
                assertEquals(List.of(uncertain), new SubQuery("t", uncertain, null).selectPropNames());
            }
        }

        @ParameterizedTest(name = "[{index}] projection {0}")
        @ValueSource(strings = { "'/*' AS a, '/*' AS b", "'/*' AS a, lastName /* ok */", "firstName -- /*\n, lastName /* ok */",
                "firstName /* a */, lastName /* b */" })
        void testQuotedCommentMarkersDoNotHideProjectionBoundaries(final String projection) {
            final SubQuery query = new SubQuery("t", projection, null);
            assertEquals(2, query.selectPropNames().size(), projection);
            assertThrows(IllegalArgumentException.class, () -> new Equal("id", query), projection);
        }

        @Test
        void testUnicodeIdentifiersNonAsciiSpacesSlashFusionAndUninitializedCondition() {
            // Non-ASCII Unicode camelCase identifiers are converted consistently with QueryUtil/SqlExpression.
            final SubQuery unicodeCol = new SubQuery("users", "caféName", null);
            assertEquals("SELECT café_name FROM users", unicodeCol.toSql(NamingPolicy.SNAKE_CASE));

            // Non-ASCII spaces (\u00A0, \u2007, \u202F) around AS preserve alias splitting and do not treat trailing non-ASCII spaces as an alias.
            final SubQuery nbspAlias = new SubQuery("users", "firstName\u00A0AS\u2007fn", null);
            assertEquals("SELECT first_name AS fn FROM users", nbspAlias.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(new SubQuery("users", "firstName AS   ", null).toSql(NamingPolicy.SNAKE_CASE),
                    new SubQuery("users", "firstName AS\u00A0\u202F", null).toSql(NamingPolicy.SNAKE_CASE));

            // Inlined SqlExpression starting with '/' after '/' inserts a space so it never fuses into H2 '//' comment.
            final SubQuery slashFusion = new SubQuery("SELECT 1/? FROM t", java.util.List.of(SqlExpression.of("/2")));
            assertEquals("SELECT 1/ /2 FROM t", slashFusion.toSql(NamingPolicy.NO_CHANGE));

            // Raw placeholder validation fails closed on MySQL compact dashes (--?) in unrecognized SQL while allowing spaced comments (-- ?).
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SHOW TABLES --?", java.util.List.of()));
            assertEquals("SHOW TABLES -- ?", new SubQuery("SHOW TABLES -- ?", java.util.List.of()).toSql(NamingPolicy.NO_CHANGE));

            // Uninitialized (null-operator) SqlExpression condition is rejected instead of silently dropped.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", "id", new SqlExpression()));
        }

        @Test
        void testPostgresDoubleHashOperatorVsSqlServerGlobalTempTableNames() {
            // PostgreSQL '##' operator (not followed by a temp-table name character) takes the expression path;
            // terminateLineComment still appends '\n' fail-safely under the dialect-agnostic MySQL '#' reading.
            assertEquals("SELECT box_a ## box_b AS dist\n FROM geom",
                    new SubQuery("geom", List.of("boxA ## boxB AS dist"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT box_a ## (box_b)\n FROM geom", new SubQuery("geom", List.of("boxA ## (boxB)"), null).toSql(NamingPolicy.SNAKE_CASE));

            // SQL Server global temp tables ##$tmp, ##@tmp, and ##<supplementary-Unicode> stay on the identifier path
            // (converting firstName -> first_name instead of treating @tmp as a SQL variable or $tmp as a non-identifier token).
            assertEquals("SELECT ##$tmp.first_name FROM t", new SubQuery("t", List.of("##$tmp.firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT ##@tmp.first_name\n FROM t", new SubQuery("t", List.of("##@tmp.firstName"), null).toSql(NamingPolicy.SNAKE_CASE));

            final String convertedSupTemp = QueryUtil.convertIdentifier("##\uD801\uDC00", NamingPolicy.SNAKE_CASE);
            final String supTempSql = new SubQuery("t", List.of("##\uD801\uDC00.firstName"), null).toSql(NamingPolicy.SNAKE_CASE);
            assertEquals("SELECT " + QueryUtil.terminateLineComment(convertedSupTemp + ".first_name") + " FROM t", supTempSql);
            assertTrue(supTempSql.contains(".first_name"), supTempSql);
            assertEquals("SELECT ##\uD801\uDC00.firstName\n FROM t",
                    new SubQuery("t", List.of("##\uD801\uDC00.firstName"), null).toSql(NamingPolicy.NO_CHANGE));

            // Text after the name is not part of the identifier.
            assertEquals("SELECT " + QueryUtil.terminateLineComment(convertedSupTemp + ".a into evil") + " FROM t",
                    new SubQuery("t", List.of("##\uD801\uDC00.a into evil"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testSupplementaryUnicodeIdentifiersInSelectItemsAliasesAndTableReferences() {
            final String sup = "\uD801\uDC00"; // U+10400 DESERET CAPITAL LETTER LONG I (supplementary letter)

            // Bare supplementary-Unicode column name converts via QueryUtil.convertIdentifier.
            final String convertedCol = QueryUtil.convertIdentifier(sup + "Name", NamingPolicy.SNAKE_CASE);
            assertNotEquals(sup + "Name", convertedCol);
            assertEquals("SELECT " + convertedCol + " FROM users", new SubQuery("users", sup + "Name", null).toSql(NamingPolicy.SNAKE_CASE));

            // Implicit alias after a supplementary-Unicode column keeps the alias verbatim (leadingNameEnd walks surrogate pairs).
            assertEquals("SELECT " + QueryUtil.convertIdentifier(sup + "col", NamingPolicy.SNAKE_CASE) + " myAlias FROM users",
                    new SubQuery("users", List.of(sup + "col myAlias"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Implicit alias beginning with a supplementary-Unicode letter stays verbatim (isBareName walks surrogate pairs).
            assertEquals("SELECT first_name " + sup + "Alias FROM users",
                    new SubQuery("users", List.of("firstName " + sup + "Alias"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Table reference with supplementary-Unicode SQL Server temp-table name preserves space before its alias.
            assertEquals("SELECT id FROM " + QueryUtil.convertIdentifier("#a" + sup + "tmp", NamingPolicy.SNAKE_CASE) + " user_alias",
                    new SubQuery("#a" + sup + "tmp userAlias", "id", null).toSql(NamingPolicy.SNAKE_CASE));
            final String convertedSupTableRef = QueryUtil.convertIdentifier("#" + sup + "tmp", NamingPolicy.SNAKE_CASE) + " user_alias";
            assertEquals("SELECT id FROM " + QueryUtil.terminateLineComment(convertedSupTableRef),
                    new SubQuery("#" + sup + "tmp userAlias", "id", null).toSql(NamingPolicy.SNAKE_CASE));
        }

        // '#' is XOR in PostgreSQL and starts a comment in MySQL, so the text from it on stays in one item. The items before it
        // keep their own @Column mapping and alias.
        @Test
        void testHashOperatorKeepsTheMappingOfTheColumnsBeforeIt() {
            assertEquals("SELECT email_col, flag_bits#1, last_name ln\n FROM users u",
                    new SubQuery(MappedEmailEntity.class, "emailAddress, flagBits#1, lastName ln", null).toSql(NamingPolicy.SNAKE_CASE));

            final SubQuery aliased = new SubQuery(MappedEmailEntity.class, "emailAddress AS mail, flagBits # 1", null);
            assertEquals(List.of("emailAddress AS mail", "flagBits # 1"), aliased.selectPropNames());
            final SubQuery withTail = new SubQuery(MappedEmailEntity.class, "id AS x, flagBits # 1, lastName AS y", null);
            assertEquals(List.of("id AS x", "flagBits # 1, lastName AS y"), withTail.selectPropNames());
            final Dsl postgres = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build());
            assertEquals("SELECT id FROM t WHERE EXISTS (SELECT id AS x, flag_bits # 1, last_name AS y FROM users u\n)",
                    postgres.select("id").from("t").where(Filters.exists(withTail)).build().query());
        }

        // An index hint in the @Table alias is rendered after the table name, but only the identifier "a" qualifies columns,
        // so "a.fullName" still resolves to its mapped column.
        @Test
        void testSubQueryQualifiesMappedColumnsOfHintedAlias() {
            assertEquals("SELECT a.id, a.archived_name FROM profile a USE INDEX (i) WHERE id = 1",
                    Filters.subQuery(HintedAliasProfile.class, List.of("a.id", "a.fullName"), Filters.eq("id", 1)).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionConvertsColumnsAfterSpacedQualifiers() {
            assertEquals("SELECT a. first_name FROM u", new SubQuery("u", List.of("a. firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT a .first_name FROM u", new SubQuery("u", List.of("a .firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionMapsQualifiedAndCommentedEntityProperties() {
            assertEquals("SELECT u.email_col FROM users u",
                    new SubQuery(MappedEmailEntity.class, List.of("u . emailAddress"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT email_col AS em FROM users u",
                    new SubQuery(MappedEmailEntity.class, List.of("emailAddress /* note */ AS em"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionAvoidsExtraSpaceBeforeLeadingAs() {
            assertEquals("SELECT AS foo FROM u", new SubQuery("u", List.of(" AS foo"), null).toSql(NamingPolicy.NO_CHANGE));
        }

        // The query builders take AS as the alias keyword at any word boundary, not only between spaces.
        @Test
        void testExplicitAliasGluedToAsIsKept() {
            for (final String[] item : new String[][] { { "COUNT(*)AS firstTotal", "COUNT(*) AS firstTotal" },
                    { "(price)as unitPrice", "(price) AS unitPrice" }, { "\"firstName\"AS fName", "\"firstName\" AS fName" },
                    { "[firstName]AS fName", "[firstName] AS fName" }, { "firstName AS[fName]", "first_name AS [fName]" },
                    { "firstName AS\"fName\"", "first_name AS \"fName\"" }, { "firstName/* c */AS fName", "first_name AS fName" },
                    { "'it\\'s as x'AS firstTotal", "'it\\'s as x' AS firstTotal" } }) {
                assertEquals("SELECT " + item[1] + " FROM t", new SubQuery("t", List.of(item[0]), null).toSql(NamingPolicy.SNAKE_CASE), item[0]);
            }

            // An "as" inside a name, a qualified name, a cast type or a marker is not the keyword.
            for (final String[] item : new String[][] { { "p.as", "p.as" }, { "a.as firstB", "a.as firstB" }, { "CAST(x AS type)", "CAST(x AS type)" },
                    { "x + :as + firstB", "x + :as + first_b" }, { "x + #{as} + firstB", "x + #{as} + first_b" }, { "x + @as + firstB", "x + @as + first_b" },
                    { "x + #as + firstB", "x + #as + first_b\n" }, { "x AS#b", "x AS#b\n" }, { "x AS@b", "x AS@b" } }) {
                assertEquals("SELECT " + item[1] + " FROM t", new SubQuery("t", List.of(item[0]), null).toSql(NamingPolicy.SNAKE_CASE), item[0]);
            }
        }

        @Test
        void testSelectAliasesIgnoreEscapedQuotesInPrefixedStringLiterals() {
            final String item = "COALESCE(E'it\\'s AS hidden', firstName) AS label";
            assertEquals("SELECT " + item + " FROM person", new SubQuery("person", List.of(item), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT p.unknown_name FROM person p",
                    new SubQuery(PersonEntity.class, List.of("p.unknownName"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testToSqlConvertsOnlyTheIdentifierOfAnAliasedOrExpressionSelectItem() {
            // Explicit alias: the expression is converted, the alias is kept verbatim (entity-class and entity-name constructors).
            assertEquals("SELECT first_name AS fn FROM person p",
                    new SubQuery(PersonEntity.class, List.of("firstName AS fn"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name AS fn FROM person", new SubQuery("person", List.of("firstName AS fn"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name AS fn FROM person", new SubQuery("person", List.of("firstName as fn"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Implicit alias.
            assertEquals("SELECT first_name fn FROM person p", new SubQuery(PersonEntity.class, List.of("firstName fn"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name fn FROM person", new SubQuery("person", List.of("firstName fn"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Expressions: identifiers converted, keywords and function names left alone, an AS inside a call is not an alias.
            assertEquals("SELECT COUNT(*) AS cnt FROM person p",
                    new SubQuery(PersonEntity.class, List.of("COUNT(*) AS cnt"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT COUNT(*) AS cnt FROM person", new SubQuery("person", List.of("COUNT(*) AS cnt"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT CAST(first_name AS CHAR) AS fn, 'x AS y' AS lit FROM person",
                    new SubQuery("person", List.of("CAST(firstName AS CHAR) AS fn", "'x AS y' AS lit"), null).toSql(NamingPolicy.SNAKE_CASE));

            // A keyword-headed item is not an implicit alias, a hyphenated expression keeps its operator, padding is trimmed.
            assertEquals("SELECT DISTINCT user_id FROM orders", new SubQuery("orders", List.of("DISTINCT userId"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT ALL user_id FROM orders", new SubQuery("orders", List.of("ALL userId"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT price-tax AS net FROM t", new SubQuery("t", List.of("price-tax AS net"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name, last_name FROM t", new SubQuery("t", List.of(" firstName ", "lastName "), null).toSql(NamingPolicy.SNAKE_CASE));

            // An explicit column mapping applies to the aliased property.
            assertEquals("SELECT EMAIL AS em, EMAIL em FROM person p",
                    new SubQuery(PersonEntity.class, List.of("emailAddress AS em", "emailAddress em"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Plain names and function calls render as before.
            assertEquals("SELECT first_name, max(first_name), p.last_name, EMAIL FROM person p",
                    new SubQuery(PersonEntity.class, List.of("firstName", "max(firstName)", "p.lastName", "emailAddress"), null)
                            .toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT firstName AS fn, COUNT(*) AS cnt, firstName fn FROM person",
                    new SubQuery("person", List.of("firstName AS fn", "COUNT(*) AS cnt", "firstName fn"), null).toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToSqlKeepsQuotedIdentifiersVerbatim() {
            final SubQuery quoted = new SubQuery("\"UserAccount\"", "\"firstName\"", Filters.equal("\"isActive\"", true));
            assertEquals("SELECT \"firstName\" FROM \"UserAccount\" WHERE \"isActive\" = true", quoted.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT [FirstName] FROM `UserAccount`",
                    new SubQuery("`UserAccount`", "[FirstName]", (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("\"UserAccount\" = 1", Filters.equal("\"UserAccount\"", 1).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("`FirstName` BETWEEN 1 AND 2", Filters.between("`FirstName`", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
            // unquoted names are still converted
            assertEquals("SELECT first_name FROM user_account", new SubQuery("userAccount", "firstName", (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
        }

        // A mapped column is prefixed with the entity's table alias only when the mapping is an unqualified name, as the
        // builders decide it (ColumnInfo.isUnqualified()): a quoted name containing a dot is still prefixed, while an
        // expression mapping is never prefixed ("p.COALESCE(...)" would be invalid SQL).
        @Test
        void testToSqlQualifiesMappedColumnOnlyWhenItIsAnUnqualifiedName() {
            for (final NamingPolicy policy : new NamingPolicy[] { NamingPolicy.SNAKE_CASE, NamingPolicy.NO_CHANGE }) {
                assertEquals("SELECT p.\"a.b\" FROM person p", new SubQuery(MappedColumnEntity.class, List.of("p.dotted"), null).toSql(policy));
                assertEquals("SELECT max(p.\"a.b\") FROM person p", new SubQuery(MappedColumnEntity.class, List.of("max(p.dotted)"), null).toSql(policy));
                assertEquals("SELECT COALESCE(x, 'N') FROM person p", new SubQuery(MappedColumnEntity.class, List.of("p.expr"), null).toSql(policy));
                assertEquals("SELECT max(COALESCE(x, 'N')) AS m FROM person p",
                        new SubQuery(MappedColumnEntity.class, List.of("max(p.expr) AS m"), null).toSql(policy));
            }
        }

        @Test
        void testToSqlSelectItemCommentAndMalformedInput() {
            // A line comment in the projected expression keeps the line break that ends it, so it cannot swallow the alias.
            assertEquals("SELECT firstName -- c\n AS x FROM t", new SubQuery("t", List.of("firstName -- c\nAS x"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT first_name AS fn -- c\n FROM t", new SubQuery("t", List.of("firstName AS fn -- c"), null).toSql(NamingPolicy.SNAKE_CASE));

            // An unquoted '#' still counts as a comment token, so a SQL Server temp-table name stays one identifier.
            assertEquals("SELECT #temp.col AS t FROM t", new SubQuery("t", List.of("#temp.col AS t"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT #temp.col FROM t", new SubQuery("t", List.of("#temp.col"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Not an alias split.
            assertEquals("SELECT class_name AS cls FROM t", new SubQuery("t", List.of("className AS cls"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name ASx FROM t", new SubQuery("t", List.of("firstName ASx"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name AS FROM t", new SubQuery("t", List.of("firstName AS"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT 'abc AS x FROM t", new SubQuery("t", List.of("'abc AS x"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT [abc AS x FROM t", new SubQuery("t", List.of("[abc AS x"), null).toSql(NamingPolicy.SNAKE_CASE));

            // An unterminated quote is scanned like unquoted text, so its '#' counts and the item takes the comment path, which
            // renders it like SqlExpression.toSql: the unterminated literal is copied as written.
            assertEquals("SELECT 'unterminated # firstName FROM t",
                    new SubQuery("t", List.of("'unterminated # firstName"), null).toSql(NamingPolicy.SNAKE_CASE));

            // Malformed items render without an exception under every policy, KEBAB_CASE included.
            for (final String item : List.of("'abc AS x", "\"abc AS x", "[abc AS x", " AS x", "x AS ", "'C:\\' || firstName AS p", "E'abc\\' AS x", "e'\\",
                    "ids[1 x", "a\"b x", "t.[c d x", "[a]b c", "$$ x")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertNotNull(new SubQuery("t", List.of(item), null).toSql(policy), item + " / " + policy);
                    assertNotNull(new SubQuery(PersonEntity.class, List.of(item), null).toSql(policy), item + " / " + policy);
                }
            }

            // MyBatis binds "#{a--b}" as one marker while every reading of the text as written takes its "--" for a comment,
            // so such a marker is rejected at construction (see QueryUtil.hasAmbiguousMyBatisMarker).
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("#{a--b} AS x"), null));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(PersonEntity.class, List.of("#{a--b} AS x"), null));

            // An unclosed block comment would swallow FROM and every later clause, so it is rejected at construction.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("/* c AS x"), null));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(PersonEntity.class, List.of("/* c AS x"), null));
        }

        // Regression: the alias scans did not know dollar-quoted strings, so "$$foo  as  bar$$" was split at the "as" inside the
        // literal and rendered as "$$foo AS bar$$" even under NO_CHANGE, changing the selected value; the shared expression
        // rendering also collapsed its whitespace ("$$a  b$$" became "$$a b$$").
        @Test
        void testToSqlSelectItemKeepsDollarQuotedStringsAsWritten() {
            for (final NamingPolicy policy : new NamingPolicy[] { NamingPolicy.NO_CHANGE, NamingPolicy.SNAKE_CASE }) {
                assertEquals("SELECT $$foo  as  bar$$ FROM t", new SubQuery("t", List.of("$$foo  as  bar$$"), null).toSql(policy));
                assertEquals("SELECT $q$foo  as  bar$q$ FROM t", new SubQuery("t", List.of("$q$foo  as  bar$q$"), null).toSql(policy));
                // No implicit alias inside the string, and an alias after it is still one.
                assertEquals("SELECT $$a  b$$ FROM t", new SubQuery("t", List.of("$$a  b$$"), null).toSql(policy));
                assertEquals("SELECT $$foo as bar$$ AS x FROM t", new SubQuery("t", List.of("$$foo as bar$$ AS x"), null).toSql(policy));
                assertEquals("SELECT upper($$a  as  b$$) AS x FROM t", new SubQuery("t", List.of("upper($$a  as  b$$) AS x"), null).toSql(policy));
                // A comment opener inside the string does not select the identifier path, which converted the whole item; the
                // trailing line feed covers a server without dollar quotes, which reads "-- b$$" as a comment.
                assertEquals("SELECT $$a -- b$$\n FROM t", new SubQuery("t", List.of("$$a -- b$$"), null).toSql(policy));
                assertEquals("SELECT $$a  b$$ FROM person p", new SubQuery(PersonEntity.class, List.of("$$a  b$$"), null).toSql(policy));
            }

            assertEquals("SELECT $$foo  as  bar$$ AS X FROM T",
                    new SubQuery("t", List.of("$$foo  as  bar$$ AS X"), null).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
        }

        @ParameterizedTest(name = "[{index}] projection: {0}")
        @MethodSource("selectItemRenderings")
        void testToSqlSelectItemRendersLikeBuilderUnderEveryNamingPolicy(final String item, final String snake, final String camel, final String screaming,
                final String upperCamel, final String noChange) {
            final String[] expected = { snake, camel, screaming, upperCamel, noChange };
            final String[] entityNameFrom = { "person", "person", "PERSON", "Person", "person" };

            for (int i = 0; i < SELECT_ITEM_POLICIES.length; i++) {
                final NamingPolicy policy = SELECT_ITEM_POLICIES[i];

                assertEquals("SELECT " + expected[i] + " FROM " + entityNameFrom[i], new SubQuery("person", List.of(item), null).toSql(policy),
                        item + " / " + policy);
                assertEquals("SELECT " + expected[i] + " FROM person p", new SubQuery(PersonEntity.class, List.of(item), null).toSql(policy),
                        item + " / " + policy);
            }
        }

        @ParameterizedTest(name = "[{index}] projection: {0}")
        @MethodSource("mappedSelectItemRenderings")
        void testToSqlSelectItemResolvesColumnMappingInsideExpressions(final String item, final String snake, final String camel, final String screaming,
                final String upperCamel, final String noChange) {
            final String[] expected = { snake, camel, screaming, upperCamel, noChange };

            for (int i = 0; i < SELECT_ITEM_POLICIES.length; i++) {
                assertEquals("SELECT " + expected[i] + " FROM person p", new SubQuery(PersonEntity.class, List.of(item), null).toSql(SELECT_ITEM_POLICIES[i]),
                        item + " / " + SELECT_ITEM_POLICIES[i]);
            }
        }

        @ParameterizedTest(name = "[{index}] projection: {0}")
        @MethodSource("kebabCaseSelectItemRenderings")
        void testToSqlSelectItemUnderKebabCase(final String item, final String expected) {
            assertEquals("SELECT " + expected + " FROM person", new SubQuery("person", List.of(item), null).toSql(NamingPolicy.KEBAB_CASE), item);
            assertEquals("SELECT " + expected + " FROM person p", new SubQuery(PersonEntity.class, List.of(item), null).toSql(NamingPolicy.KEBAB_CASE), item);
        }

        @Test
        void testToSqlSelectItemWithManyUnclosedBracketsIsLinear() {
            // An unclosed '[' is scanned like unquoted text, so a later comment token still counts (the comment path, rendered
            // like SqlExpression.toSql: the unclosed bracket is copied as written), and without one the item takes the
            // expression path.
            assertEquals("SELECT first_name [ lastName [ # x FROM t",
                    new SubQuery("t", List.of("firstName [ lastName [ # x"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name [ lastName [ x FROM t",
                    new SubQuery("t", List.of("firstName [ lastName [ x"), null).toSql(NamingPolicy.SNAKE_CASE));

            // 2,000,000 unclosed '[': searching to the end for a ']' once per '[' took over 5 s at half this size, the linear
            // scan a few milliseconds.
            final String item = "[".repeat(2_000_000);
            final SubQuery subQuery = new SubQuery("t", List.of(item), null);
            final String sql = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                    () -> subQuery.toSql(NamingPolicy.SNAKE_CASE));

            assertEquals("SELECT " + item + " FROM t", sql);
        }

        @Test
        void testToSqlSelectItemWithTrailingCondition() {
            assertEquals("SELECT distinct first_name FROM account WHERE id = 1",
                    Filters.subQuery("account", List.of("distinct firstName"), Filters.eq("id", 1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT distinct user_id FROM orders", new SubQuery("orders", List.of("distinct userId"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT all user_id FROM orders", new SubQuery("orders", List.of("all userId"), null).toSql(NamingPolicy.SNAKE_CASE));

            // String literal contents are never case-converted.
            assertEquals("SELECT 'lit' AS l FROM ACCOUNT WHERE ID = 1",
                    Filters.subQuery("account", List.of("'lit' AS l"), Filters.eq("id", 1)).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("SELECT 'lit' AS l FROM account WHERE id = 1",
                    Filters.subQuery("account", List.of("'lit' AS l"), Filters.eq("id", 1)).toSql(NamingPolicy.CAMEL_CASE));
            assertEquals("SELECT 'lit' AS l FROM Account WHERE Id = 1",
                    Filters.subQuery("account", List.of("'lit' AS l"), Filters.eq("id", 1)).toSql(NamingPolicy.UPPER_CAMEL_CASE));
        }

        @Test
        void testToSqlSelectListAgreesWithBuilderForAliasedItems() {
            for (final String item : List.of("firstName AS fn", "COUNT(*) AS cnt", "CAST(firstName AS CHAR) AS fn", "'x AS y' AS lit", "max(firstName) AS m")) {
                final String builderSql = com.landawn.abacus.query.Dsl.PSC.select(item).from("person").build().query();

                assertEquals(builderSql, new SubQuery("person", List.of(item), null).toSql(NamingPolicy.SNAKE_CASE), item);
            }

            final List<String> items = List.of("firstName AS fn", "COUNT(*) AS cnt", "CAST(firstName AS CHAR) AS fn", "'x AS y' AS lit", "max(firstName) AS m",
                    "CASE WHEN isActive THEN firstName END AS fn", "unitPrice-taxAmount AS net", "-unitPrice AS neg", "unitPrice::int AS up",
                    "COUNT(DISTINCT firstName) AS c", "'it''s' AS s", "'lit' AS l", "'HelloWorld' AS s", "N'Abc' AS s", "'Item #1' AS s",
                    "CONCAT(firstName, ' -- ', lastName) AS x", "#{firstName} AS x", "CURRENT_TIMESTAMP AS ts", "NULL AS n", "@myVar AS v",
                    "data #> '{a}' AS x", "a ?# b AS x");

            for (final NamingPolicy policy : SELECT_ITEM_POLICIES) {
                final Dsl dsl = Dsl.forDialect(SqlDialect.builder().namingPolicy(policy).sqlPolicy(SqlDialect.SqlPolicy.PARAMETERIZED_SQL).build());

                for (final String item : items) {
                    final String builderSql = dsl.select(item).from("person").build().query();
                    final String subQuerySql = new SubQuery("person", List.of(item), null).toSql(policy);

                    // Only the SELECT lists are compared: a builder keeps the FROM table name as written, SubQuery converts it.
                    assertEquals(builderSql.substring(0, builderSql.lastIndexOf(" FROM ")), subQuerySql.substring(0, subQuerySql.lastIndexOf(" FROM ")),
                            item + " / " + policy);
                }
            }
        }

        @Test
        void testChainedAndMarkerLedSubscriptsPreserveQuotesAliasesAndInteriorComments() throws Exception {
            assertEquals("SELECT matrix[1][']  as  b'] FROM t",
                    new SubQuery("t", List.of("matrix[1][']  as  b']"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT payload['a']['b]'] AS myAlias FROM t",
                    new SubQuery("t", List.of("payload['a']['b]'] AS myAlias"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT payload['a']['b]/*x*/'] + first_name FROM t",
                    new SubQuery("t", List.of("payload['a']['b]/*x*/'] + firstName"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT x[1] [']'] AS myAlias FROM t",
                    new SubQuery("t", List.of("x[1] [']'] AS myAlias"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT ids[1 -- c\n] AS x FROM t", new SubQuery("t", List.of("ids[1 -- c\n] AS x"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));

            assertEquals(18, aliasKeywordIndex("[:id, ']  as  b'] AS myAlias"));
            assertEquals(-1, aliasKeywordIndex("[:"));
            assertEquals(-1, aliasKeywordIndex("ids AS   "));
            final String dollarQuoted = "ids[[$tag$] AS hidden$tag$]] AS visible";
            assertEquals(dollarQuoted.indexOf("AS visible"), aliasKeywordIndex(dollarQuoted));

            assertEquals(-1, aliasKeywordIndex("[:id, ']  as  b']"));
        }

        // The "as" inside the backslash-escaped literal 'it\'s as x' is text, not the alias keyword, so the literal is kept
        // verbatim: the doubled-quote reading leaves a literal unterminated and is discarded, as in the query builders.
        @Test
        void testToSqlKeepsBackslashEscapedLiteralContainingAs() {
            assertEquals("SELECT 'it\\'s as x' AS y FROM u",
                    Filters.subQuery("u", List.of("'it\\'s as x' AS y"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 'it\\'s as x' AS y FROM u",
                    Filters.subQuery("u", List.of("'it\\'s as x' AS y"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT 'it\\'s as x' FROM u", Filters.subQuery("u", List.of("'it\\'s as x'"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 'it\\'s as x' myAlias FROM u",
                    Filters.subQuery("u", List.of("'it\\'s as x' myAlias"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT \"it\\\"s as x\" AS y FROM u",
                    Filters.subQuery("u", List.of("\"it\\\"s as x\" AS y"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("id IN (SELECT 'it\\'s as x' AS y FROM u WHERE a = 1)",
                    Filters.in("id", Filters.subQuery("u", List.of("'it\\'s as x' AS y"), Filters.eq("a", 1))).toString());

            // Standard-SQL readings where the backslash is an ordinary character are unchanged.
            assertEquals("SELECT 'C:\\' AS myPath FROM u", Filters.subQuery("u", List.of("'C:\\' as myPath"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 'C:\\' || ' as b' FROM u",
                    Filters.subQuery("u", List.of("'C:\\' || ' as b'"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 'C:\\' || ' as b' AS lbl FROM u",
                    Filters.subQuery("u", List.of("'C:\\' || ' as b' AS lbl"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT `a\\` AS b FROM u", Filters.subQuery("u", List.of("`a\\` as b"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT CONCAT(first_name, '\\\\') AS fullName FROM u",
                    Filters.subQuery("u", List.of("CONCAT(firstName, '\\\\') AS fullName"), (Condition) null).toSql(NamingPolicy.SNAKE_CASE));
        }

        // A dollar quote that is never closed holds the rest of the item in every reading, so a backslash after it does not
        // discard the alias keyword before it; the item renders like its backslash-free form and like the query builders.
        @Test
        void testToSqlKeepsAliasBeforeUnclosedDollarQuoteWithBackslash() {
            assertEquals("SELECT a AS $$\\x FROM u", Filters.subQuery("u", List.of("a as $$\\x"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT a AS $$x FROM u", Filters.subQuery("u", List.of("a as $$x"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT ] AS $$ \\x.( FROM u", Filters.subQuery("u", List.of("] as $$ \\x.("), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 'it\\'s' AS $$ x FROM u", Filters.subQuery("u", List.of("'it\\'s' as $$ x"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));

            // An unterminated quoted literal still discards its reading.
            assertEquals("SELECT 'it\\'s as x' AS y FROM u",
                    Filters.subQuery("u", List.of("'it\\'s as x' AS y"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
        }

        // Literals inside a subscript follow the same two readings as top-level ones: the doubled-quote reading closes
        // ARRAY['it\'s] at "s]" and finds "as hello", the backslash reading finds "as myAlias"; the readings disagree, so no
        // alias is inferred and the literal is kept verbatim, as the query builders do.
        @Test
        void testToSqlKeepsBackslashEscapedLiteralInsideSubscriptVerbatim() {
            final String item = "ARRAY['it\\'s] as hello', 'it\\'s'] as myAlias";
            assertEquals("SELECT " + item + " FROM u", Filters.subQuery("u", List.of(item), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals(Dsl.PSB.select(item).from("u").build().query(), Filters.subQuery("u", List.of(item), (Condition) null).toSql(NamingPolicy.NO_CHANGE));

            // A reading that leaves a literal inside the subscript unterminated is discarded, as at the top level.
            assertEquals("SELECT ARRAY['it\\'s as x'] AS y FROM u",
                    Filters.subQuery("u", List.of("ARRAY['it\\'s as x'] AS y"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT ARRAY['C:\\', 'a as b'] AS z FROM u",
                    Filters.subQuery("u", List.of("ARRAY['C:\\', 'a as b'] AS z"), (Condition) null).toSql(NamingPolicy.NO_CHANGE));
        }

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
            assertEquals("SELECT first_name " + comment + separator + "AS realAlias FROM t", new SubQuery("t", column, null).toSql(NamingPolicy.SNAKE_CASE));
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
            assertEquals("SELECT " + item + " FROM t", query.toSql(NamingPolicy.SNAKE_CASE));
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
            assertEquals("SELECT my_array[" + index + "] AS userAlias FROM user_log", query.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testUnterminatedQuotedSubscriptKeepsAliasTextInsideTheExpression() {
            final SubQuery query = new SubQuery("t", "myArray['broken AS aliasName]", null);
            assertEquals("SELECT my_array['broken AS aliasName] FROM t", query.toSql(NamingPolicy.SNAKE_CASE));
        }

        /**
         * Select items and their rendering under KEBAB_CASE, which no query builder supports: identifiers are converted, and
         * everything else is kept as under the other policies. None of these items names a property with an explicit column
         * mapping, so both constructors render them alike.
         */
        static Stream<Arguments> kebabCaseSelectItemRenderings() {
            return Stream.of(Arguments.of("firstName", "first-name"), Arguments.of("firstName AS fn", "first-name AS fn"),
                    Arguments.of("firstName fn", "first-name fn"), Arguments.of("COUNT(*) myCount", "COUNT(*) my-count"),
                    Arguments.of("unitPrice::int AS up", "unit-price::int AS up"), Arguments.of("'HelloWorld' AS s", "'HelloWorld' AS s"),
                    Arguments.of("CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP"), Arguments.of("data #- '{a}' AS x", "data #- '{a}' AS x"),
                    Arguments.of("CONCAT([a#b], firstName) AS x", "CONCAT([a#b], first-name) AS x"),
                    Arguments.of("CONCAT(`a--b`, firstName) AS x", "CONCAT(`a--b`, first-name) AS x"),
                    Arguments.of("firstName || 'it''s #1' AS x", "first-name || 'it''s #1' AS x"), Arguments.of("E'it\\'s' aS myAlias", "E'it\\'s' AS myAlias"),
                    Arguments.of("$$HelloWorld$$ AS s", "$$HelloWorld$$ AS s"), Arguments.of("$x AS y", "$x AS y"),
                    Arguments.of("ids[1] myAlias", "ids[1] my-alias"), Arguments.of("firstName AS fn -- c", "first-name AS fn -- c\n"));
        }

        /**
         * Entity-class select items that name the {@code @Column("EMAIL")} property or qualify a property with the table alias
         * {@code p}: the column mapping applies inside expressions too, as in a query builder minus its {@code p.} prefix.
         */
        static Stream<Arguments> mappedSelectItemRenderings() {
            return Stream.of(Arguments.of("emailAddress", "EMAIL", "EMAIL", "EMAIL", "EMAIL", "EMAIL"),
                    Arguments.of("emailAddress em", "EMAIL em", "EMAIL em", "EMAIL em", "EMAIL em", "EMAIL em"),
                    Arguments.of("emailAddress AS em", "EMAIL AS em", "EMAIL AS em", "EMAIL AS em", "EMAIL AS em", "EMAIL AS em"),
                    Arguments.of("max(emailAddress) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m"),
                    Arguments.of("max(emailAddress)", "max(EMAIL)", "max(EMAIL)", "max(EMAIL)", "max(EMAIL)", "max(EMAIL)"),
                    Arguments.of("DISTINCT emailAddress", "DISTINCT EMAIL", "DISTINCT EMAIL", "DISTINCT EMAIL", "DISTINCT EMAIL", "DISTINCT EMAIL"),
                    Arguments.of("emailAddress + 1 AS e", "EMAIL + 1 AS e", "EMAIL + 1 AS e", "EMAIL + 1 AS e", "EMAIL + 1 AS e", "EMAIL + 1 AS e"),
                    Arguments.of("COUNT(DISTINCT emailAddress) AS c", "COUNT(DISTINCT EMAIL) AS c", "COUNT(DISTINCT EMAIL) AS c", "COUNT(DISTINCT EMAIL) AS c",
                            "COUNT(DISTINCT EMAIL) AS c", "COUNT(DISTINCT EMAIL) AS c"),
                    // A user-written table-alias qualifier stays, as in the builders.
                    Arguments.of("p.emailAddress AS em", "p.EMAIL AS em", "p.EMAIL AS em", "p.EMAIL AS em", "p.EMAIL AS em", "p.EMAIL AS em"),
                    Arguments.of("p.emailAddress", "p.EMAIL", "p.EMAIL", "p.EMAIL", "p.EMAIL", "p.EMAIL"),
                    Arguments.of("p.firstName", "p.first_name", "p.firstName", "p.FIRST_NAME", "p.FirstName", "p.firstName"),
                    // The mapped column name itself resolves like the property, as in the builders; converting it would name a column
                    // that does not exist (email, Email).
                    Arguments.of("EMAIL", "EMAIL", "EMAIL", "EMAIL", "EMAIL", "EMAIL"),
                    Arguments.of("EMAIL em", "EMAIL em", "EMAIL em", "EMAIL em", "EMAIL em", "EMAIL em"),
                    Arguments.of("p.EMAIL", "p.EMAIL", "p.EMAIL", "p.EMAIL", "p.EMAIL", "p.EMAIL"),
                    Arguments.of("max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m", "max(EMAIL) AS m"));
        }

        /**
         * Select items and their rendering under SNAKE_CASE, CAMEL_CASE, SCREAMING_SNAKE_CASE, UPPER_CAMEL_CASE and NO_CHANGE.
         * Each expectation is what a query builder renders for the same item, without its table-alias prefix and its automatic
         * {@code AS "..."} label, unless a comment says why that is impossible. None of these items names a property with an
         * explicit column mapping, so both constructors render them alike.
         */
        static Stream<Arguments> selectItemRenderings() {
            return Stream.of(Arguments.of("firstName", "first_name", "firstName", "FIRST_NAME", "FirstName", "firstName"),
                    Arguments.of("firstName AS fn", "first_name AS fn", "firstName AS fn", "FIRST_NAME AS fn", "FirstName AS fn", "firstName AS fn"),
                    Arguments.of("firstName\tAS\tfn", "first_name AS fn", "firstName AS fn", "FIRST_NAME AS fn", "FirstName AS fn", "firstName AS fn"),
                    Arguments.of("firstName\nAS fn", "first_name AS fn", "firstName AS fn", "FIRST_NAME AS fn", "FirstName AS fn", "firstName AS fn"),
                    // An implicit alias is kept as written. A builder converts it like an identifier (FIRST_NAME FN), so parity is impossible here.
                    Arguments.of("firstName fn", "first_name fn", "firstName fn", "FIRST_NAME fn", "FirstName fn", "firstName fn"),
                    Arguments.of("firstName" + (char) 0x3000 + "fn", "first_name fn", "firstName fn", "FIRST_NAME fn", "FirstName fn", "firstName fn"),
                    Arguments.of("acc.firstName fn", "acc.first_name fn", "acc.firstName fn", "ACC.FIRST_NAME fn", "Acc.FirstName fn", "acc.firstName fn"),
                    Arguments.of("[firstName] fName", "[firstName] fName", "[firstName] fName", "[firstName] fName", "[firstName] fName", "[firstName] fName"),
                    Arguments.of("\"FirstName\" fName", "\"FirstName\" fName", "\"FirstName\" fName", "\"FirstName\" fName", "\"FirstName\" fName",
                            "\"FirstName\" fName"),
                    Arguments.of("`firstName` fName", "`firstName` fName", "`firstName` fName", "`firstName` fName", "`firstName` fName", "`firstName` fName"),
                    Arguments.of("t.\"FirstName\" fName", "t.\"FirstName\" fName", "t.\"FirstName\" fName", "T.\"FirstName\" fName", "T.\"FirstName\" fName",
                            "t.\"FirstName\" fName"),
                    // A digit-leading token is kept, as in the builders; the implicit alias is kept as written (a builder converts it).
                    Arguments.of("2faCode x", "2faCode x", "2faCode x", "2faCode x", "2faCode x", "2faCode x"),
                    Arguments.of("COUNT(*)", "COUNT(*)", "COUNT(*)", "COUNT(*)", "COUNT(*)", "COUNT(*)"),
                    // After an expression, a trailing word is converted like an identifier, as in the builders.
                    Arguments.of("COUNT(*) cnt", "COUNT(*) cnt", "COUNT(*) cnt", "COUNT(*) CNT", "COUNT(*) Cnt", "COUNT(*) cnt"),
                    Arguments.of("COUNT(*) AS cnt", "COUNT(*) AS cnt", "COUNT(*) AS cnt", "COUNT(*) AS cnt", "COUNT(*) AS cnt", "COUNT(*) AS cnt"),
                    Arguments.of("CASE WHEN isActive THEN firstName END AS c", "case when is_active then first_name end AS c",
                            "case when isActive then firstName end AS c", "CASE WHEN IS_ACTIVE THEN FIRST_NAME END AS c",
                            "Case When IsActive Then FirstName End AS c", "CASE WHEN isActive THEN firstName END AS c"),
                    Arguments.of("unitPrice + taxAmount AS c", "unit_price + tax_amount AS c", "unitPrice + taxAmount AS c", "UNIT_PRICE + TAX_AMOUNT AS c",
                            "UnitPrice + TaxAmount AS c", "unitPrice + taxAmount AS c"),
                    Arguments.of("price-tax AS net", "price-tax AS net", "price-tax AS net", "PRICE-TAX AS net", "Price-Tax AS net", "price-tax AS net"),
                    Arguments.of("-unitPrice AS neg", "-unit_price AS neg", "-unitPrice AS neg", "-UNIT_PRICE AS neg", "-UnitPrice AS neg",
                            "-unitPrice AS neg"),
                    Arguments.of("CAST(firstName AS CHAR) AS b", "CAST(first_name AS CHAR) AS b", "CAST(firstName AS CHAR) AS b",
                            "CAST(FIRST_NAME AS CHAR) AS b", "CAST(FirstName AS CHAR) AS b", "CAST(firstName AS CHAR) AS b"),
                    Arguments.of("unitPrice::int AS up", "unit_price::int AS up", "unitPrice::int AS up", "UNIT_PRICE::int AS up", "UnitPrice::int AS up",
                            "unitPrice::int AS up"),
                    // String literals, parameter markers and variables are never converted.
                    Arguments.of("'lit' AS s", "'lit' AS s", "'lit' AS s", "'lit' AS s", "'lit' AS s", "'lit' AS s"),
                    Arguments.of("'HelloWorld' AS s", "'HelloWorld' AS s", "'HelloWorld' AS s", "'HelloWorld' AS s", "'HelloWorld' AS s", "'HelloWorld' AS s"),
                    Arguments.of("'HelloWorld'", "'HelloWorld'", "'HelloWorld'", "'HelloWorld'", "'HelloWorld'", "'HelloWorld'"),
                    Arguments.of("N'Abc' AS s", "N'Abc' AS s", "N'Abc' AS s", "N'Abc' AS s", "N'Abc' AS s", "N'Abc' AS s"),
                    Arguments.of("'Item #1' AS s", "'Item #1' AS s", "'Item #1' AS s", "'Item #1' AS s", "'Item #1' AS s", "'Item #1' AS s"),
                    Arguments.of("'it''s' AS s", "'it''s' AS s", "'it''s' AS s", "'it''s' AS s", "'it''s' AS s", "'it''s' AS s"),
                    Arguments.of("CONCAT(firstName, ' -- ', lastName) AS x", "CONCAT(first_name, ' -- ', last_name) AS x",
                            "CONCAT(firstName, ' -- ', lastName) AS x", "CONCAT(FIRST_NAME, ' -- ', LAST_NAME) AS x",
                            "CONCAT(FirstName, ' -- ', LastName) AS x", "CONCAT(firstName, ' -- ', lastName) AS x"),
                    Arguments.of("#{firstName} AS x", "#{firstName} AS x", "#{firstName} AS x", "#{firstName} AS x", "#{firstName} AS x", "#{firstName} AS x"),
                    Arguments.of("@myVar AS v", "@myVar AS v", "@myVar AS v", "@myVar AS v", "@myVar AS v", "@myVar AS v"),
                    Arguments.of(":param AS p", ":param AS p", ":param AS p", ":param AS p", ":param AS p", ":param AS p"),
                    Arguments.of("data #> '{a}' AS x", "data #> '{a}' AS x", "data #> '{a}' AS x", "DATA #> '{a}' AS x", "Data #> '{a}' AS x",
                            "data #> '{a}' AS x"),
                    // "#-" is the JSON delete-path operator, not a comment.
                    Arguments.of("data #- '{a}' AS x", "data #- '{a}' AS x", "data #- '{a}' AS x", "DATA #- '{a}' AS x", "Data #- '{a}' AS x",
                            "data #- '{a}' AS x"),
                    // A comment character inside a delimited identifier or a string literal (doubled escape included) is no comment.
                    Arguments.of("CONCAT([a#b], firstName) AS x", "CONCAT([a#b], first_name) AS x", "CONCAT([a#b], firstName) AS x",
                            "CONCAT([a#b], FIRST_NAME) AS x", "CONCAT([a#b], FirstName) AS x", "CONCAT([a#b], firstName) AS x"),
                    Arguments.of("CONCAT(\"a#b\", firstName) AS x", "CONCAT(\"a#b\", first_name) AS x", "CONCAT(\"a#b\", firstName) AS x",
                            "CONCAT(\"a#b\", FIRST_NAME) AS x", "CONCAT(\"a#b\", FirstName) AS x", "CONCAT(\"a#b\", firstName) AS x"),
                    Arguments.of("CONCAT(`a--b`, firstName) AS x", "CONCAT(`a--b`, first_name) AS x", "CONCAT(`a--b`, firstName) AS x",
                            "CONCAT(`a--b`, FIRST_NAME) AS x", "CONCAT(`a--b`, FirstName) AS x", "CONCAT(`a--b`, firstName) AS x"),
                    Arguments.of("firstName || 'it''s #1' AS x", "first_name || 'it''s #1' AS x", "firstName || 'it''s #1' AS x",
                            "FIRST_NAME || 'it''s #1' AS x", "FirstName || 'it''s #1' AS x", "firstName || 'it''s #1' AS x"),
                    // A PostgreSQL E'...' string honors backslash escapes: the escaped quote neither hides the AS alias nor exposes the '#'.
                    Arguments.of("E'it\\'s' AS label", "E'it\\'s' AS label", "E'it\\'s' AS label", "E'it\\'s' AS label", "E'it\\'s' AS label",
                            "E'it\\'s' AS label"),
                    Arguments.of("E'it\\'s' aS myAlias", "E'it\\'s' AS myAlias", "E'it\\'s' AS myAlias", "E'it\\'s' AS myAlias", "E'it\\'s' AS myAlias",
                            "E'it\\'s' AS myAlias"),
                    Arguments.of("e'it\\'s' AS label", "e'it\\'s' AS label", "e'it\\'s' AS label", "e'it\\'s' AS label", "e'it\\'s' AS label",
                            "e'it\\'s' AS label"),
                    Arguments.of("E'it\\'s #1' || firstName AS x", "E'it\\'s #1' || first_name AS x", "E'it\\'s #1' || firstName AS x",
                            "E'it\\'s #1' || FIRST_NAME AS x", "E'it\\'s #1' || FirstName AS x", "E'it\\'s #1' || firstName AS x"),
                    // A token that does not start with an ASCII letter or '_' is kept as written, as in the builders: a dollar-quoted
                    // string, a '$'-leading or non-ASCII-leading name, a number.
                    Arguments.of("$$HelloWorld$$", "$$HelloWorld$$", "$$HelloWorld$$", "$$HelloWorld$$", "$$HelloWorld$$", "$$HelloWorld$$"),
                    Arguments.of("$$HelloWorld$$ AS s", "$$HelloWorld$$ AS s", "$$HelloWorld$$ AS s", "$$HelloWorld$$ AS s", "$$HelloWorld$$ AS s",
                            "$$HelloWorld$$ AS s"),
                    Arguments.of("$q$Abc$q$ AS s", "$q$Abc$q$ AS s", "$q$Abc$q$ AS s", "$q$Abc$q$ AS s", "$q$Abc$q$ AS s", "$q$Abc$q$ AS s"),
                    Arguments.of("$col", "$col", "$col", "$col", "$col", "$col"), Arguments.of("$x", "$x", "$x", "$x", "$x", "$x"),
                    Arguments.of("$x AS y", "$x AS y", "$x AS y", "$x AS y", "$x AS y", "$x AS y"),
                    Arguments.of("t.$x", "t.$x", "t.$x", "T.$X", "T.$X", "t.$x"),
                    // Non-ASCII Unicode identifier starts follow QueryUtil.isRawIdentifierStart, matching SqlExpression and the query builders.
                    Arguments.of((char) 0xC9 + "tatCivil",
                            com.landawn.abacus.query.QueryUtil.convertIdentifier((char) 0xC9 + "tatCivil", NamingPolicy.SNAKE_CASE),
                            com.landawn.abacus.query.QueryUtil.convertIdentifier((char) 0xC9 + "tatCivil", NamingPolicy.CAMEL_CASE),
                            com.landawn.abacus.query.QueryUtil.convertIdentifier((char) 0xC9 + "tatCivil", NamingPolicy.SCREAMING_SNAKE_CASE),
                            com.landawn.abacus.query.QueryUtil.convertIdentifier((char) 0xC9 + "tatCivil", NamingPolicy.UPPER_CAMEL_CASE),
                            (char) 0xC9 + "tatCivil"),
                    Arguments.of(".5E3", ".5E3", ".5E3", ".5E3", ".5E3", ".5E3"),
                    // A subscript or an array constructor is an expression, so the trailing word is converted, as in the builders.
                    Arguments.of("ids[1] myAlias", "ids[1] my_alias", "ids[1] myAlias", "IDS[1] MY_ALIAS", "Ids[1] MyAlias", "ids[1] myAlias"),
                    Arguments.of("arr[i + 1] myAlias", "arr[i + 1] my_alias", "arr[i + 1] myAlias", "ARR[I + 1] MY_ALIAS", "Arr[I + 1] MyAlias",
                            "arr[i + 1] myAlias"),
                    Arguments.of("matrix[i][j] myAlias", "matrix[i][j] my_alias", "matrix[i][j] myAlias", "MATRIX[I][J] MY_ALIAS", "Matrix[I][J] MyAlias",
                            "matrix[i][j] myAlias"),
                    Arguments.of("ARRAY[1, 2] cnt", "ARRAY[1, 2] cnt", "ARRAY[1, 2] cnt", "ARRAY[1, 2] CNT", "ARRAY[1, 2] Cnt", "ARRAY[1, 2] cnt"),
                    Arguments.of("a\"b\" c", "a\"b\" c", "a\"b\" c", "a\"b\" C", "a\"b\" C", "a\"b\" c"),
                    // A delimited part after a '.' still makes a name, so its implicit alias is kept as written (a builder converts it).
                    Arguments.of("t.[c d] al", "t.[c d] al", "t.[c d] al", "T.[c d] al", "T.[c d] al", "t.[c d] al"),
                    // A SQL keyword head, in any case, modifies the column; it is not the expression of an implicit alias.
                    Arguments.of("DISTINCT firstName", "DISTINCT first_name", "DISTINCT firstName", "DISTINCT FIRST_NAME", "DISTINCT FirstName",
                            "DISTINCT firstName"),
                    Arguments.of("distinct firstName", "distinct first_name", "distinct firstName", "DISTINCT FIRST_NAME", "Distinct FirstName",
                            "distinct firstName"),
                    Arguments.of("ALL firstName", "ALL first_name", "ALL firstName", "ALL FIRST_NAME", "ALL FirstName", "ALL firstName"),
                    Arguments.of("all firstName", "all first_name", "all firstName", "ALL FIRST_NAME", "All FirstName", "all firstName"),
                    Arguments.of("not firstName", "not first_name", "not firstName", "NOT FIRST_NAME", "Not FirstName", "not firstName"),
                    // A recognised keyword is kept with or without an alias.
                    Arguments.of("CURRENT_TIMESTAMP AS ts", "CURRENT_TIMESTAMP AS ts", "CURRENT_TIMESTAMP AS ts", "CURRENT_TIMESTAMP AS ts",
                            "CURRENT_TIMESTAMP AS ts", "CURRENT_TIMESTAMP AS ts"),
                    Arguments.of("CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP"),
                    Arguments.of("NULL AS n", "NULL AS n", "NULL AS n", "NULL AS n", "NULL AS n", "NULL AS n"),
                    // A comment character inside a string literal does not hide the rest of the item from the set-operation gate.
                    Arguments.of("firstName into outfile '/tmp/#f'", "first_name into outfile '/tmp/#f'", "firstName into outfile '/tmp/#f'",
                            "FIRST_NAME INTO OUTFILE '/tmp/#f'", "FirstName Into Outfile '/tmp/#f'", "firstName into outfile '/tmp/#f'"),
                    Arguments.of("'#' into @v", "'#' into @v", "'#' into @v", "'#' INTO @v", "'#' Into @v", "'#' into @v"),
                    // A builder rejects a comment in a select item, so there is no builder rendering to match. The comment is kept and
                    // ended before the FROM clause.
                    Arguments.of("firstName AS fn -- c", "first_name AS fn -- c\n", "firstName AS fn -- c\n", "FIRST_NAME AS fn -- c\n",
                            "FirstName AS fn -- c\n", "firstName AS fn -- c\n"));
        }

        @Test
        void testHashTableReferenceAndLeadingLineBreakBranches() throws Exception {
            // Comment-only tail after a '#'-containing table name yields empty suffix (L974).
            assertEquals("SELECT id FROM #recent_orders", new SubQuery("#recentOrders /* c */", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));

            // CR separator, non-space control char <= ' ', '--' comment with LF/CR, standalone '-'/'/', closed & nested '/*',
            // CR inside '/*', executable comment tail, and '@' in table name.
            assertEquals("SELECT id FROM #recent_orders\no", new SubQuery("#recentOrders\ro", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders o", new SubQuery("#recentOrders \u0007 o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders\no", new SubQuery("#recentOrders -- c\n o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders\no", new SubQuery("#recentOrders -- c\r o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders - o", new SubQuery("#recentOrders - o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders -", new SubQuery("#recentOrders -", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders o", new SubQuery("#recentOrders /* c */ o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders\no", new SubQuery("#recentOrders /* c\r */ o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders / o", new SubQuery("#recentOrders / o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM #recent_orders /", new SubQuery("#recentOrders /", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertTrue(new SubQuery("#recentOrders /*! o */", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE).startsWith("SELECT id FROM #recent_orders"));
            assertTrue(new SubQuery("#recentOrders@1 o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE).startsWith("SELECT id FROM #"));
            assertTrue(new SubQuery("#recentOrders! o", List.of("id"), null).toSql(NamingPolicy.SNAKE_CASE).startsWith("SELECT id FROM "));

            // Deserialized SubQuery holding an unclosed nested block comment in entityName exercises hasLeadingLineBreak's close < 0 fallback (L1018-1019).
            final SubQuery deserializedNested = new SubQuery();
            final Field entityNameField = SubQuery.class.getDeclaredField("entityName");
            entityNameField.setAccessible(true);
            entityNameField.set(deserializedNested, "#recentOrders /* /* */ o");
            final Field propNamesField = SubQuery.class.getDeclaredField("propNames");
            propNamesField.setAccessible(true);
            propNamesField.set(deserializedNested, List.of("id"));
            assertEquals("SELECT id FROM #recent_orders o", deserializedNested.toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testSlashLineAliasSubscriptAndHashProjectionEdgeBranches() throws Exception {
            // Alias after operator, CR gap, quoted '//' alias vs trailing '//' comment alias.
            assertTrue(new SubQuery("t", List.of("totalQty // unitQty AS ratio"), null).toSql(NamingPolicy.SNAKE_CASE)
                    .contains("total_qty // unit_qty AS ratio\n"));
            assertTrue(new SubQuery("t", List.of("a # b AS c"), null).toSql(NamingPolicy.SNAKE_CASE).contains("AS c\n"));
            assertEquals("SELECT a ## b\n AS c FROM t", new SubQuery("t", List.of("a ## b\r AS c"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name AS \"a//b\" FROM t", new SubQuery("t", List.of("firstName AS \"a//b\""), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT first_name AS total // note\n FROM t",
                    new SubQuery("t", List.of("firstName AS total // note"), null).toSql(NamingPolicy.SNAKE_CASE));

            // renderSlashLine: quotes (', ", `), '*', '*/', '/*', '-', '--', and whitespace-only tail after '//'.
            assertTrue(new SubQuery("t", List.of("a // 'x' + firstName"), null).toSql(NamingPolicy.SNAKE_CASE).contains("first_name"));
            assertTrue(new SubQuery("t", List.of("a // \"x\" + firstName"), null).toSql(NamingPolicy.SNAKE_CASE).contains("first_name"));
            assertTrue(new SubQuery("t", List.of("a // `x` + firstName"), null).toSql(NamingPolicy.SNAKE_CASE).contains("first_name"));
            assertTrue(new SubQuery("t", List.of("a // firstName * 2"), null).toSql(NamingPolicy.SNAKE_CASE).contains("first_name * 2"));
            assertTrue(new SubQuery("t", List.of("a // firstName *"), null).toSql(NamingPolicy.SNAKE_CASE).contains("first_name *"));
            assertTrue(new SubQuery("t", List.of("a // firstName */"), null).toSql(NamingPolicy.SNAKE_CASE).contains("firstName */"));
            assertTrue(new SubQuery("t", List.of("a // /* c */ firstName"), null).toSql(NamingPolicy.SNAKE_CASE).contains("/* c */ firstName"));
            assertTrue(new SubQuery("t", List.of("a // firstName - 1"), null).toSql(NamingPolicy.SNAKE_CASE).contains("first_name - 1"));
            assertTrue(new SubQuery("t", List.of("a // firstName -- c"), null).toSql(NamingPolicy.SNAKE_CASE).contains("firstName -- c"));
            assertTrue(new SubQuery("t", List.of("a //   "), null).toSql(NamingPolicy.SNAKE_CASE).startsWith("SELECT a //"));

            // mappedColumn table-alias guard branches (empty alias, too short, non-dot at alias length, wrong prefix, matching prefix).
            assertEquals("SELECT p.first_name, p., px, q.first_name FROM person p",
                    new SubQuery(PersonEntity.class, List.of("p.firstName", "p.", "px", "q.firstName"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertTrue(new SubQuery(MappedColumnEntity.class, List.of("unmappedCol"), null).toSql(NamingPolicy.SNAKE_CASE)
                    .startsWith("SELECT unmapped_col FROM "));

            // operatorLineStart, findAliasKeyword, isAliasKeywordAt, isGluedSubscript, isMarkerLedSubscript,
            // closingGluedSubscriptIndex, leadingNameEnd, projectionComments, and isDoubleHashNameOrHashChar branches.
            for (final String item : List.of("firstName / 2 AS half", "firstName /* /* c */ */ AS x", "a // b AS\nmyAlias", "a // b AS\n\"quotedAlias\"",
                    "a // b AS\n(expr)", "firstName AS", "as", "$[1]", "#{a}[1]", "_[1]", "a[1]", "a\u0007[1]", "a + [1]", "arr [:_a]", "arr [:a]", "arr [:1]",
                    "arr [?]", "arr [?a]", "arr [?", "arr [1]", "arr[`x`] AS a", "arr['a\\'', `b`] AS x", "arr[1-", "arr[1 -- c", "arr[1/", "arr[$$x$$] AS a",
                    "arr[$$unclosed] AS a", "arr[$x] AS a", "arr[1 - 2 -- c\r] AS a", "arr[1 / 2 /* /* c */ */] AS a", "$col alias", "$$lit$$ alias",
                    "a$b alias", "[a]b alias", "[a [b", "a[1 b[2", "firstName -- c\r", "firstName -- c\n + 1", "firstName - 1", "firstName / 2", "a -", "a /",
                    "a ##", "a ## b", "###", "##_t", "##$t", "##@t", "##\u00E9", "##\u00A0x", "##\u0085x")) {
                assertNotNull(new SubQuery("t", List.of(item), null).toSql(NamingPolicy.SNAKE_CASE), item);
            }

            // Deserialized SubQuery holding unclosed nested block comments in propNames exercises close < 0 fallbacks (L1253, L1446, L1632).
            final SubQuery deserializedProps = new SubQuery();
            final Field entityNameField = SubQuery.class.getDeclaredField("entityName");
            entityNameField.setAccessible(true);
            entityNameField.set(deserializedProps, "t");
            final Field propNamesField = SubQuery.class.getDeclaredField("propNames");
            propNamesField.setAccessible(true);
            propNamesField.set(deserializedProps, List.of("firstName /* /* */ AS x", "arr[1 / 2 /* /* */] AS a"));
            assertNotNull(deserializedProps.toSql(NamingPolicy.SNAKE_CASE));
        }
    }

    @Nested
    class RawBindings {
        @Test
        void testRawBindingConditionsThatCannotBeInlinedAreRejected() {
            final String sql = "SELECT id FROM t WHERE a = ?";

            assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, Arrays.asList(Filters.eq("b", 1))));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, Arrays.asList(new SubQuery("users", Arrays.asList("id"), (Condition) null))));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(sql, Arrays.asList(Filters.QME)));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(sql, Arrays.asList(SqlExpression.of("COALESCE(?, 0)"))));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(sql, Arrays.asList(SqlExpression.of(" "))));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery(sql, Arrays.asList(SqlExpression.of("/* x */"))));

            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, Arrays.asList(Filters.eq("b", 1))));
            assertTrue(e.getMessage().contains("parameters[0]"), e.getMessage());
        }

        // Regression: ParsedSql does not inspect text it does not recognize as a query (DuckDB FROM-first, PIVOT), so its named and
        // MyBatis markers were accepted and then collided with a builder's generated names ("x = :x ... b = :x").
        @Test
        void testRawSubQueryNamedMarkersInUnrecognizedTextAreRejected() {
            for (final String sql : Arrays.asList("FROM u SELECT a WHERE b = :x", "FROM u SELECT a WHERE b=:x", "FROM u SELECT a WHERE b = #{x}",
                    "PIVOT t ON c USING sum(v) WHERE k = :k", "FROM u SELECT a WHERE b = #{ x }", "FROM u SELECT a WHERE b = (:x)",
                    "FROM u SELECT $$:x$$, :real", "FROM u SELECT $q$:x$q$, #{real}")) {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql), sql);
                assertTrue(e.getMessage().contains("named and MyBatis placeholders are not supported"), e.getMessage());
                e = assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, Arrays.asList(1)), sql);
                assertTrue(e.getMessage().contains("named and MyBatis placeholders are not supported"), e.getMessage());
            }

            // A "--" line ended by a lone CR with text after it is ambiguous (MySQL/SQLite/CockroachDB read the text as comment),
            // so ParsedSql rejects it before any marker check, as it does the '#' line.
            for (final String text : List.of("FROM u SELECT a WHERE b = #{x", "'?' + 1 # c\r x", "'?' -- c\r :x")) {
                final IllegalArgumentException cause = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT " + text));
                assertEquals(cause.getMessage(), assertThrows(IllegalArgumentException.class, () -> new SubQuery(text)).getMessage());
            }

            // Still accepted, as in a recognized query: casts, assignment operators, slices, quoted or commented markers,
            // non-name colons, and a ':' glued to a closing quote, bracket or parenthesis.
            for (final String sql : Arrays.asList("FROM u SELECT $$:x$$", "FROM u SELECT $$ :x #{y} $$", "FROM u SELECT $q$:x$q$", "FROM u SELECT a::int",
                    "FROM u SELECT a :: int", "FROM u SELECT STRUCT_PACK(a := 1)", "FROM u SELECT a[1:n]", "FROM u SELECT a WHERE b = ':x' AND c = \"#{y}\"",
                    "FROM u SELECT a -- :x #{y}\n", "FROM u SELECT {'a': 1}", "FROM u SELECT a WHERE b = :1", "FROM u SELECT col[0]:x", "FROM u SELECT {'a':b}",
                    "FROM u SELECT \"x\":y", "FROM u SELECT map['k']:v", "FROM u SELECT CAST(a AS INT):x")) {
                assertEquals(sql, new SubQuery(sql).rawSql(), sql);
            }
        }

        // Regression: raw subquery text (or an inlined SqlExpression binding) with an unterminated block comment was accepted,
        // and embedded in IN/EXISTS/= it commented out the closing parenthesis and every later clause of the outer statement.
        @Test
        void testRawSubQueryRejectsUnterminatedBlockComment() {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT id FROM t /* x"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT id FROM t WHERE a = ?", List.of(SqlExpression.of("1 /* x"))));

            assertEquals("SELECT id FROM t /* x */", new SubQuery("SELECT id FROM t /* x */").rawSql());
            assertEquals("SELECT '/*' FROM t", new SubQuery("SELECT '/*' FROM t").rawSql());
            assertEquals("SELECT 1 -- /*\n", new SubQuery("SELECT 1 -- /*\n").rawSql());
        }

        // Flat and nesting databases must agree about each marker, even when they count the same total.
        @Test
        void testPlaceholderHiddenByOnlyOneCommentNestingReadingIsRejected() {
            // H2 reads one parameter here (the outer comment ends at the second closer); read flat, the '?' is in a "--" comment.
            final IllegalArgumentException hidden = assertThrows(IllegalArgumentException.class,
                    () -> new SubQuery("SELECT /* outer /* inner */ -- */ CAST(? AS INTEGER)"));
            assertTrue(hidden.getMessage().contains("block comments nest"), hidden.getMessage());
            // The mirror case: read flat, the '?' is a placeholder; nested, it is commented out.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* a /* b */ ? */ 1", List.of(1)));
            // A flat reader sees only the first marker, a nesting reader only the second.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* a /* b */ ? -- */ ?", List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* a /* b */ ? -- */ ?", List.of(Filters.expr("id"))));
            // Text that ParsedSql does not recognize as a query (DuckDB FROM-first) gets the same check.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t /* outer /* inner */ -- */ SELECT CAST(? AS INTEGER)"));

            // Text the two readings agree on is still accepted.
            assertEquals("SELECT /* a /* b */ c */ 1", new SubQuery("SELECT /* a /* b */ c */ 1").rawSql());
            assertEquals(List.of(1), new SubQuery("SELECT 1 /* x */ + ? /* y */", List.of(1)).parameters());
            assertTrue(new SubQuery("SELECT /* a /* b ? */ c */ 1").parameters().isEmpty());
        }

        @Test
        void testUnrecognizedRawTextRejectsPlaceholderAnEmbeddingQueryReads() {
            // The local '?' scan reads "[O'Brien]" as an open quote and a "$$" after a Unicode space as a dollar quote, but the
            // enclosing statement a builder embeds the text in reads the '?' as a live placeholder: fail closed.
            for (final String text : List.of("COALESCE([O'Brien], ?)", "[O'Brien] + ?", "EXEC p [it's], ?", " SELECT [O'Brien] FROM t WHERE x = ?", " $$?$$",
                    "　$a$?|::#>>$a$")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery(text), text);
                assertTrue(e.getMessage().startsWith("Raw subquery text is not a recognized query"), e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(text, List.of(7)), text);
                assertEquals(1, ParsedSql.parse("SELECT " + text).parameterCount(), text);
            }

            // Text whose '?' stays quoted or commented under the embedded reading too is still accepted without bindings.
            for (final String text : List.of("[$$?$$]", "x -- ?\n", "'it''s ?'", "E'\\' ?'", "\"?\"", "`?`", "q'{?}'", "nq'<?>'", "x $a$ ? $a$",
                    "COALESCE([O'Brien], 1)")) {
                assertEquals(text, new SubQuery(text).rawSql(), text);
            }

            // A '#' line after SQL text is a MySQL comment but a PostgreSQL XOR: the embedding query keeps it as written and
            // rejects a marker on it, so the raw text is rejected too.
            for (final String text : List.of("FROM t SELECT a # ?", "ARRAY[1, 2] # ?")) {
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(text), text);
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT " + text), text);
            }

            // A recognized query with a bracketed identifier is validated by ParsedSql directly.
            assertEquals(List.of(1), new SubQuery("SELECT [O'Brien] FROM t WHERE x = ?", List.of(1)).parameters());
        }

        @Test
        void testRawSubQueryRejectsAmbiguousHashLineHoldingMarker() {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT a # ?\nFROM t", List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT a # ?\nFROM t"));
        }

        @Test
        void testRawBindingsAreSnapshottedAndHashStableUnderCallerMutation() {
            // Raw array/Date bindings are snapshotted at construction (like Binary), so a caller mutating its own
            // originals afterwards must not change hashCode()/equals() or what parameters() exposes.
            final byte[] callerArray = new byte[] { 1, 2 };
            final java.util.Date callerDate = new java.util.Date(1_000_000L);
            final long originalTime = callerDate.getTime();

            final SubQuery subQuery = new SubQuery("SELECT id FROM users WHERE payload = ? AND created > ?", Arrays.asList(callerArray, callerDate));
            final int hashBefore = subQuery.hashCode();
            final SubQuery twin = new SubQuery("SELECT id FROM users WHERE payload = ? AND created > ?",
                    Arrays.asList(new byte[] { 1, 2 }, new java.util.Date(originalTime)));

            final java.util.Set<SubQuery> set = new java.util.HashSet<>();
            set.add(subQuery);

            callerArray[0] = 9;
            callerDate.setTime(originalTime + 60_000L);

            assertEquals(hashBefore, subQuery.hashCode());
            assertTrue(set.contains(subQuery));
            assertEquals(twin, subQuery);
            assertEquals(twin.hashCode(), subQuery.hashCode());

            final List<Object> params = subQuery.parameters();
            assertTrue(Arrays.equals(new byte[] { 1, 2 }, (byte[]) params.get(0)));
            assertEquals(originalTime, ((java.util.Date) params.get(1)).getTime());

            // parameters() hands out defensive copies: neither the caller's originals nor the same reference twice.
            assertFalse(params.get(0) == callerArray);
            assertFalse(params.get(1) == callerDate);
            assertFalse(params.get(0) == subQuery.parameters().get(0));
            assertFalse(params.get(1) == subQuery.parameters().get(1));

            // Mutating a returned copy does not leak into a later call either.
            ((byte[]) params.get(0))[1] = 7;
            assertTrue(Arrays.equals(new byte[] { 1, 2 }, (byte[]) subQuery.parameters().get(0)));

            // Scalar-only raw bindings still return the plain immutable list (same instance each call).
            final SubQuery scalars = new SubQuery("SELECT id FROM users WHERE a = ?", List.of("v"));
            assertTrue(scalars.parameters() == scalars.parameters());
        }

        @Test
        void testInlineExpressionBindingsAreCheckedInStatementContext() {
            for (final String marker : List.of("?", "COALESCE(?, 1)", ":name", "#{name}")) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> new SubQuery("SELECT ?, ?", List.of(1, SqlExpression.of(marker))));
                assertTrue(failure.getMessage().contains("parameters[1]"), failure.getMessage());
                assertTrue(failure.getMessage().contains("containing parameter markers"), failure.getMessage());
            }

            for (final String expression : List.of("'?'", "':name'", "payload ? 'key'", "x::int", "42 /* ? */")) {
                assertEquals("SELECT " + expression, new SubQuery("SELECT ?", List.of(SqlExpression.of(expression))).rawSql());
            }

            // The final placeholder count alone is insufficient when two bindings form one block comment.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT ?, ?, ?", List.of(Filters.expr("1 /*"), 2, Filters.expr("*/ ?"))));
        }

        @ParameterizedTest(name = "[{index}] suffix {0}")
        @ValueSource(strings = { "\uD801\uDC00", "\u2160", "\u0301" })
        void testInliningKeepsUnicodeIdentifiersSeparate(final String suffix) {
            final SubQuery query = new SubQuery("SELECT ?" + suffix + ", ? FROM t", List.of(SqlExpression.of("name"), 23));
            assertEquals("SELECT name " + suffix + ", ? FROM t", query.rawSql());
            assertEquals(List.of(23), query.parameters());
        }

        @Test
        void testInliningMustPreserveEachBindingPositionEvenWhenTheCountMatches() {
            // The lone quotes turn the real marker into text and the quoted one into a marker.
            final String sql = "SELECT ?, ?, ' = ? + ', ?";
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, List.of(Filters.expr("'"), 2, Filters.expr("'"))));

            final SubQuery nested = new SubQuery("  SELECT ? + ? -- tail", List.of(2, 3));
            final SubQuery query = new SubQuery("  SELECT ?, ?, '?', ?, ?", List.of(1, nested, Filters.expr("payload ? 'x'"), 4));
            assertEquals("  SELECT ?, (  SELECT ? + ? -- tail\n), '?', payload ? 'x', ?", query.rawSql());
            assertEquals(List.of(1, 2, 3, 4), query.parameters());
        }

        @Test
        void testNamedPropertyIsNeverPassedToJdbcAsARawValue() {
            final NamedProperty column = NamedProperty.of("orderId");
            final IllegalArgumentException first = assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT ?", List.of(column)));
            assertTrue(first.getMessage().contains("parameters[0]"));
            final IllegalArgumentException later = assertThrows(IllegalArgumentException.class,
                    () -> new SubQuery("SELECT ?, ?", List.of(Filters.expr("CURRENT_DATE"), column)));
            assertTrue(later.getMessage().contains("parameters[1]"));
            assertEquals("SELECT orderId", new SubQuery("SELECT ?", List.of(Filters.expr("orderId"))).rawSql());
        }

        @Test
        void testRawBindingCannotInlineAnExpressionWithItsOwnParameters() {
            final var error = assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT ?", List.of(new SqlExpression("SELECT :unbound"))));
            assertTrue(error.getMessage().contains("SqlExpression containing parameter markers"));
            assertTrue(error.getMessage().contains("parameters[0]"));
        }

        @Test
        void testRawBindingsAfterInliningPreserveOrderAndDefensiveCopies() {
            final byte[] data = { 3 };
            final SubQuery nested = new SubQuery("SELECT id FROM t WHERE data = ?", List.of(data));
            final java.util.Date date = new java.util.Date(1000L);
            final List<Object> bindings = Arrays.asList("a", nested, SqlExpression.of("CURRENT_DATE"), date, null);
            final SubQuery query = new SubQuery("SELECT ?, ?, ?, ?, ?", bindings);

            data[0] = 4;
            date.setTime(2000L);
            bindings.set(0, "b");
            final List<Object> result = query.parameters();
            assertEquals(4, result.size());
            assertEquals("a", result.get(0));
            assertEquals(3, ((byte[]) result.get(1))[0]);
            assertEquals(1000L, ((java.util.Date) result.get(2)).getTime());
            assertNull(result.get(3));

            ((byte[]) result.get(1))[0] = 5;
            assertEquals(3, ((byte[]) query.parameters().get(1))[0]);
            assertEquals(3, ((byte[]) nested.parameters().get(0))[0]);
        }

        @Test
        void testRawSqlBindingValidation() {
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("SELECT id FROM users WHERE status = ?"));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("SELECT id FROM users WHERE status = ?", Collections.emptyList()));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("SELECT id FROM users", Collections.singletonList("extra")));
            assertThrows(IllegalArgumentException.class,
                    () -> Filters.subQuery("SELECT id FROM users WHERE status = :status", Collections.singletonList("OPEN")));
            assertThrows(IllegalArgumentException.class,
                    () -> Filters.subQuery("SELECT id FROM users WHERE status = #{status}", Collections.singletonList("OPEN")));
            assertThrows(IllegalArgumentException.class, () -> Filters.subQuery("SELECT id FROM users", (Collection<?>) null));
        }

        @Test
        void testRawSqlCapturesPositionalBindingsDefensively() {
            List<Object> bindings = new ArrayList<>(Arrays.asList("OPEN", 100));
            SubQuery subQuery = Filters.subQuery("SELECT user_id FROM orders WHERE status = ? AND total > ?", bindings);

            bindings.set(0, "MUTATED");
            bindings.clear();

            assertEquals(Arrays.asList("OPEN", 100), subQuery.parameters());
            assertThrows(UnsupportedOperationException.class, () -> subQuery.parameters().add("extra"));
            assertEquals("SELECT user_id FROM orders WHERE status = ? AND total > ?", subQuery.rawSql());
        }

        @Test
        void testRawSqlExpressionBindingIsInlinedAtConstruction() {
            final SubQuery sq = new SubQuery("SELECT id FROM orders WHERE created < ? AND total > ?", Arrays.asList(SqlExpression.of("CURRENT_DATE"), 100));

            assertEquals("SELECT id FROM orders WHERE created < CURRENT_DATE AND total > ?", sq.rawSql());
            assertEquals(Arrays.asList(100), sq.parameters());
            assertEquals(sq.rawSql(), sq.toSql(NamingPolicy.SNAKE_CASE));

            // Only SQL-valued bindings are inlined; the text is written verbatim (no naming policy), and a glued
            // placeholder, a negative expression after '-' and a trailing line comment are kept apart from their neighbours.
            assertEquals("SELECT a FROM t WHERE b=NOW() AND c = ?",
                    new SubQuery("SELECT a FROM t WHERE b=? AND c = ?", Arrays.asList(SqlExpression.of("NOW()"), "x")).rawSql());
            assertEquals("SELECT a FROM t WHERE b=firstName AND c = 1",
                    new SubQuery("SELECT a FROM t WHERE b=?AND c = 1", Arrays.asList(SqlExpression.of("firstName"))).rawSql());
            assertEquals("SELECT a FROM t WHERE b = 10- -1", new SubQuery("SELECT a FROM t WHERE b = 10-?", Arrays.asList(SqlExpression.of("-1"))).rawSql());
            // Same on the trailing side: "a -" before "-1" must not fuse into a "--" comment that drops the rest of the line.
            assertEquals("SELECT a - -1 FROM t WHERE b = 2", new SubQuery("SELECT ?-1 FROM t WHERE b = 2", Arrays.asList(SqlExpression.of("a -"))).rawSql());
            // Likewise '/' and '*' must not fuse into a "/*" block comment opener (it was rejected as unterminated).
            assertEquals("SELECT a / *2 FROM t WHERE b = 2", new SubQuery("SELECT ?*2 FROM t WHERE b = 2", Arrays.asList(SqlExpression.of("a /"))).rawSql());
            assertEquals("SELECT 4/ *a FROM t WHERE b = 2", new SubQuery("SELECT 4/? FROM t WHERE b = 2", Arrays.asList(SqlExpression.of("*a"))).rawSql());
            assertEquals("SELECT a / *2 FROM t WHERE b = 2 /* n */",
                    new SubQuery("SELECT ?*2 FROM t WHERE b = 2 /* n */", Arrays.asList(SqlExpression.of("a /"))).rawSql());
            // Other neighbours stay glued.
            assertEquals("SELECT 4/a*2 FROM t", new SubQuery("SELECT 4/?*2 FROM t", Arrays.asList(SqlExpression.of("a"))).rawSql());
            assertEquals("SELECT a FROM t WHERE b = x -- c\n AND c = 2",
                    new SubQuery("SELECT a FROM t WHERE b = ? AND c = 2", Arrays.asList(SqlExpression.of("x -- c"))).rawSql());

            // A '?' inside a quoted literal is not a placeholder and is left alone.
            assertEquals("SELECT a FROM t WHERE q = '?' AND b = NOW()",
                    new SubQuery("SELECT a FROM t WHERE q = '?' AND b = ?", Arrays.asList(SqlExpression.of("NOW()"))).rawSql());

            assertEquals(sq, Filters.subQuery("SELECT id FROM orders WHERE created < ? AND total > ?", Arrays.asList(SqlExpression.of("CURRENT_DATE"), 100)));
        }

        @Test
        void testRawSubQueryBindingCountAfterRowLimitOrJsonFunction() {
            for (final String sql : List.of("SELECT TOP (1) ?-1 FROM t WHERE id = ?", "SELECT TOP ((?)) ? x FROM t", "SELECT TOP (1 + ?) ? x FROM t")) {
                assertEquals(List.of(3, 7), new SubQuery(sql, List.of(3, 7)).parameters());
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql, List.of(3)), sql);
            }
            final String json = "SELECT top(?) ? 'key' FROM t";
            assertEquals(List.of(3), new SubQuery(json, List.of(3)).parameters());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(json, List.of(3, 7)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT flags # 4, 'first\n:literal' FROM t WHERE id=?", List.of(7)));
        }

        @Test
        void testRawSqlPlaceholderScannerIgnoresQuotedMarkersAndJsonQuestionOperator() {
            SubQuery quoted = Filters.subQuery("SELECT '?' AS marker, ':name' AS named_marker");
            SubQuery json = Filters.subQuery("SELECT payload ? 'key' FROM documents");

            assertTrue(quoted.parameters().isEmpty());
            assertTrue(json.parameters().isEmpty());
        }

        @Test
        void testRawSubQueryBindingIsInlinedWithItsOwnBindings() {
            final SubQuery inner = new SubQuery("SELECT MAX(total) FROM orders WHERE status = ?", Arrays.asList("OPEN"));
            final SubQuery outer = new SubQuery("SELECT id FROM orders WHERE region = ? AND total = ? AND created > ?", Arrays.asList("EU", inner, 5));

            assertEquals("SELECT id FROM orders WHERE region = ? AND total = (SELECT MAX(total) FROM orders WHERE status = ?) AND created > ?", outer.rawSql());
            assertEquals(Arrays.asList("EU", "OPEN", 5), outer.parameters());

            // A nested SqlExpression binding was already inlined by the inner subquery.
            final SubQuery innerExpr = new SubQuery("SELECT MAX(d) FROM t WHERE d < ?", Arrays.asList(SqlExpression.of("CURRENT_DATE")));
            assertEquals("SELECT id FROM t WHERE d = (SELECT MAX(d) FROM t WHERE d < CURRENT_DATE)",
                    new SubQuery("SELECT id FROM t WHERE d = ?", Arrays.asList(innerExpr)).rawSql());
        }

        // Regression: placeholders were only counted after SELECT/WITH/...; TABLE (and BOM-prefixed) text counted 0, rejecting its bindings and accepting an unbound '?'.
        @Test
        void testRawSubQueryPlaceholdersOutsideSelectPrefixAreValidated() {
            final SubQuery table = new SubQuery("TABLE t ORDER BY c LIMIT ?", Arrays.asList(5));
            assertEquals("TABLE t ORDER BY c LIMIT ?", table.rawSql());
            assertEquals(Arrays.asList(5), table.parameters());
            assertEquals(Arrays.asList(5), new SubQuery("TABLE t UNION SELECT a FROM u WHERE b = ?", Arrays.asList(5)).parameters());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("TABLE t ORDER BY c LIMIT ?"));

            assertThrows(IllegalArgumentException.class, () -> new SubQuery("\uFEFFSELECT id FROM t WHERE a = ?"));
            assertEquals(Arrays.asList(1), new SubQuery("\uFEFFSELECT id FROM t WHERE a = ?", Arrays.asList(1)).parameters());

            // Text that is not a recognized query cannot carry a '?' whose binding could be verified.
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT a WHERE b = ?"));
            assertTrue(e.getMessage().contains("not a recognized query"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT a WHERE b = ?", Arrays.asList(1)));

            // A '?' inside quoted text or a comment is not a placeholder.
            assertEquals("FROM t SELECT a WHERE b = '?' /* ? */", new SubQuery("FROM t SELECT a WHERE b = '?' /* ? */").rawSql());
            assertEquals("FROM t SELECT \"a?\" WHERE b = N'?'", new SubQuery("FROM t SELECT \"a?\" WHERE b = N'?'").rawSql());
        }

        @Test
        void testRawSubQueryTableVariantsCommentOnlyPlaceholdersAndFailClosedTradeOffs() {
            // Covers TABLE statements (parenthesized, lowercase, BOM-prefixed) with bindings, a '?' only inside a comment of
            // unrecognized text, and the deliberate fail-closed rejections of unrecognized text with an unverifiable '?'.
            assertEquals(Arrays.asList(1), new SubQuery("(TABLE t LIMIT ?)", Arrays.asList(1)).parameters());
            assertEquals(Arrays.asList(1), new SubQuery("table t limit ?", Arrays.asList(1)).parameters());
            assertEquals(Arrays.asList(1), new SubQuery("﻿TABLE t LIMIT ?", Arrays.asList(1)).parameters());
            assertEquals(Arrays.asList(1), Filters.subQuery("TABLE t LIMIT ?", Arrays.asList(1)).parameters());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery("(TABLE t LIMIT ?)"));
            assertTrue(e.getMessage().contains("placeholder count (1)"), e.getMessage());

            // A '?' that is only inside a comment needs no binding, and accepts none.
            assertEquals("FROM t SELECT a -- ?\n", new SubQuery("FROM t SELECT a -- ?\n").rawSql());
            // A '?' on a '#' line is not: PostgreSQL reads that '#' as XOR and the '?' as a placeholder.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT a # ?\n"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT a FROM t # ?\n"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT a FROM t # ?\n", Arrays.asList(1)));
            assertEquals("SELECT a FROM t # x\n", new SubQuery("SELECT a FROM t # x\n").rawSql());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT a -- ?\n", Arrays.asList(1)));

            // Trade-off: in unrecognized text a '?' in a bracket identifier or a JSON operator cannot be told from a placeholder,
            // so it is rejected; in a recognized query the JSON operator is not a placeholder.
            e = assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM [t?] SELECT a"));
            assertTrue(e.getMessage().contains("not a recognized query"), e.getMessage());
            e = assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT j ?| array['a']"));
            assertTrue(e.getMessage().contains("not a recognized query"), e.getMessage());
            assertTrue(new SubQuery("SELECT j ?| array['a'] FROM t").parameters().isEmpty());
        }

        // Regression: a raw subquery whose verb is glued to a quoted name or bracket group (SELECT"a") was rejected as "not a recognized query".
        @Test
        void testRawSubQueryVerbGluedToQuotedNameIsRecognized() {
            for (final String sql : Arrays.asList("SELECT\"a\" FROM t WHERE b = ?", "SELECT[a] FROM t WHERE b = ?", "SELECT`a` FROM t WHERE b = ?",
                    "SELECT'x' FROM t WHERE b = ?", "WITH\"x\" AS (SELECT 1) SELECT * FROM x WHERE b = ?")) {
                final SubQuery subQuery = new SubQuery(sql, Arrays.asList(1));
                assertEquals(sql, subQuery.rawSql(), sql);
                assertEquals(Arrays.asList(1), subQuery.parameters(), sql);

                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql), sql);
                assertTrue(e.getMessage().contains("placeholder count"), e.getMessage());
            }
        }

        // Regression: a JSON operator on a column named values must not require an extra raw-subquery binding.
        @Test
        void testValuesColumnExpressionsAcceptTheirActualBindings() {
            for (final String sql : new String[] { "SELECT JSON_OBJECT('present' VALUE values ? 'k') FROM t",
                    "SELECT JSON_OBJECT('present': values ? 'k') FROM t", "SELECT t. values ? 'k' FROM t",
                    "SELECT true IS DISTINCT FROM values ? 'k' FROM t" }) {
                assertTrue(new SubQuery(sql, List.of()).parameters().isEmpty(), sql);
                assertEquals(List.of(7), new SubQuery(sql + " WHERE id = ?", List.of(7)).parameters(), sql);
            }
        }

        // Regression: the binding in H2's "VALUES ? FORMAT JSON" was read as a JSON operator, so the subquery rejected it.
        @Test
        void testValuesMarkerBeforeFormatJsonAcceptsItsBinding() {
            final SubQuery subQuery = new SubQuery("VALUES ? FORMAT JSON", List.of("[1,2]"));
            assertEquals(List.of("[1,2]"), subQuery.parameters());

            assertEquals(List.of("[2]"), new SubQuery("SELECT CAST('[1]' AS JSON) UNION ALL VALUES ? FORMAT JSON", List.of("[2]")).parameters());

            // A JSON existence test on a column named values takes no binding.
            assertTrue(new SubQuery("SELECT values ? format JSON FROM t", List.of()).parameters().isEmpty());
        }

        @Test
        void testOracleLiteralContentsAreNotRawBindingsOrNestedComments() {
            for (final String literal : List.of("q'[it's ?]'", "NQ'!don't count /* outer /* inner */ ? */ !'")) {
                final String text = "FROM t SELECT " + literal;
                assertEquals(text, new SubQuery(text).toSql(NamingPolicy.NO_CHANGE));
                assertThrows(IllegalArgumentException.class, () -> new SubQuery(text + ", ?"));

                final SubQuery query = new SubQuery("SELECT " + literal + ", ? FROM t WHERE id = ?", List.of(SqlExpression.of("name"), 12));
                assertEquals(List.of(12), query.parameters());
                assertEquals("SELECT " + literal + ", name FROM t WHERE id = ?", query.toSql(NamingPolicy.NO_CHANGE));
            }
            // The ambiguous q'' and nq'' are typed empty strings, as in ParsedSql.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT q'', ?, nq''"));
            // A missing Oracle closer cannot hide a marker that is live under ordinary quote rules.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT q'ordinary', ?"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT NQ'[didn't close, ?"));
            assertTrue(new SubQuery("FROM t SELECT q'?', '?'").parameters().isEmpty());
            assertTrue(new SubQuery("FROM t SELECT q'ordinary', '?'").parameters().isEmpty());
            final String mixed = "FROM t SELECT " + "q'ordinary', ".repeat(128) + "q'[can't ?]'";
            assertEquals(mixed, new SubQuery(mixed).toSql(NamingPolicy.NO_CHANGE));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(mixed + ", ?"));
        }

        @Test
        void testEntityAliasPreservedAndRawBindingsValidateQuotedMarkersAndSliceSpacing() {
            // Declared @Table(alias = "ale") must not be rewritten under SNAKE_CASE when qualifying an unmapped column.
            final SubQuery aliased = new SubQuery(AuditLogAliasEntity.class, List.of("auditLog.extraCol"), null);
            assertEquals("SELECT auditLog.extra_col FROM audit_logs auditLog", aliased.toSql(NamingPolicy.SNAKE_CASE));

            // Non-DML raw SQL with '?' inside qualified/prefixed quotes or comments has 0 bindable '?' placeholders.
            assertTrue(new SubQuery("FROM t SELECT u.\"a?\", _latin1\"?\"", List.of()).parameters().isEmpty());
            assertTrue(new SubQuery("-- Keep comments\n/* ? */ FROM t SELECT id", List.of()).parameters().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT u.\"a?\" WHERE id = ?", List.of()));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT u.\"a?\" WHERE id = ?", List.of(99)));

            // Inlining a Condition binding directly after ':' (array slice) inserts a separating space.
            final SubQuery slice = new SubQuery("SELECT arr[:?] FROM t", List.of(SqlExpression.of("upperBound")));
            assertEquals("SELECT arr[: upperBound] FROM t", slice.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testSliceSpacingUsesParsedSqlIdentifierStartRule() {
            // ParsedSql starts ":name" at any Unicode identifier start: a letter number (U+2160 ROMAN NUMERAL ONE) and a
            // supplementary-plane letter (U+1D400 MATHEMATICAL BOLD CAPITAL A) need the separating space as well.
            for (final String name : List.of(String.valueOf((char) 0x2160), new String(Character.toChars(0x1D400)) + "x")) {
                final SubQuery slice = new SubQuery("SELECT arr[:?] FROM t", List.of(SqlExpression.of(name)));
                assertEquals("SELECT arr[: " + name + "] FROM t", slice.toSql(NamingPolicy.NO_CHANGE));
                assertTrue(slice.parameters().isEmpty());
            }
        }

        @Test
        void testDollarQuotedQuestionMarkInUnrecognizedRawTextIsNotAPlaceholder() {
            // The tokenizer splits "$$?$$" into "$$", "?", "$$": the dollar-quoted body is skipped by source position.
            assertEquals("FROM t SELECT $$?$$", new SubQuery("FROM t SELECT $$?$$").toSql(NamingPolicy.NO_CHANGE));
            assertTrue(new SubQuery("FROM t SELECT $q$a ? b$q$", List.of()).parameters().isEmpty());

            // A real '?' after a dollar-quoted string (even one holding a quote) is still caught, and so is one after an
            // unterminated "$$".
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT $$x$$ WHERE a = ?", List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT $$it's$$, ?", List.of()));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT $$unterminated ?", List.of()));

            // A dollar quote counts wherever it starts, also inside a DuckDB list that the tokenizer keeps as one token.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT [$$'$$, ?]"));
            assertEquals("FROM t SELECT [$$?$$]", new SubQuery("FROM t SELECT [$$?$$]").toSql(NamingPolicy.NO_CHANGE));

            // Fail closed under either escape reading: under MySQL's, 'a\'b' is one literal and the '?' after it is live.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT 'a\\'b', ?"));
            assertTrue(new SubQuery("FROM t SELECT 1 -- what?\n, 2").parameters().isEmpty());

            // A terminal question mark attached to a single word is punctuation. A standalone
            // question mark can still be a binding after XOR, or after a SQL Server temporary table.
            assertTrue(new SubQuery("FROM t SELECT a # what?\n").parameters().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT a # ?\n"));
            assertTrue(new SubQuery("FROM t SELECT a # what\n").parameters().isEmpty());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM #t SELECT ?"));
        }

        @Test
        void testDollarQuotedRawTextScanIsLinear() {
            // Restarting the tokenizer on a copy of the remaining text after each closing tag allocated quadratically.
            final StringBuilder sql = new StringBuilder("FROM t SELECT $$?$$");

            for (int i = 1; i < 50_000; i++) {
                sql.append(", $$?$$");
            }

            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                    () -> assertTrue(new SubQuery(sql.toString()).parameters().isEmpty()));
        }

        @Test
        void testPlaceholderVisibilityWithBackslashEscapesAndNestedComments() {
            // With doubled quotes alone, both markers are quoted. Backslash escaping exposes
            // one marker, and comment nesting decides which binding position it occupies.
            final String ambiguous = "SELECT 'a\\'' /* outer /* inner */ ? -- */ ?\n'b\\''";
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> new SubQuery(ambiguous));
            assertTrue(error.getMessage().contains("block comments nest"), error.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT 'a\\'' ? 'b\\''"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT /* ?"));

            assertTrue(new SubQuery("FROM t SELECT 'a\\b?'").parameters().isEmpty());
            assertEquals(List.of(7), new SubQuery("SELECT 'x\\y' /* outer /* inner ? */ tail */, ?", List.of(7)).parameters());
        }

        @Test
        void testTrailingSlashAndOperatorFusionPreventsSynthesizingCommentOpeners() {
            // Trailing '/' in an inlined SqlExpression before '/' inserts a space so it never fuses into an H2 '//' line comment.
            final SubQuery trailingSlash = new SubQuery("SELECT ?/2 FROM t", List.of(SqlExpression.of("1/")));
            assertEquals("SELECT 1/ /2 FROM t", trailingSlash.toSql(NamingPolicy.NO_CHANGE));

            // Trailing '/' before '*' and trailing '-' before '-' likewise prevent fusing into '/*' or '--'.
            assertEquals("SELECT 1/ *2 FROM t", new SubQuery("SELECT ?*2 FROM t", List.of(SqlExpression.of("1/"))).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT 1- -2 FROM t", new SubQuery("SELECT ?-2 FROM t", List.of(SqlExpression.of("1-"))).toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testRawPlaceholderScanIsLinearInDistinctUnterminatedDollarTags() {
            final StringBuilder sb = new StringBuilder("x");
            for (int i = 0; i < 48_000; i++) {
                sb.append(" $t").append(i).append('$');
            }
            final String unrecognized = sb.append(" ?").toString();
            final String query = "SELECT 1 /* a */ /* b */ ," + unrecognized.substring(1, unrecognized.length() - 2) + " WHERE x = ?";

            final long start = System.nanoTime();
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(unrecognized));
            assertEquals(List.of(1), new SubQuery(query, List.of(1)).parameters());
            final long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // Each unterminated tag used to search to the end of the text: several seconds here. The memoized scan is linear.
            assertTrue(elapsedMillis < 3_000, "elapsed " + elapsedMillis + " ms");

            // Terminated dollar quotes among unterminated tags still hide their content, after the tag index is built.
            assertEquals(List.of(1), new SubQuery(query.replace(" WHERE x = ?", " $zz$ ? $zz$ WHERE x = ?"), List.of(1)).parameters());
            final String quotedMarker = unrecognized.substring(0, unrecognized.length() - 2) + " $zz$ ? $zz$";
            assertEquals(quotedMarker, new SubQuery(quotedMarker).rawSql());
            // After the unterminated "$q$", "$u$ $v$ $u$" is still a closed quote, but the last "$v$" recurs only before itself,
            // so it is unterminated and the '?' after it is visible.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("x $q$ $u$ $v$ $u$ $v$ ?"));
            assertEquals("x $q$ $u$ ? $u$", new SubQuery("x $q$ $u$ ? $u$").rawSql());
        }

        // An ambiguous MyBatis marker inside a comment of raw text fails the unterminated-comment check; the message names the
        // marker, since the text has no block comment at all.
        @Test
        void testRawSubQueryReportsAmbiguousMyBatisMarkerInComment() {
            final String sql = "SELECT a FROM t WHERE x = 1 -- #{b,jdbcTypeName='}";
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new SubQuery(sql));
            assertEquals(
                    "Raw subquery text must not contain a MyBatis #{...} marker whose body holds a quote, comment or escape character"
                            + " (MyBatis replaces the marker with '?', which changes where quotes and comments end), or an escaped \\#{: " + sql,
                    e.getMessage());

            assertEquals("Raw subquery text must not contain an unterminated block comment: SELECT a FROM t WHERE x = 1 /* open",
                    assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT a FROM t WHERE x = 1 /* open")).getMessage());
        }

        @Test
        void testRawBindingsRejectAmbiguousMarkersInsideNestedLineComments() {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* /* inner */ -- ?\r */ FROM t", List.of(1)));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* /* inner */ # ?\n */ FROM t", List.of(1)));
        }

        // A SqlExpression binding glued to an identical quote is separated by a space, so the two tokens cannot fuse into
        // one doubled-quote escape ("a""total").
        @Test
        void testRawBindingInliningSeparatesAdjacentIdenticalQuotes() {
            assertEquals("SELECT \"a\" \"total\" FROM t", new SubQuery("SELECT ?\"total\" FROM t", List.of(SqlExpression.of("\"a\""))).rawSql());
            assertEquals("SELECT 'a' 'x' FROM t", new SubQuery("SELECT ?'x' FROM t", List.of(SqlExpression.of("'a'"))).rawSql());
            assertEquals("SELECT 'x' 'a' FROM t", new SubQuery("SELECT 'x'? FROM t", List.of(SqlExpression.of("'a'"))).rawSql());
            // Different quote characters do not fuse and stay glued.
            assertEquals("SELECT \"a\"'x' FROM t", new SubQuery("SELECT ?'x' FROM t", List.of(SqlExpression.of("\"a\""))).rawSql());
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

        @ParameterizedTest(name = "[{index}] prefix {0}")
        @ValueSource(strings = { "$$x$$$$", "$a$x$a$$b$" })
        void testAdjacentDollarQuotesProtectRawQuestionMarksAndProjectionAliases(final String prefix) {
            final String close = prefix.endsWith("$$") ? "$$" : "$b$";
            final String raw = "FROM t SELECT " + prefix + "?" + close;
            assertEquals(raw, new SubQuery(raw).toString());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery(raw + ", ?"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT " + prefix + "unclosed ?"));

            final String item = prefix + "a  as  b" + close + " AS visible";
            assertEquals("SELECT " + item + " FROM t", new SubQuery("t", List.of(item), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testHashCommentStopsAtEolAndCommentNestingModesRejectAmbiguousPlaceholders() {
            // Unrecognized statement: '#' comment is in droppedRanges, but scanner must stop at EOL so '--?' on the next line is still caught.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SHOW TABLES # comment\n--?"));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SHOW TABLES # comment\n--?", List.of()));
            assertEquals("SHOW TABLES # comment\n-- ?", new SubQuery("SHOW TABLES # comment\n-- ?", List.of()).toSql(NamingPolicy.NO_CHANGE));

            // Combined hashMode=1 (MySQL '#' comment stopping at EOL) + dashMode=1 (MySQL '--?' non-comment):
            // flat comments expose '?' after "# '\n--", whereas nested comments swallow the entire outer comment.
            final IllegalArgumentException combinedEx = assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT 1 /* a /* b */ # '\n--? ' */"));
            assertTrue(combinedEx.getMessage().contains("block comments nest"), combinedEx.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT 1 /* a /* b */ # '\n--? ' */", List.of()));

            // hashMode=0 (Oracle/PostgreSQL/SQL Server where '#' is not a comment): flat comments expose '?', nested comments hide it.
            final IllegalArgumentException hashModeZeroEx = assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* a /* b */ # ? */ 1"));
            assertTrue(hashModeZeroEx.getMessage().contains("block comments nest"), hashModeZeroEx.getMessage());

            // dashMode=1 (MySQL where '--?' is not a comment): flat comments expose '?', nested comments hide it.
            final IllegalArgumentException dashModeOneEx = assertThrows(IllegalArgumentException.class, () -> new SubQuery("SELECT /* a /* b */ --? */ 1"));
            assertTrue(dashModeOneEx.getMessage().contains("block comments nest"), dashModeOneEx.getMessage());

            // Positive controls where flat and nested readings agree across all hash/dash modes.
            final SubQuery agreeingParam = new SubQuery("SELECT /* a /* b */ c */ ?", List.of(1));
            assertEquals(List.of(1), agreeingParam.parameters());
            assertTrue(new SubQuery("SELECT /* a /* b */ -- ? */ 1", List.of()).parameters().isEmpty());
        }

        @Test
        void testInlineSyntaxTokenFusionAndUnquotedQuestionMarkScannerEdgeBranches() {
            // fusesIntoSyntaxToken across '-', '/', ':', and quote boundaries (fusing and non-fusing pairs) + bare-name left boundary.
            assertEquals("SELECT 1 AS x", new SubQuery("SELECT 1?", List.of(SqlExpression.of("AS x"))).rawSql());
            assertEquals("SELECT 10- -1", new SubQuery("SELECT 10-?", List.of(SqlExpression.of("-1"))).rawSql());
            assertEquals("SELECT 10-1", new SubQuery("SELECT 10-?", List.of(SqlExpression.of("1"))).rawSql());
            assertEquals("SELECT 1/ *2", new SubQuery("SELECT 1/?", List.of(SqlExpression.of("*2"))).rawSql());
            assertEquals("SELECT a / *2", new SubQuery("SELECT ?*2", List.of(SqlExpression.of("a /"))).rawSql());
            assertEquals("SELECT 1/ /2", new SubQuery("SELECT 1/?", List.of(SqlExpression.of("/2"))).rawSql());
            assertEquals("SELECT 10/2", new SubQuery("SELECT 10/?", List.of(SqlExpression.of("2"))).rawSql());
            assertEquals("SELECT arr[: _a]", new SubQuery("SELECT arr[:?]", List.of(SqlExpression.of("_a"))).rawSql());
            assertEquals("SELECT arr[: $a]", new SubQuery("SELECT arr[:?]", List.of(SqlExpression.of("$a"))).rawSql());
            assertEquals("SELECT arr[: a]", new SubQuery("SELECT arr[:?]", List.of(SqlExpression.of("a"))).rawSql());
            assertEquals("SELECT arr[: \uD835\uDC00]", new SubQuery("SELECT arr[:?]", List.of(SqlExpression.of("\uD835\uDC00"))).rawSql());
            assertEquals("SELECT arr[:1]", new SubQuery("SELECT arr[:?]", List.of(SqlExpression.of("1"))).rawSql());
            assertEquals("SELECT a ##\n{b}", new SubQuery("SELECT ?{b}", List.of(SqlExpression.of("a ##"))).rawSql());
            assertEquals("SELECT ((1))", new SubQuery("SELECT (?)", List.of(SqlExpression.of("(1)"))).rawSql());
            assertEquals("SELECT \"a\" \"total\"", new SubQuery("SELECT ?\"total\"", List.of(SqlExpression.of("\"a\""))).rawSql());
            assertEquals("SELECT `a` `total`", new SubQuery("SELECT ?`total`", List.of(SqlExpression.of("`a`"))).rawSql());
            assertEquals("SELECT 'a' 'total'", new SubQuery("SELECT ?'total'", List.of(SqlExpression.of("'a'"))).rawSql());

            // hasUnquotedQuestionMarkOutsideComments backslash + MySQL '--' pass (both true and false),
            // droppedTextRanges ending without trailing trivia, '#' + CR + #temp (after last dropped range & EOF),
            // backtick under backslashEscapes, unclosed quote / Oracle quote retry, and '-' / '--' at EOF / before DEL.
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("EXEC p 'a\\'' --? '"));
            assertEquals("EXEC p 'a\\'' --x /* ? */", new SubQuery("EXEC p 'a\\'' --x /* ? */").rawSql());
            assertEquals("EXEC p #c\n'?'", new SubQuery("EXEC p #c\n'?'").rawSql());
            assertEquals("EXEC p #c1\r\n FROM #t '?'", new SubQuery("EXEC p #c1\r\n FROM #t '?'").rawSql());
            assertEquals("EXEC '?' FROM #temp", new SubQuery("EXEC '?' FROM #temp").rawSql());
            assertEquals("EXEC p '?' # c", new SubQuery("EXEC p '?' # c").rawSql());
            assertEquals("EXEC p 'a\\\\' `b\\` '?'", new SubQuery("EXEC p 'a\\\\' `b\\` '?'").rawSql());
            assertEquals("EXEC p \"unclosed ?", new SubQuery("EXEC p \"unclosed ?").rawSql());
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("EXEC p q'[can't ?"));
            assertEquals("SELECT /* a /* b */ c */ ? # c\r\n", new SubQuery("SELECT /* a /* b */ c */ ? # c\r\n", List.of(1)).rawSql());
            assertEquals("SELECT /* a /* b */ c */ ? # c", new SubQuery("SELECT /* a /* b */ c */ ? # c", List.of(1)).rawSql());
            assertEquals("SELECT /* a /* b */ c */ ? --", new SubQuery("SELECT /* a /* b */ c */ ? --", List.of(1)).rawSql());
            assertEquals("SELECT /* a /* b */ c */ ? -", new SubQuery("SELECT /* a /* b */ c */ ? -", List.of(1)).rawSql());
            assertEquals("SELECT /* a /* b */ c */ ? --\u007F", new SubQuery("SELECT /* a /* b */ c */ ? --\u007F", List.of(1)).rawSql());
        }
    }

    @Nested
    class FilterValidation {
        @Test
        void testNormalizeConditionRejectsHiddenDelimitersAndInvalidClauseOperands() {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id"), SqlExpression.of("WHERE a = 1 /*! -- */")));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id"), new Binary("a", Operator.EQUAL, 1) {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            }));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id"), new Where(Filters.eq("a", 1)) {
                @Override
                public Condition condition() {
                    return SqlExpression.of("/* open");
                }
            }));
        }

        @Test
        void testNormalizeConditionRejectsOverriddenClauseOperators() {
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id"), new SqlExpression("a = 1") {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            }));
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("t", List.of("id"), new Limit(10) {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            }));
        }

        @Test
        void testNormalizeConditionSnapshotsMutableLiterals() {
            final String[] lit = { "WHERE a = 1" };
            final SqlExpression mutableExpr = new SqlExpression(lit[0]) {
                @Override
                public String literal() {
                    return lit[0];
                }
            };
            final SubQuery snapSq = new SubQuery("t", List.of("id"), mutableExpr);
            lit[0] = "/* open";
            assertEquals("SELECT id FROM t WHERE a = 1", snapSq.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testConditionNotWrappedForClause() {
            List<String> props = Arrays.asList("id");
            And and = Filters.and(Filters.eq("active", true), Filters.gt("age", 18));
            SubQuery subQuery = Filters.subQuery("users", props, and);

            // AND is already a clause, should not be wrapped
            assertNotEquals(and, subQuery.condition());
        }

        @Test
        void testConditionWrappingInWhere() {
            List<String> props = Arrays.asList("id");
            Equal eq = Filters.eq("status", "active");
            SubQuery subQuery = Filters.subQuery("users", props, eq);

            // The condition should be wrapped in WHERE
            assertNotNull(subQuery.condition());
            String result = subQuery.toString();
            assertTrue(result.contains("WHERE"));
        }

        // toSql() appended its separator space unconditionally, but a Criteria already emits a leading space
        // before each of its clauses, so the two stacked into a doubled space after the table name.
        @Test
        void testCriteriaConditionIsSeparatedByExactlyOneSpace() {
            final Criteria criteria = Criteria.builder().where(Filters.eq("a", 1)).orderBy("b").build();

            assertEquals("SELECT id FROM users WHERE a = 1 ORDER BY b", new SubQuery("users", Arrays.asList("id"), criteria).toString());
            assertEquals("SELECT id FROM users CROSS JOIN orders",
                    new SubQuery("users", Arrays.asList("id"), Criteria.builder().crossJoin("orders").build()).toString());

            // The single-clause and plain-predicate forms were already correct and must stay that way.
            assertEquals("SELECT id FROM users WHERE a = 1", new SubQuery("users", Arrays.asList("id"), new Where(Filters.eq("a", 1))).toString());
            assertEquals("SELECT id FROM users WHERE a = 1", new SubQuery("users", Arrays.asList("id"), Filters.eq("a", 1)).toString());
        }

        @Test
        void testCriteriaConditionNotDoubleWrappedInWhere() {
            List<String> props = Arrays.asList("id");
            Criteria criteria = Criteria.builder().where(Filters.eq("active", true)).build();
            SubQuery subQuery = Filters.subQuery("users", props, criteria);

            String result = subQuery.toString();
            assertFalse(result.contains("WHERE  WHERE"));
            assertFalse(result.contains("WHERE WHERE"));
            assertTrue(result.contains("WHERE"));
        }

        @Test
        void testEmptyCriteriaIsNormalizedToNoCondition() {
            SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Criteria.builder().build());

            assertNull(subQuery.condition());
            assertEquals("SELECT id FROM users", subQuery.toString());
        }

        @Test
        void testExpressionConditionWrappedInWhere() {
            List<String> props = Arrays.asList("id");
            SqlExpression expression = Filters.expr("status = 'active'");
            SubQuery subQuery = Filters.subQuery("users", props, expression);

            assertTrue(subQuery.toString().contains("WHERE status = 'active'"));
        }

        @Test
        void testEmptyJunctionsArePreservedAsBooleanIdentityPredicates() {
            SubQuery allRows = Filters.subQuery("users", Arrays.asList("id"), Filters.and());
            SubQuery noRows = Filters.subQuery("users", Arrays.asList("id"), Filters.or());

            assertTrue(allRows.condition() instanceof Where);
            assertTrue(noRows.condition() instanceof Where);
            assertEquals("SELECT id FROM users WHERE 1 = 1", allRows.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT id FROM users WHERE 1 = 0", noRows.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testClauseRevalidatesCurrentOperandAndOperator() {
            final Clause offset = new Clause(Operator.OFFSET, SqlExpression.of("10 ROWS")) {
            };
            final SubQuery query = new SubQuery("records", "recordId", offset);
            assertSame(offset, query.condition());
            assertEquals("SELECT record_id FROM records OFFSET 10 ROWS", query.toSql(NamingPolicy.SNAKE_CASE));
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

        @Test
        void testNormalizeConditionNonCriteriaClauseOperatorAcceptsCustomClauseAndRejectsDisguisedStandardClauses() {
            // Custom Clause with a non-Criteria clause operator (OFFSET) is accepted directly.
            final Clause customOffset = new Clause(Operator.OFFSET, Filters.expr("10")) {
            };
            assertEquals("SELECT id FROM users OFFSET 10", new SubQuery("users", List.of("id"), customOffset).toSql(NamingPolicy.NO_CHANGE));

            // Standard clause subclasses spoofing a non-Criteria clause operator (OFFSET) must be rejected.
            final List<Clause> disguisedClauses = List.of(new Where(Filters.eq("a", 1)) {
                @Override
                public Operator operator() {
                    return Operator.OFFSET;
                }
            }, new GroupBy("a") {
                @Override
                public Operator operator() {
                    return Operator.OFFSET;
                }
            }, new Having(Filters.gt("cnt", 1)) {
                @Override
                public Operator operator() {
                    return Operator.OFFSET;
                }
            }, new OrderBy("a") {
                @Override
                public Operator operator() {
                    return Operator.OFFSET;
                }
            }, new Limit(5) {
                @Override
                public Operator operator() {
                    return Operator.OFFSET;
                }
            }, new Union(new SubQuery("SELECT 1")) {
                @Override
                public Operator operator() {
                    return Operator.OFFSET;
                }
            });
            for (final Clause disguised : disguisedClauses) {
                assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", List.of("id"), disguised));
            }

            // A non-Clause AbstractCondition reporting a non-Criteria clause operator (OFFSET) is also rejected (L2189).
            final AbstractCondition nonClauseOffset = new AbstractCondition(Operator.OFFSET) {
                @Override
                public com.landawn.abacus.util.ImmutableList<Object> parameters() {
                    return com.landawn.abacus.util.ImmutableList.empty();
                }

                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return "OFFSET 10";
                }
            };
            assertThrows(IllegalArgumentException.class, () -> new SubQuery("users", List.of("id"), nonClauseOffset));
        }
    }

    @Nested
    class Parameters {
        @Test
        void testStructuredConditionSnapshotsMutableArrayValue() {
            final byte[] value = { 1 };
            final SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), Filters.eq("payload", value));

            subQuery.hashCode();
            value[0] = 2;

            final SubQuery equalToSnapshot = Filters.subQuery("users", Arrays.asList("id"), Filters.eq("payload", new byte[] { 1 }));
            assertEquals(subQuery, equalToSnapshot);
            assertEquals(subQuery.hashCode(), equalToSnapshot.hashCode());
        }

        @Test
        void testParameters() {
            List<String> props = Arrays.asList("id", "name");
            And condition = Filters.and(Filters.eq("active", true), Filters.gt("age", 18));
            SubQuery subQuery = Filters.subQuery("users", props, condition);

            List<Object> params = subQuery.parameters();
            assertEquals(2, params.size());
            assertTrue(params.contains(true));
            assertTrue(params.contains(18));
        }

        @Test
        void testParametersArrayCopyIsNotSharedAcrossCalls() {
            // SubQuery.parameters() is not memoized: each call must hand out the condition's fresh defensive copy.
            final SubQuery subQuery = new SubQuery("users", Arrays.asList("id"), Filters.eq("payload", new byte[] { 1 }));

            final byte[] first = (byte[]) subQuery.parameters().get(0);
            first[0] = 9;

            assertTrue(Arrays.equals(new byte[] { 1 }, (byte[]) subQuery.parameters().get(0)));
            assertEquals("SELECT id FROM users WHERE payload = '[1]'", subQuery.toString());
        }

        @Test
        void testParametersEmptyForNullCondition() {
            SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), (Condition) null);

            List<Object> params = subQuery.parameters();

            assertNotNull(params);
            assertEquals(0, params.size());
        }

        @Test
        void testParametersEmptyForRawSQL() {
            SubQuery subQuery = Filters.subQuery("SELECT * FROM users");

            List<Object> params = subQuery.parameters();

            assertNotNull(params);
            assertEquals(0, params.size());
        }

        @Test
        void testParametersFromCondition() {
            Condition condition = Filters.and(Filters.eq("status", "active"), Filters.between("age", 18, 65));

            SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), condition);

            List<Object> params = subQuery.parameters();

            assertEquals(3, params.size());
            assertEquals("active", params.get(0));
            assertEquals(18, params.get(1));
            assertEquals(65, params.get(2));
        }

        @Test
        void testParameterlessRawSubQueryReturnsEmptyImmutableListSingleton() {
            final SubQuery raw = new SubQuery("SELECT id FROM users");
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), raw.parameters());

            final SubQuery rawExplicitEmpty = new SubQuery("SELECT id FROM users", com.landawn.abacus.util.ImmutableList.empty());
            assertSame(com.landawn.abacus.util.ImmutableList.empty(), rawExplicitEmpty.parameters());
        }

        @Test
        void testAppendParametersDoesNotExposeTheOwnedListToTheDestination() {
            class CapturingList extends ArrayList<Object> {
                Collection<?> captured;

                @Override
                public boolean addAll(final Collection<?> values) {
                    captured = values;
                    return super.addAll(values);
                }
            }
            final SubQuery query = new SubQuery("SELECT id FROM t WHERE a = ? AND b = ?", Arrays.asList(3, null));
            final CapturingList output = new CapturingList();
            output.add("before");
            query.appendParametersTo(output);
            assertEquals(Arrays.asList("before", 3, null), output);
            assertNull(output.captured);
            output.clear();
            assertEquals(Arrays.asList(3, null), query.parameters());
        }

        @Test
        void testAppendParametersToCoversStructuredAndRawSubQueries() {
            final SubQuery structured = new SubQuery("users", List.of("id"), Filters.and(Filters.eq("status", "active"), Filters.gt("age", 21)));
            final List<Object> structuredOut = new ArrayList<>();
            structured.appendParametersTo(structuredOut);
            assertEquals(List.of("active", 21), structuredOut);

            final SubQuery rawImmutable = new SubQuery("SELECT id FROM users WHERE a = ? AND b = ?", List.of("x", 42));
            final List<Object> rawOut = new ArrayList<>();
            rawImmutable.appendParametersTo(rawOut);
            assertEquals(List.of("x", 42), rawOut);

            final SubQuery rawMutable = new SubQuery("SELECT id FROM users WHERE bin = ?", List.of(new byte[] { 3, 4 }));
            final List<Object> mutableOut1 = new ArrayList<>();
            rawMutable.appendParametersTo(mutableOut1);
            ((byte[]) mutableOut1.get(0))[0] = 9;
            final List<Object> mutableOut2 = new ArrayList<>();
            rawMutable.appendParametersTo(mutableOut2);
            assertTrue(Arrays.equals(new byte[] { 3, 4 }, (byte[]) mutableOut2.get(0)));

            // Nested inside Exists / And so AbstractCondition.appendParametersOf routes through SubQuery.appendParametersTo.
            assertEquals(List.of("head", "active", 21, "tail"),
                    Filters.and(Filters.eq("k", "head"), Filters.exists(structured), Filters.eq("m", "tail")).parameters());
        }
    }

    @Nested
    class Rendering {
        @ParameterizedTest(name = "[{index}] comment {0}")
        @ValueSource(strings = { "-- trailing comment", "# trailing comment" })
        void testEmbeddingRawSubqueryTerminatesTrailingLineComments(final String comment) {
            final String rawSql = "SELECT id FROM users " + comment;
            final SubQuery subQuery = new SubQuery(rawSql);
            final String parenthesized = "(" + rawSql + "\n)";

            assertEquals(rawSql, subQuery.rawSql());
            assertEquals(rawSql, subQuery.toSql(NamingPolicy.NO_CHANGE));
            assertEquals("id = " + parenthesized, new Equal("id", subQuery).toString());
            assertEquals("id IN " + parenthesized, new InSubQuery("id", subQuery).toString());
            assertEquals("EXISTS " + parenthesized, new Exists(subQuery).toString());
            assertEquals("ALL " + parenthesized, new All(subQuery).toString());
            assertEquals(parenthesized, SqlExpression.renderValue(subQuery));
        }

        @Test
        void testStructuredSubqueryTerminatesProjectionLineComments() {
            assertEquals("SELECT id -- trailing comment\n, name FROM users", new SubQuery("users", List.of("id -- trailing comment", "name"), null).toString());
            assertEquals("SELECT id -- trailing comment\n FROM users", new SubQuery("users", "id -- trailing comment", null).toString());
            assertEquals("SELECT \"id--suffix\" FROM \"users--archive\"", new SubQuery("\"users--archive\"", "\"id--suffix\"", null).toString());
        }

        @Test
        void testStructuredSubqueryTerminatesTableLineCommentBeforeWhere() {
            final SubQuery subQuery = new SubQuery("users -- trailing comment", "id", new Equal("active", true));

            assertEquals("SELECT id FROM users -- trailing comment\n WHERE active = true", subQuery.toString());
        }

        @Test
        void testStructuredSubQueryIncludesTheFromTable() {
            // Sanity check: well-formed structured subqueries still render their FROM clause.
            SubQuery subQuery = new SubQuery("users", Arrays.asList("id", "name"), null);
            String rendered = subQuery.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(rendered.contains("FROM users"), "Structured subquery must still emit FROM users; got: " + rendered);
        }

        @Test
        void testSubQueryWithExpression() {
            Collection<String> props = Arrays.asList("id");
            Condition condition = Filters.expr("custom_function(column) > 100");

            SubQuery subQuery = Filters.subQuery("table", props, condition);

            assertNotNull(subQuery.condition());
        }

        @Test
        void testStructuredSubQueryWithNullConditionSqlDoesNotThrowNpe() {
            final Where nullSqlWhere = new Where(Filters.eq("active", true)) {
                @Override
                public String toSql(final NamingPolicy namingPolicy) {
                    return null;
                }
            };
            final SubQuery subQuery = new SubQuery("users", List.of("id"), nullSqlWhere);

            assertEquals("SELECT id FROM users", subQuery.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToStringDefault() {
            String sql = "SELECT * FROM users WHERE active = true";
            SubQuery subQuery = Filters.subQuery(sql);

            String result = subQuery.toString();

            assertEquals(sql, result);
        }

        @Test
        void testToStringForEntityClassUsesTableMetadata() {
            SubQuery subQuery = Filters.subQuery(AuditEventEntity.class, Arrays.asList("eventId"), (Condition) null);

            String result = subQuery.toSql(NamingPolicy.SNAKE_CASE);

            assertTrue(result.contains("SELECT event_id"));
            assertTrue(result.contains("FROM audit_log_entries ale"));
            assertFalse(result.contains("FROM audit_event_entity"));
        }

        @Test
        void testToStringRawSQL() {
            String sql = "SELECT id FROM users WHERE status = 'active'";
            SubQuery subQuery = Filters.subQuery(sql);

            String result = subQuery.toSql(NamingPolicy.NO_CHANGE);

            assertEquals(sql, result);
        }

        @Test
        void testToStringStructuredSubQuery() {
            Collection<String> props = Arrays.asList("id", "name");
            Condition condition = Filters.where(Filters.eq("status", "active"));

            SubQuery subQuery = Filters.subQuery("users", props, condition);

            String result = subQuery.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(result.contains("SELECT"));
            assertTrue(result.contains("id"));
            assertTrue(result.contains("name"));
            assertTrue(result.contains("FROM"));
            assertTrue(result.contains("users"));
            assertTrue(result.contains("WHERE"));
        }

        @Test
        void testToStringStructuredWithoutCondition() {
            Collection<String> props = Arrays.asList("id");

            SubQuery subQuery = Filters.subQuery("products", props, (Condition) null);

            String result = subQuery.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(result.contains("SELECT"));
            assertTrue(result.contains("id"));
            assertTrue(result.contains("FROM"));
            assertTrue(result.contains("products"));
            assertFalse(result.contains("WHERE"));
        }

        @Test
        void testToStringWithNamingPolicyConvertsSelectPropsAndEntity() {
            List<String> props = Arrays.asList("firstName", "lastName");
            SubQuery subQuery = Filters.subQuery("userAccount", props, Filters.eq("isActive", true));

            String result = subQuery.toSql(NamingPolicy.SNAKE_CASE);
            assertTrue(result.contains("first_name, last_name"));
            assertTrue(result.contains("FROM user_account"));
            assertTrue(result.contains("is_active"));
        }

        @Test
        void testToStringWithStructuredQuery() {
            List<String> props = Arrays.asList("id", "name");
            Equal condition = Filters.eq("active", true);
            SubQuery subQuery = Filters.subQuery("users", props, condition);

            String result = subQuery.toString();
            assertTrue(result.contains("SELECT"));
            assertTrue(result.contains("id, name"));
            assertTrue(result.contains("FROM"));
            assertTrue(result.contains("users"));
            assertTrue(result.contains("WHERE"));
            assertTrue(result.contains("active"));
        }

        @Test
        void testComplexSubQuery() {
            List<String> props = Arrays.asList("id", "email", "created");
            And condition = Filters.and(Filters.eq("active", true), Filters.gt("created", "2023-01-01"), Filters.like("email", "%@company.com"));
            SubQuery subQuery = Filters.subQuery("users", props, condition);

            assertEquals("SELECT id, email, created FROM users WHERE ((active = true) AND (created > '2023-01-01') AND (email LIKE '%@company.com'))",
                    subQuery.toString());
            assertEquals(Arrays.asList(true, "2023-01-01", "%@company.com"), subQuery.parameters());
        }

        @Test
        void testComplexSubQueryWithMultipleProperties() {
            Collection<String> props = Arrays.asList("id", "name", "email", "age");
            Condition condition = Filters.and(Filters.eq("status", "active"), Filters.between("age", 18, 65));
            SubQuery subQuery = Filters.subQuery("users", props, condition);

            assertEquals("SELECT id, name, email, age FROM users WHERE ((status = 'active') AND (age BETWEEN 18 AND 65))",
                    subQuery.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(Arrays.asList("active", 18, 65), subQuery.parameters());
        }

        @Test
        void testToSqlEmptyPropNamesListAndEqualsFieldDiffs() throws Exception {
            final SubQuery emptyProps = new SubQuery();
            final Field propNamesField = SubQuery.class.getDeclaredField("propNames");
            propNamesField.setAccessible(true);
            propNamesField.set(emptyProps, List.of());
            assertEquals("SELECT *", emptyProps.toSql(NamingPolicy.NO_CHANGE));

            final SubQuery base = new SubQuery("users", List.of("id"), Filters.eq("active", true));
            assertNotEquals(base, new SubQuery("users", List.of("name"), Filters.eq("active", true)));
            assertNotEquals(base, new SubQuery("users", List.of("id"), Filters.eq("active", false)));
            assertNotEquals(new SubQuery("SELECT ?", List.of(1)), new SubQuery("SELECT ?", List.of(2)));
        }
    }

    @Nested
    class Equality {
        @Test
        void testRawSqlAllowsNullBindingAndIncludesBindingsInIdentity() {
            SubQuery left = Filters.subQuery("SELECT id FROM users WHERE tenant_id = ?", Arrays.asList((Object) null));
            SubQuery equal = Filters.subQuery("SELECT id FROM users WHERE tenant_id = ?", Arrays.asList((Object) null));
            SubQuery different = Filters.subQuery("SELECT id FROM users WHERE tenant_id = ?", Arrays.asList(7));

            assertEquals(Arrays.asList((Object) null), left.parameters());
            assertEquals(left, equal);
            assertEquals(left.hashCode(), equal.hashCode());
            assertNotEquals(left, different);
        }

        @Test
        void testDefaultSubQueryHashTreatsANullEntityNameAsZero() {
            final SubQuery left = new SubQuery();
            final SubQuery right = new SubQuery();

            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testHashCode() {
            SubQuery sq1 = Filters.subQuery("SELECT * FROM users");
            SubQuery sq2 = Filters.subQuery("SELECT * FROM users");

            assertEquals(sq1.hashCode(), sq2.hashCode());
        }

        @Test
        void testHashCodeStructured() {
            Collection<String> props = Arrays.asList("id");
            Condition condition = Filters.eq("active", true);

            SubQuery sq1 = Filters.subQuery("users", props, condition);
            SubQuery sq2 = Filters.subQuery("users", props, condition);

            assertEquals(sq1.hashCode(), sq2.hashCode());
        }

        @Test
        void testEquals() {
            SubQuery sq1 = Filters.subQuery("SELECT * FROM users");
            SubQuery sq2 = Filters.subQuery("SELECT * FROM users");

            assertEquals(sq1, sq2);
        }

        @Test
        void testEqualsAndHashCodeIncludeEntityClass() {
            List<String> props = Arrays.asList("id");
            SubQuery classBased = Filters.subQuery(TestEntity.class, props, Filters.eq("active", true));
            SubQuery nameBased = Filters.subQuery("TestEntity", props, Filters.eq("active", true));

            assertNotEquals(classBased, nameBased);
            assertNotEquals(classBased.hashCode(), nameBased.hashCode());
        }

        @Test
        void testEqualsDifferentSQL() {
            SubQuery sq1 = Filters.subQuery("SELECT * FROM users");
            SubQuery sq2 = Filters.subQuery("SELECT * FROM orders");

            assertNotEquals(sq1, sq2);
        }

        @Test
        void testEqualsDifferentType() {
            SubQuery sq = Filters.subQuery("SELECT * FROM users");

            assertNotEquals(sq, "not a subquery");
        }

        @Test
        void testEqualsNull() {
            SubQuery sq = Filters.subQuery("SELECT * FROM users");

            assertNotEquals(sq, null);
        }

        @Test
        void testEqualsSameInstance() {
            SubQuery sq = Filters.subQuery("SELECT * FROM users");

            assertEquals(sq, sq);
        }

        @Test
        void testEqualsStructured() {
            Collection<String> props = Arrays.asList("id");
            Condition condition = Filters.eq("active", true);

            SubQuery sq1 = Filters.subQuery("users", props, condition);
            SubQuery sq2 = Filters.subQuery("users", props, condition);

            assertEquals(sq1, sq2);
        }

        @Test
        void testEqualsStructuredDifferentEntity() {
            Collection<String> props = Arrays.asList("id");

            SubQuery sq1 = Filters.subQuery("users", props, (Condition) null);
            SubQuery sq2 = Filters.subQuery("orders", props, (Condition) null);

            assertNotEquals(sq1, sq2);
        }

        @Test
        void testRawBindingArraysUseContentEqualityAndConsistentHashCode() {
            // Raw bindings are snapshotted at construction and compared by content: distinct-but-equal arrays make equal subqueries.
            final SubQuery a = new SubQuery("SELECT id FROM users WHERE tags = ?", List.of(new int[] { 1 }));
            final SubQuery b = new SubQuery("SELECT id FROM users WHERE tags = ?", List.of(new int[] { 1 }));

            assertEquals(a, b);
            assertEquals(b, a);
            assertEquals(a.hashCode(), b.hashCode());

            // Different array content -> unequal.
            final SubQuery c = new SubQuery("SELECT id FROM users WHERE tags = ?", List.of(new int[] { 2 }));
            assertNotEquals(a, c);

            // Nested arrays are compared element-wise too.
            final SubQuery d = new SubQuery("SELECT id FROM users WHERE tags = ?", List.of((Object) new Object[] { new int[] { 1 }, "x" }));
            final SubQuery e = new SubQuery("SELECT id FROM users WHERE tags = ?", List.of((Object) new Object[] { new int[] { 1 }, "x" }));
            assertEquals(d, e);
            assertEquals(d.hashCode(), e.hashCode());

            // Non-array bindings still use their own equals (null included).
            final SubQuery f = new SubQuery("SELECT id FROM users WHERE a = ? AND b = ?", Arrays.asList("v", null));
            final SubQuery g = new SubQuery("SELECT id FROM users WHERE a = ? AND b = ?", Arrays.asList("v", null));
            assertEquals(f, g);
            assertEquals(f.hashCode(), g.hashCode());
            assertNotEquals(f, new SubQuery("SELECT id FROM users WHERE a = ? AND b = ?", Arrays.asList("v", "w")));
        }

        @Test
        void testSubQueryInequalityWhenRawParameterCountsDiffer() throws Exception {
            final SubQuery one = new SubQuery("SELECT id FROM account WHERE id = ?", List.of(1));
            final SubQuery same = new SubQuery("SELECT id FROM account WHERE id = ?", List.of(1));
            final SubQuery longer = new SubQuery("SELECT id FROM account WHERE id = ?", List.of(1));
            final Field rawParameters = SubQuery.class.getDeclaredField("rawParameters");
            rawParameters.setAccessible(true);
            rawParameters.set(longer, com.landawn.abacus.util.ImmutableList.of(1, 2));

            assertEquals(one, same);
            assertNotEquals(one, longer);
            assertNotEquals(longer, one);
        }

        @Test
        void testTableReferenceWithHashPreservesLineBreakBeforeAlias() {
            assertEquals("SELECT id FROM tab_name#c\nx", new SubQuery("tabName#c\n x", "id", null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM tab_name#c\nx", new SubQuery("tabName#c /*\n*/ x", "id", null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT id FROM tab_name#c x\n", new SubQuery("tabName#c x /* \n */", "id", null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testProjectionWithHashAndLaterSlashCommentPreservesLineBreak() {
            final String rendered = new SubQuery("t", List.of("flagBits # mask\n + firstName // note\n + lastName AS x"), null).toSql(NamingPolicy.SNAKE_CASE);
            assertTrue(rendered.contains("// note\n"), rendered);
            assertTrue(rendered.contains("first_name"), rendered);
            assertTrue(rendered.contains("last_name"), rendered);
            assertTrue(rendered.endsWith(" AS x FROM t"), rendered);
        }

        @Test
        void testParenthesizedAndSpacedArraySubscriptsKeepLiteralsAndConvertIdentifiers() {
            assertEquals("SELECT (ARRAY[firstCol])[']  as  x'] FROM u",
                    new SubQuery("u", List.of("(ARRAY[firstCol])[']  as  x']"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT (ARRAY[first_col])[']  as  x'] FROM u",
                    new SubQuery("u", List.of("(ARRAY[firstCol])[']  as  x']"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT (ARRAY[first_col])[my_idx] AS resultName FROM u",
                    new SubQuery("u", List.of("(ARRAY[firstCol])[myIdx] AS resultName"), null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT ARRAY [']  as  x'] FROM u", new SubQuery("u", List.of("ARRAY [']  as  x']"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT array [first_col] FROM u", new SubQuery("u", List.of("ARRAY [firstCol]"), null).toSql(NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testArrayCommentsAndLiteralsPreserveProjectionBoundaries() {
            for (final String gap : List.of(" /* hi */ ", " -- hi\n ", " /* a */ /* b */ ")) {
                final String array = "ARRAY" + gap + "[']  as  x']";
                final SubQuery query = new SubQuery("t", array + " AS valueAlias, lastName", null);
                assertEquals(List.of(array + " AS valueAlias", "lastName"), query.selectPropNames());
                assertEquals("SELECT " + array + " AS valueAlias, lastName FROM t", query.toSql(NamingPolicy.NO_CHANGE));
                final String converted = query.toSql(NamingPolicy.SNAKE_CASE);
                assertTrue(converted.contains("[']  as  x'] AS valueAlias, last_name"), converted);
            }
        }

        @Test
        void testArrayProjectionArityUsesExpressionBrackets() {
            final String matrix = "ARRAY [[firstName, lastName],[lastName, firstName]]";
            final SubQuery scalar = new SubQuery("t", matrix, null);
            assertEquals(List.of(matrix), scalar.selectPropNames());
            assertEquals("SELECT array [[first_name, last_name],[last_name, first_name]] FROM t", scalar.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(scalar, new Equal("x", scalar).propValue());
            for (final String array : List.of("ARRAY [']']", "(ARRAY[firstCol])[']']", "(ARRAY[firstCol])[1][']']")) {
                final SubQuery pair = new SubQuery("t", array + ", lastName", null);
                assertEquals(List.of(array, "lastName"), pair.selectPropNames());
                assertThrows(IllegalArgumentException.class, () -> new Equal("x", pair));
            }
        }

        @Test
        void testManyArrayGroupsAndScalarBracketAliases() {
            final String expression = "(ARRAY[firstName])[myIdx] + ".repeat(800) + "0 AS total";
            final String expected = "(ARRAY[first_name])[my_idx] + ".repeat(800) + "0 AS total";
            assertEquals("SELECT " + expected + " FROM t", new SubQuery("t", expression, null).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(List.of("SUM(x)[Bob's total]", "lastName"), new SubQuery("t", "SUM(x)[Bob's total], lastName", null).selectPropNames());
        }

        @Test
        void testImplicitAliasWithTrailingNewlineDoesNotInjectNewlineBeforeAlias() {
            assertEquals("SELECT \"a#b\" myAlias FROM t", new SubQuery("t", List.of("\"a#b\" myAlias\n"), null).toSql(NamingPolicy.NO_CHANGE));
            assertEquals("SELECT \"a#b\"\n myAlias FROM t", new SubQuery("t", List.of("\"a#b\"\n myAlias"), null).toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testRawSubQueryReportsUnterminatedBlockCommentAndAmbiguousMarkerInsteadOfCommentOnly() {
            final IllegalArgumentException unclosed = assertThrows(IllegalArgumentException.class, () -> new SubQuery("/* unclosed"));
            assertTrue(unclosed.getMessage().contains("unterminated block comment"), unclosed.getMessage());

            final IllegalArgumentException marker = assertThrows(IllegalArgumentException.class, () -> new SubQuery("-- #{b,jdbcTypeName='}"));
            assertTrue(marker.getMessage().contains("MyBatis"), marker.getMessage());
        }
    }

    /** The index of the alias keyword when {@code //} and {@code #} start comments in the whole item. */
    private static int aliasKeywordIndex(final String item) throws Exception {
        final var method = SubQuery.class.getDeclaredMethod("indexOfTopLevelAliasKeyword", String.class, int.class);
        method.setAccessible(true);
        return (Integer) method.invoke(null, item, item.length());
    }

    private static final class SinglePropEntity {
        private long id;
    }

    @Table(name = "audit_logs", alias = "auditLog")
    public static class AuditLogAliasEntity {
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    @Table(name = "person", alias = "p")
    public static class MappedColumnEntity {
        @com.landawn.abacus.annotation.Column("\"a.b\"")
        private String dotted;
        @com.landawn.abacus.annotation.Column("COALESCE(x, 'N')")
        private String expr;

        public String getDotted() {
            return dotted;
        }

        public void setDotted(final String dotted) {
            this.dotted = dotted;
        }

        public String getExpr() {
            return expr;
        }

        public void setExpr(final String expr) {
            this.expr = expr;
        }
    }

    @Table(name = "person", alias = "p")
    public static class PersonEntity {
        private String firstName;
        private String lastName;
        @com.landawn.abacus.annotation.Column("EMAIL")
        private String emailAddress;

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }

        public String getLastName() {
            return lastName;
        }

        public void setLastName(final String lastName) {
            this.lastName = lastName;
        }

        public String getEmailAddress() {
            return emailAddress;
        }

        public void setEmailAddress(final String emailAddress) {
            this.emailAddress = emailAddress;
        }
    }

    // Helper test class
    private static class TestEntity {
        @SuppressWarnings("unused")
        private Long id;
    }

    @Table(name = "audit_log_entries", alias = "ale")
    static class AuditEventEntity {
        private Long eventId;

        public Long getEventId() {
            return eventId;
        }

        public void setEventId(final Long eventId) {
            this.eventId = eventId;
        }
    }

    @Table(name = "profile", alias = "a USE INDEX (i)")
    public static class HintedAliasProfile {
        private long id;
        @com.landawn.abacus.annotation.Column(name = "archived_name")
        private String fullName;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getFullName() {
            return fullName;
        }

        public void setFullName(final String fullName) {
            this.fullName = fullName;
        }
    }

    @Table(name = "users", alias = "u")
    public static class MappedEmailEntity {
        @com.landawn.abacus.annotation.Column("email_col")
        private String emailAddress;

        public String getEmailAddress() {
            return emailAddress;
        }

        public void setEmailAddress(final String emailAddress) {
            this.emailAddress = emailAddress;
        }
    }
}
