/*
 * Copyright (c) 2015, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.query;

import static com.landawn.abacus.util.SK._PARENTHESIS_L;
import static com.landawn.abacus.util.SK._PARENTHESIS_R;
import static com.landawn.abacus.util.SK._SPACE;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.condition.AbstractBetween;
import com.landawn.abacus.query.condition.AbstractCondition;
import com.landawn.abacus.query.condition.AbstractIn;
import com.landawn.abacus.query.condition.AbstractInSubQuery;
import com.landawn.abacus.query.condition.Between;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Cell;
import com.landawn.abacus.query.condition.ComposableCell;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Having;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.InSubQuery;
import com.landawn.abacus.query.condition.Join;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Not;
import com.landawn.abacus.query.condition.NotBetween;
import com.landawn.abacus.query.condition.NotIn;
import com.landawn.abacus.query.condition.NotInSubQuery;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.OperationType;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * A fluent SQL builder that extends {@link AbstractQueryBuilder} with concrete SQL generation,
 * including condition rendering, operator handling, and NULL semantics.
 *
 * <p>Create a separate builder for each query. Instances are single-use and are not thread-safe.
 * {@link #build()} returns SQL and supplied values in binding order. {@link #toSubQuery()} captures
 * a reusable SELECT operand. Both operations consume the builder once final rendering begins.
 * If a qualified JOIN still needs its {@code on(...)} or {@code using(...)} connector, supply
 * the connector and retry. A parent query can rename generated parameters in a captured operand
 * to avoid collisions with its own bindings.</p>
 *
 * <p>Use one of the predefined {@link Dsl} constants based on the desired parameter style and naming
 * convention. The constant name encodes both the parameter style and the identifier naming policy. The
 * parameter style is given by a leading {@code P} (positional {@code ?}), {@code N} (named {@code :name}),
 * or {@code M} (MyBatis/iBATIS {@code #{name}}); the raw/un-parameterized family (which inlines literal
 * values) has no such leading style letter and instead ends in the literal {@code SB}. The naming policy is
 * encoded by a two-letter code: {@code SB}=no change, {@code SC}=snake_case, {@code AC}=SCREAMING_SNAKE_CASE,
 * {@code LC}=lowerCamelCase. For the parameterized families the naming code is the suffix (e.g. {@code PSC}
 * = positional {@code ?} + snake_case), while the raw family puts the naming code first (e.g. {@code SCSB}
 * = snake_case + raw, {@code ACSB} = SCREAMING_SNAKE_CASE + raw, {@code LCSB} = lowerCamelCase + raw).
 * The raw-SQL ({@code *CSB}) family is deprecated due to SQL-injection risk; the MyBatis-style ({@code M*})
 * family is also deprecated &mdash; prefer the named ({@code N*}) family instead.</p>
 *
 * <p>Each Example cell below is the literal output of
 * {@code select("firstName").from("account").where(Filters.eq("id", 1)).build().query()} under that
 * constant. In this example the builder adds {@code AS "firstName"} when the naming policy changes
 * the column text. {@link #from(String)} leaves table names independent of the naming policy, strips
 * outer padding and ends a trailing line comment with a newline.</p>
 * <table border="1">
 *   <caption>Predefined Dsl constants</caption>
 *   <tr><th>Constant</th><th>Parameters</th><th>Naming</th><th>Example</th></tr>
 *   <tr><td>{@link Dsl#SCSB}</td><td>inlined values (deprecated)</td><td>snake_case</td><td>{@code SELECT first_name AS "firstName" FROM account WHERE id = 1}</td></tr>
 *   <tr><td>{@link Dsl#ACSB}</td><td>inlined values (deprecated)</td><td>SCREAMING_SNAKE_CASE</td><td>{@code SELECT FIRST_NAME AS "firstName" FROM account WHERE ID = 1}</td></tr>
 *   <tr><td>{@link Dsl#LCSB}</td><td>inlined values (deprecated)</td><td>camelCase</td><td>{@code SELECT firstName FROM account WHERE id = 1}</td></tr>
 *   <tr><td>{@link Dsl#PSB}</td><td>{@code ?}</td><td>no change</td><td>{@code SELECT firstName FROM account WHERE id = ?}</td></tr>
 *   <tr><td>{@link Dsl#PSC}</td><td>{@code ?}</td><td>snake_case</td><td>{@code SELECT first_name AS "firstName" FROM account WHERE id = ?}</td></tr>
 *   <tr><td>{@link Dsl#PAC}</td><td>{@code ?}</td><td>SCREAMING_SNAKE_CASE</td><td>{@code SELECT FIRST_NAME AS "firstName" FROM account WHERE ID = ?}</td></tr>
 *   <tr><td>{@link Dsl#PLC}</td><td>{@code ?}</td><td>camelCase</td><td>{@code SELECT firstName FROM account WHERE id = ?}</td></tr>
 *   <tr><td>{@link Dsl#NSB}</td><td>{@code :name}</td><td>no change</td><td>{@code SELECT firstName FROM account WHERE id = :id}</td></tr>
 *   <tr><td>{@link Dsl#NSC}</td><td>{@code :name}</td><td>snake_case</td><td>{@code SELECT first_name AS "firstName" FROM account WHERE id = :id}</td></tr>
 *   <tr><td>{@link Dsl#NAC}</td><td>{@code :name}</td><td>SCREAMING_SNAKE_CASE</td><td>{@code SELECT FIRST_NAME AS "firstName" FROM account WHERE ID = :id}</td></tr>
 *   <tr><td>{@link Dsl#NLC}</td><td>{@code :name}</td><td>camelCase</td><td>{@code SELECT firstName FROM account WHERE id = :id}</td></tr>
 *   <tr><td>{@link Dsl#MSB}</td><td>{@code #{name}} (deprecated)</td><td>no change</td><td>{@code SELECT firstName FROM account WHERE id = #{id}}</td></tr>
 *   <tr><td>{@link Dsl#MSC}</td><td>{@code #{name}} (deprecated)</td><td>snake_case</td><td>{@code SELECT first_name AS "firstName" FROM account WHERE id = #{id}}</td></tr>
 *   <tr><td>{@link Dsl#MAC}</td><td>{@code #{name}} (deprecated)</td><td>SCREAMING_SNAKE_CASE</td><td>{@code SELECT FIRST_NAME AS "firstName" FROM account WHERE ID = #{id}}</td></tr>
 *   <tr><td>{@link Dsl#MLC}</td><td>{@code #{name}} (deprecated)</td><td>camelCase</td><td>{@code SELECT firstName FROM account WHERE id = #{id}}</td></tr>
 * </table>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // SELECT with conditions
 * String selectSql = PSC.select("firstName", "lastName")
 *     .from("users")
 *     .where(Filters.equal("department", "Engineering"))
 *     .orderBy("lastName")
 *     .build().query();
 *
 * // INSERT from entity
 * String insertSql = PSC.insert(user).into("users").build().query();
 *
 * // Supply values for both assignments and the predicate.
 * var update = PSC.update("users")
 *     .set("status", "active", "lastModified", timestamp)
 *     .where(Filters.equal("id", userId))
 *     .build();
 * // update.query() returns UPDATE users SET status = ?, last_modified = ? WHERE id = ?
 * // update.parameters() contains ["active", timestamp, userId] in that order.
 *
 * // Named parameters (NSC generates :name placeholders)
 * String namedSql = NSC.select("*")
 *     .from("orders")
 *     .where(Filters.between("orderDate", startDate, endDate))
 *     .build().query();
 * // Output: SELECT * FROM orders WHERE order_date BETWEEN :minOrderDate AND :maxOrderDate
 * }</pre>
 *
 * @see AbstractQueryBuilder
 * @see Filters
 * @see Condition
 */
public class SqlBuilder extends AbstractQueryBuilder<SqlBuilder> { // NOSONAR

    /**
     * Constructs a new SqlBuilder with the specified SqlDialect.
     *
     * @param sqlDialect the complete rendering and tokenizer configuration for this builder; a {@code null} dialect is
     *        treated as an all-defaults dialect (see {@link AbstractQueryBuilder#AbstractQueryBuilder(SqlDialect)})
     */
    protected SqlBuilder(final SqlDialect sqlDialect) {
        super(sqlDialect);
    }

    /**
     * Renders the given condition into the SQL being built and appends it to the internal buffer.
     *
     * <p>This is the concrete condition-rendering implementation for the SQL family of builders.
     * It dispatches on the runtime type of {@code cond} and handles {@link Binary}, any
     * {@link com.landawn.abacus.query.condition.AbstractBetween} ({@link Between}, {@link NotBetween}, or a custom subclass),
     * any {@link AbstractIn} ({@link In}, {@link NotIn}, or a custom subclass),
     * any {@link AbstractInSubQuery} ({@link InSubQuery}, {@link NotInSubQuery}, or a custom subclass),
     * {@link Where}, {@link Having}, {@link Using}, {@link Cell}, {@link ComposableCell}, {@link Junction},
     * {@link SubQuery} and {@link SqlExpression}. Binary conditions with a {@code null} value and an
     * {@code EQUAL}/{@code IS} (or {@code NOT_EQUAL}/{@code NOT_EQUAL_ANSI}/{@code IS_NOT}) operator
     * are rendered as {@code IS NULL}/{@code IS NOT NULL} respectively. Binary conditions whose operator is
     * {@code IN}/{@code NOT IN} and whose value is a {@code Collection} are rendered as a full IN list
     * ({@code col IN (?, ?, ...)}), identically to {@link In}/{@link NotIn}. The built-in renderer
     * traverses nested {@code AND}, {@code OR} and {@code NOT} predicates iteratively. Sub-query parameters (including the positional bindings of a raw
     * {@code SubQuery(String, Collection)}) are merged into this builder's parameter list. Bound raw sub-queries
     * also retain the enclosing builder's parameter-policy requirement when it is later composed into another query. The positional
     * {@code ?} placeholders of such a raw sub-query follow this builder's SQL policy: under
     * {@code PARAMETERIZED_SQL} they stay as {@code ?} and the bindings are appended to the parameter list;
     * under {@code NAMED_SQL}/{@code IBATIS_SQL} they are rewritten, in order, to the next collision-safe
     * generated names ({@code :param}, {@code :param_2}, ... / {@code #{param}}, ...) so the statement never
     * mixes parameter styles, and the bindings are appended in that order; under {@code RAW_SQL} each one is
     * replaced by the literal rendering of its binding (exactly as a structured condition's value is inlined:
     * strings quoted and escaped, {@code null} as the {@code null} literal) and nothing
     * is added to the parameter list (see {@link #renameRawSubQueryPlaceholders(String, List)}). A {@link SqlExpression}
     * or raw {@code SubQuery} binding never reaches this step: {@code SubQuery(String, Collection)} writes it into the
     * text at construction, so it renders identically under every policy. Subquery text
     * ending in a line comment receives a terminating line feed before a closing parenthesis or subsequent
     * clause is appended. An empty
     * {@link Junction} renders as its Boolean identity ({@code 1 = 1} for AND, {@code 1 = 0} for OR),
     * exactly as {@code Junction.toSql} does.</p>
     *
     * @param cond the condition to render; must not be {@code null} and must be one of the supported condition types
     * @throws IllegalStateException if this builder is closed, a structured subquery is incomplete or contains duplicate or
     *         out-of-order clauses, an overridden {@link #createSubQueryBuilder(SqlDialect)} returns an invalid builder
     *         ({@code null}, {@code this}, closed, already used, or with an incompatible {@link SqlDialect}), or a
     *         named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if {@code cond} is {@code null} or an unsupported condition type; if a rendered column
     *         name contains a SQL comment token, leaves a quote open, or would expand a sub-entity in a predicate (use a scalar property path
     *         such as {@code address.city} instead); if a {@link SqlExpression} is blank or contains only comments under this
     *         builder's tokenizer (for example a leading {@code #name}, which is a hash comment except under SQL Server
     *         and PostgreSQL dialects) or contains an ambiguous MyBatis marker (see {@link QueryUtil#hasAmbiguousMyBatisMarker(String)});
     *         if a raw expression on MySQL, MariaDB or the default dialect contains an executable comment rejected by
     *         {@link QueryUtil#hasExecutableCommentHidingDelimiter(String)};
     *         if a customized {@code IN}/{@code NOT IN} condition supplies no membership values;
     *         if a {@link Using} condition
     *         renders a table- or schema-qualified column name; if a
     *         structured {@link SubQuery} (one not defined by raw SQL) has no selected property/column names, or its entity
     *         class maps to a table name that {@link #from(Class)} rejects (one containing an unterminated block comment, or
     *         ending inside a line comment under this builder's dialect, such as {@code t -- note} or {@code #tmp} on MySQL);
     *         or if, under {@code NAMED_SQL}/{@code IBATIS_SQL}/{@code RAW_SQL}, the positional placeholder count
     *         of a bound raw sub-query cannot be matched to its bindings. Placeholder detection follows
     *         {@link ParsedSql}: array-subscript bindings are included, while JSON operators and quoted or
     *         commented question marks are excluded. A builder-backed subquery must use a compatible parameter policy.
     *         Plain raw subqueries, builder-backed snapshots, and structured subqueries with raw clauses must not contain
     *         unquoted semicolons (and snapshots and structured subqueries with raw clauses must be single SELECT
     *         statements), and no subquery may close an open MyBatis <code>#{...}</code> marker left by preceding SQL.
     *         A raw clause must also balance parentheses and have no unbound parameters.
     *         RAW_SQL values must be finite and numeric values must have decimal SQL literal syntax.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    @Override
    protected void appendCondition(final Condition cond) {
        assertNotClosed();
        N.checkArgNotNull(cond, cs.cond);

        if (cond instanceof final Binary binary) {
            final Operator op = N.checkArgNotNull(binary.operator(), cs.operator);
            final String propName = binary.propName();
            final Object propValue = binary.propValue();

            // A Binary built via Filters.binary(prop, IN/NOT_IN, collection) stores a normalized List, and a Binary
            // subclass overriding operator()/propValue() may supply any Collection (matching Binary.toSqlWithOperator).
            // Render it as a real IN clause -- "col IN (?, ?, ...)" -- instead of binding the collection as one parameter.
            if ((op == Operator.IN || op == Operator.NOT_IN) && propValue instanceof final Collection<?> inValues) {
                appendInClause(binary, propName, op, inValues instanceof final List<?> list ? list : new ArrayList<>(inValues));
                return;
            }

            appendPredicateColumn(propName);

            if (propValue == null && (op == Operator.EQUAL || op == Operator.IS)) {
                _sb.append(_SPACE);
                _sb.append(SK.IS_NULL);
                return;
            } else if (propValue == null && (op == Operator.NOT_EQUAL || op == Operator.NOT_EQUAL_ANSI || op == Operator.IS_NOT)) {
                _sb.append(_SPACE);
                _sb.append(SK.IS_NOT_NULL);
                return;
            }

            _sb.append(_SPACE);
            _sb.append(op.toString());
            _sb.append(_SPACE);
            setParameter(propName, propValue);
        } else if (cond instanceof final AbstractBetween bt) {
            // Handles Between, NotBetween and any other AbstractBetween subclass; the operator is carried by bt.operator().
            appendBetweenClause(bt.propName(), bt.operator(), bt.minValue(), bt.maxValue());
        } else if (cond instanceof final AbstractIn anyIn) {
            // Handles both In and NotIn; the IN / NOT IN operator is carried by anyIn.operator().
            // Row-value mode must be dispatched explicitly (not on the property-name count): a
            // single-prop row-value condition ("(id) IN ((1), (2))") still carries tuple rows,
            // which the scalar path would bind whole as single parameters.
            final List<String> inPropNames = anyIn.propNames();
            N.checkArgNotEmpty(inPropNames, cs.propNames);

            if (anyIn.usesRowValueConstructor() || inPropNames.size() > 1) {
                appendMultiColumnInClause(anyIn, inPropNames);
            } else {
                appendInClause(anyIn, inPropNames.get(0), anyIn.operator(), anyIn.values());
            }
        } else if (cond instanceof final AbstractInSubQuery anyInSubQuery) {
            // Handles both InSubQuery and NotInSubQuery; the IN / NOT IN operator is carried by anyInSubQuery.operator().
            appendInSubQueryClause(anyInSubQuery.propNames(), anyInSubQuery.operator(), anyInSubQuery.subQuery());
        } else if (cond instanceof final Using using) {
            // Rendered through appendUsingClause so a Using condition emits exactly what using(...) does:
            // the USING keyword, entity mappings resolved without this builder's table alias (SQL rejects a
            // qualified name there), and the unqualified-name check. Render validated Using columns individually
            // (matching AbstractQueryBuilder.using(Collection)) so dialect-specific syntax in one column
            // (such as "[:a--b]") cannot swallow subsequent columns inside a joined SqlExpression.
            final Using checked = using.validatedSnapshot();
            if (checked != null) {
                appendUsingColumns(checked.columnNames(), true);
            } else {
                final Condition inner = N.checkArgNotNull(using.condition(), cs.cond);
                appendUsingClause(() -> appendCondition(inner));
            }
        } else if (cond instanceof Where || cond instanceof Having) {
            // These cells render as "KEYWORD condition" without the wrapping parentheses added by the
            // generic Cell branch below. Using is handled separately above for the same reason.
            final Cell cell = (Cell) cond;
            final Operator op = N.checkArgNotNull(cell.operator(), cs.operator);
            final Condition inner = N.checkArgNotNull(cell.condition(), cs.condition);

            appendSpaceIfNeeded();
            _sb.append(op.toString()).append(_SPACE);

            appendCondition(inner);
        } else if (cond instanceof final Cell cell) {
            appendParenthesizedCondition(cell.operator(), cell.condition());
        } else if (cond instanceof Junction || (cond instanceof Not && getClass() == SqlBuilder.class)) {
            // A subclass calling super.appendCondition(not) must not be dispatched back to its override
            // for the same NOT node. Its children still use normal virtual dispatch.
            appendBooleanPredicate(cond);
        } else if (cond instanceof final ComposableCell cell) {
            appendParenthesizedCondition(cell.operator(), cell.condition());
        } else if (cond instanceof final SubQuery subQuery) {
            // Snapshot rawSql() once so a custom SubQuery subclass cannot swap SQL text between
            // validation and placeholder rewriting, and defer condition() to the structured branch.
            final String rawSql;

            if (subQuery instanceof final SubQuerySnapshot subQuerySnapshot) {
                appendSubQuerySnapshot(subQuerySnapshot);
            } else if (Strings.isNotEmpty(rawSql = subQuery.rawSql())) {
                // A raw sub-query may carry positional JDBC bindings (SubQuery(String, Collection)); merge
                // them in placeholder order so the parent's parameter list lines up with the rendered
                // placeholders. Under NAMED_SQL / IBATIS_SQL the raw "?"s are first rewritten to generated
                // names so the statement does not mix parameter styles (see renameRawSubQueryPlaceholders).
                // Under RAW_SQL the "?"s are replaced by the bindings' literal renderings, so nothing is bound.
                final List<Object> rawParameters = subQuery.parameters();
                // Pre-check before rewriting placeholders so a rejected raw subquery cannot invoke a custom
                // named-parameter handler or mutate naming state (matching the structured SubQuery path below).
                checkDoesNotCloseOpenMyBatisMarker(_sb, rawSql, "A raw subquery");
                if (_sqlPolicy == SqlPolicy.IBATIS_SQL && N.notEmpty(rawParameters) && QueryUtil.unclosedMyBatisMarkerState(_sb) == 1) {
                    throw new IllegalArgumentException("A raw subquery must not contain '}' while the preceding SQL leaves a MyBatis #{...} marker open");
                }
                final String rawQuery = renameRawSubQueryPlaceholders(rawSql, rawParameters);
                // Re-check after rewriting in case a custom NAMED_SQL handler or RAW_SQL literal introduces '}'.
                checkDoesNotCloseOpenMyBatisMarker(_sb, rawQuery, "A raw subquery");

                appendSqlFragment(rawQuery);

                if (N.notEmpty(rawParameters) && _sqlPolicy != SqlPolicy.RAW_SQL) {
                    // The rendered statement now carries placeholders bound under this builder's policy, so a
                    // later composition (a sibling set operation, a derived table, a reusable snapshot) must
                    // not combine it with a parent using a different one. Under NAMED_SQL / IBATIS_SQL the
                    // rewrite above already set the flag through nextNamedParameterName; this also covers
                    // PARAMETERIZED_SQL, where the raw "?"s are kept verbatim and nothing else records them.
                    // Testing the bindings is enough: the public SubQuery(String) constructor rejects unbound
                    // placeholders, so a raw sub-query without parameters holds no "?" to preserve.
                    _hasGeneratedParameterPlaceholder = true;
                    QueryUtil.appendBindings(_parameters, rawParameters);
                }
            } else {
                final Condition subCond = subQuery.condition();
                final SqlBuilder subBuilder = newSubQueryBuilder(subQuery);

                try {
                    seedStructuredNamedParameterOccurrences(subBuilder);

                    if (subCond instanceof final SqlExpression tail) {
                        // SubQuery wraps predicates in Where. An unwrapped expression already
                        // starts with a clause keyword and must retain its original spelling.
                        subBuilder.append(tail.literal());
                    } else if (subCond instanceof final Join join) {
                        subBuilder.append(Criteria.builder().join(join).build());
                    } else if (subCond != null) {
                        subBuilder.append(subCond);
                    }

                    final SP subSP = subBuilder.build();
                    if (subCond instanceof SqlExpression) {
                        checkRawClauseSubQuery(subSP.query());
                    }
                    // Validate before adopting named-parameter state so a rejected subquery cannot mutate parent naming state.
                    checkDoesNotCloseOpenMyBatisMarker(_sb, subSP.query(), "A structured subquery");
                    adoptStructuredNamedParameterOccurrences(subBuilder);

                    appendSqlFragment(subSP.query());

                    QueryUtil.appendBindings(_parameters, subSP.parameters());
                } catch (final Throwable e) { // NOSONAR - also a checked exception thrown sneakily by a named-parameter handler,
                    // which would otherwise skip the release and leak the pooled buffer and the active-builder count.
                    Dsl.releaseFailedBuilder(subBuilder, e);
                    throw e;
                } finally {
                    subBuilder.clearStructuredNamingScope();
                }
            }
        } else if (cond instanceof SqlExpression) {
            appendStringExpr(((SqlExpression) cond).literal(), false);
        } else {
            throw new IllegalArgumentException("Unsupported condition type: " + cond.getClass().getName());
        }
    }

    /** Walks Boolean predicates in binding order. A NOT chain needs only a count of its closing parentheses. */
    private void appendBooleanPredicate(final Condition root) {
        // Capture each Junction's operator once on entry so a dynamic operator() override cannot mix
        // unparenthesized operators within one junction (matching Junction.toSql) or re-validate per sibling.
        record Parent(Operator operator, List<Condition> operands, int next, int closingParens, Parent previous) {
        }

        final boolean builtIn = getClass() == SqlBuilder.class;
        Operator currentOp;
        List<Condition> operands;

        if (root instanceof final Junction junction) {
            currentOp = N.checkArgNotNull(junction.operator(), cs.operator);
            operands = junction.conditions();
        } else {
            // Walk a NOT root as a single operand. A single operand is never wrapped, so the operator is not rendered.
            currentOp = Operator.AND;
            operands = List.of(root);
        }

        Parent parent = null;
        int index = 0;

        while (true) {
            if (N.isEmpty(operands)) {
                _sb.append(currentOp == Operator.OR ? "1 = 0" : "1 = 1");
            } else if (index < operands.size()) {
                // Cassandra accepts "(a) AND (b)" but rejects the extra parentheses around the whole junction.
                final boolean wrap = operands.size() > 1;
                if (index > 0) {
                    _sb.append(_SPACE).append(currentOp).append(_SPACE);
                }
                if (wrap) {
                    _sb.append(_PARENTHESIS_L);
                }

                Condition child = operands.get(index++);
                int closingParens = wrap ? 1 : 0;
                if (builtIn) {
                    // Calling appendCondition for each NOT would re-enter this traversal for alternating NOT/AND trees.
                    while (child instanceof final Not not) {
                        final Condition inner = N.checkArgNotNull(not.condition(), cs.condition);
                        appendParenthesizedOperator(not.operator());
                        closingParens++;
                        child = inner;
                    }
                    if (child instanceof final Junction nested) {
                        final Operator nestedOp = N.checkArgNotNull(nested.operator(), cs.operator);
                        if (closingParens > 0) {
                            parent = new Parent(currentOp, operands, index, closingParens, parent);
                        }
                        currentOp = nestedOp;
                        operands = nested.conditions();
                        index = 0;
                        continue;
                    }
                }

                // Subclasses retain their appendCondition hook for every child, including nested junctions and NOTs.
                appendCondition(child);
                if (closingParens > 0) {
                    _sb.repeat(_PARENTHESIS_R, closingParens);
                }
                continue;
            }

            if (parent == null) {
                return;
            }

            _sb.repeat(_PARENTHESIS_R, parent.closingParens());
            currentOp = parent.operator();
            operands = parent.operands();
            index = parent.next();
            parent = parent.previous();
        }
    }

    /**
     * Renders a {@code BETWEEN} / {@code NOT BETWEEN} clause, e.g. {@code col BETWEEN :minCol AND :maxCol}.
     * Under the named and iBATIS SQL policies (and in subclasses, whose setters may inspect the names) the bound
     * parameter names are {@code min}/{@code max} plus the property name with any table-alias prefix stripped;
     * otherwise both bounds are bound under the property name itself.
     *
     * @param propName the property/column name
     * @param operator the operator ({@link Operator#BETWEEN} or {@link Operator#NOT_BETWEEN})
     * @param minValue the lower bound (inclusive)
     * @param maxValue the upper bound (inclusive)
     * @throws IllegalStateException if this builder is closed, a nested structured subquery has incomplete or out-of-order clauses,
     *         or a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if a rendered column is blank, contains a SQL comment token, or leaves a quote open, or a nested condition, subquery,
     *         or raw numeric literal is rejected as described by {@link #appendCondition(Condition)}
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if a configured named-parameter handler or a raw value's custom string conversion throws an unchecked exception
     */
    private void appendBetweenClause(final String propName, final Operator operator, final Object minValue, final Object maxValue) {
        N.checkArgNotNull(operator, cs.operator);
        appendPredicateColumn(propName);

        _sb.append(_SPACE);
        _sb.append(operator.toString());
        _sb.append(_SPACE);

        // Strip any table-alias prefix (e.g. "ord.orderDate" -> "orderDate") so the
        // synthesized "minX"/"maxX" parameter names remain valid identifiers.
        // The built-in positional/raw setters do not use parameter names. Subclasses keep
        // the original min/max names because an overridden setter may inspect them.
        final boolean needsNames = _sqlPolicy == SqlPolicy.NAMED_SQL || _sqlPolicy == SqlPolicy.IBATIS_SQL || getClass() != SqlBuilder.class;
        final String cap = needsNames ? Strings.capitalize(sanitizeNamedParameterName(propName)) : null;

        setParameter(needsNames ? "min" + cap : propName, minValue);

        _sb.append(_SPACE);
        _sb.append(SK.AND);
        _sb.append(_SPACE);

        setParameter(needsNames ? "max" + cap : propName, maxValue);
    }

    /**
     * Renders a single-column {@code IN} / {@code NOT IN} value list, e.g. {@code col IN (?, ?, ...)}.
     * Under the named and iBATIS SQL policies each value is bound with an indexed parameter name
     * ({@code col1}, {@code col2}, ...).
     *
     * @param membership the source of the membership values
     * @param propName the property/column name
     * @param operator the operator ({@link Operator#IN} or {@link Operator#NOT_IN})
     * @param values the membership values (must not be {@code null} or empty)
     * @throws IllegalStateException if this builder is closed, a nested structured subquery has incomplete or out-of-order clauses,
     *         or a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty (possible only for a customized condition that
     *         bypasses the constructor checks), a rendered column is blank, contains a SQL comment token, or leaves a quote open, or a nested condition, subquery,
     *         or raw numeric literal is rejected as described by {@link #appendCondition(Condition)}
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if a configured named-parameter handler or a raw value's custom string conversion throws an unchecked exception
     */
    private void appendInClause(final Condition membership, final String propName, final Operator operator, final List<?> values) {
        N.checkArgNotNull(operator, cs.operator);
        // A customized condition can bypass the constructor checks. Reject an empty list consistently with
        // appendMultiColumnInClause because IN () is not portable, even though SQLite accepts it.
        N.checkArgNotEmpty(values, cs.values);
        appendPredicateColumn(propName);

        _sb.append(_SPACE);
        _sb.append(operator.toString());
        _sb.append(SK.SPACE_PARENTHESIS_L);

        if (!appendPositionalInValues(membership, propName, values)) {
            final boolean indexedParamName = _sqlPolicy == SqlPolicy.NAMED_SQL || _sqlPolicy == SqlPolicy.IBATIS_SQL;
            String baseParamName = null;

            if (indexedParamName) {
                final String sanitized = sanitizeNamedParameterName(propName);
                baseParamName = Strings.isEmpty(sanitized) ? "param" : sanitized;
            }

            final int len = values.size();
            if (indexedParamName && len > 10 && getClass() == SqlBuilder.class && AbstractCondition.hasPlainMembershipValues(membership)) {
                QueryUtil.ensureParameterCapacity(_parameters, len);
                if (appendInitialNamedInValues(baseParamName, values)) {
                    _sb.append(SK._PARENTHESIS_R);
                    return;
                }
            }

            for (int i = 0; i < len; i++) {
                if (i > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                if (indexedParamName) {
                    setParameter(baseParamName + (i + 1), values.get(i));
                } else {
                    setParameter(propName, values.get(i));
                }
            }
        }

        _sb.append(SK._PARENTHESIS_R);
    }

    /**
     * Bulk-binds a {@code PARAMETERIZED_SQL} IN list. Each run of plain values is
     * copied directly into the parameter list, leaving condition elements at their original positions.
     * Small mixed lists, custom builders and live condition values retain individual setter calls.
     *
     * @param membership the source of the membership values
     * @param propName the property/column name the values are bound for
     * @param values the membership values, possibly containing {@link Condition} elements
     * @return {@code true} if the value list was rendered and bound here, {@code false} if nothing was rendered
     * @throws IllegalArgumentException if a condition in {@code values} contains an unsupported condition type, an unsafe column, or an incompatible subquery
     * @throws IllegalStateException if rendering a condition in {@code values} encounters an incomplete or out-of-order structured subquery
     * @throws UnsupportedOperationException if a structured subquery's entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    private boolean appendPositionalInValues(final Condition membership, final String propName, final List<?> values) {
        final int size = values.size();
        if (size < 2 || _sqlPolicy != SqlPolicy.PARAMETERIZED_SQL || getClass() != SqlBuilder.class) {
            return false;
        }

        if (AbstractCondition.hasPlainMembershipValues(membership)) {
            appendBindingRun(values, 0, size);
            return true;
        }

        // Looking ahead for the next expression is safe only on owned snapshots. A custom
        // values() or propValue() can return a live list whose second read differs from the first.
        final Class<?> type = membership.getClass();
        if (size <= 16 || type != In.class && type != NotIn.class && type != Binary.class) {
            return false;
        }

        int start = 0;
        while (start < size) {
            if (start > 0) {
                _sb.append(_COMMA_SPACE);
            }
            final Object value = values.get(start);
            if (value instanceof Condition) {
                setParameter(propName, value);
                start++;
            } else {
                int end = start + 1;
                while (end < size && !(values.get(end) instanceof Condition)) {
                    end++;
                }
                appendBindingRun(values, start, end);
                start = end;
            }
        }
        return true;
    }

    private void appendBindingRun(final List<?> values, final int start, final int end) {
        final int count = end - start;
        _sb.ensureCapacity(QueryUtil.checkPlaceholderLength(count, _sb.length() + 1L));
        QueryUtil.appendPlaceholders(_sb, count);
        // ArrayList.addAll would materialize a second array for the entire run.
        QueryUtil.ensureParameterCapacity(_parameters, count);
        for (int i = start; i < end; i++) {
            _parameters.add(values.get(i));
        }
        _hasGeneratedParameterPlaceholder = true;
    }

    /**
     * Renders a row value constructor IN / NOT IN clause, e.g.
     * {@code (p1, p2) IN ((?, ?), (?, ?))} — or {@code (p1) IN ((?), (?))} for a single property.
     * Each element of {@code values} is a tuple whose size matches {@code propNames.size()}.
     *
     * @param membership the condition holding the operator and row tuples
     * @param propNames the property/column names (one or more)
     * @throws IllegalStateException if this builder is closed, a nested structured subquery has incomplete or out-of-order clauses,
     *         or a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if the tuple list is null or empty, a rendered column is blank, contains a SQL comment token, or leaves a quote open,
     *         or a nested condition, subquery or raw numeric literal is rejected as described by {@link #appendCondition(Condition)}
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if a configured named-parameter handler or a raw value's custom string conversion throws an unchecked exception
     */
    private void appendMultiColumnInClause(final AbstractIn membership, final List<String> propNames) {
        final Operator operator = membership.operator();
        final List<?> values = membership.values();
        N.checkArgNotNull(operator, cs.operator);
        // Restored or customized conditions may bypass the constructor. Reject empty tuples
        // before either rendering path writes IN () or records a nonexistent placeholder.
        N.checkArgNotEmpty(values, cs.valueRows);
        final int columnCount = propNames.size();
        appendRowColumns(propNames);
        _sb.append(_SPACE);
        _sb.append(operator.toString());
        _sb.append(SK.SPACE_PARENTHESIS_L);

        final boolean plain = getClass() == SqlBuilder.class && AbstractCondition.hasPlainMembershipValues(membership);
        if (_sqlPolicy == SqlPolicy.PARAMETERIZED_SQL && plain) {
            appendPositionalTuples(values, columnCount);
        } else {
            final boolean indexedParamName = _sqlPolicy == SqlPolicy.NAMED_SQL || _sqlPolicy == SqlPolicy.IBATIS_SQL;
            String[] baseParamNames = null;

            if (indexedParamName) {
                baseParamNames = new String[columnCount];

                for (int c = 0; c < columnCount; c++) {
                    final String sanitized = sanitizeNamedParameterName(propNames.get(c));
                    baseParamNames[c] = Strings.isEmpty(sanitized) ? "param" : sanitized;
                }
            }

            final int len = values.size();
            if (indexedParamName && plain) {
                final long bindings = (long) len * columnCount;
                QueryUtil.ensureParameterCapacity(_parameters, bindings);
                if (bindings > 10 && bindings <= Integer.MAX_VALUE && reserveInitialNamedBindings((int) bindings)) {
                    // Each row adds "(), " and each cell ", :base1" or ", #{base1}", with at most as many digits as the row count.
                    final int perCell = (_sqlPolicy == SqlPolicy.NAMED_SQL ? 3 : 5) + String.valueOf(len).length();
                    long perRow = 4;
                    for (final String base : baseParamNames) {
                        perRow += base.length() + perCell;
                    }
                    final long estimatedCapacity = _sb.length() + len * perRow;
                    if (estimatedCapacity <= Integer.MAX_VALUE) {
                        _sb.ensureCapacity((int) estimatedCapacity);
                    }
                }
            }

            for (int i = 0; i < len; i++) {
                if (i > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                final Object rawRow = values.get(i);
                if (plain) {
                    // Built-in rows are validated, fixed-width lists. Keep normal parameter naming because
                    // different columns can sanitize to the same base or collide after numbering.
                    final List<?> row = (List<?>) rawRow;
                    _sb.append(SK._PARENTHESIS_L);
                    for (int c = 0; c < columnCount; c++) {
                        if (c > 0) {
                            _sb.append(_COMMA_SPACE);
                        }
                        setParameter(indexedParamName ? baseParamNames[c] + (i + 1) : propNames.get(c), row.get(c));
                    }
                    _sb.append(SK._PARENTHESIS_R);
                    continue;
                }
                if (!(rawRow instanceof final Collection<?> row)) {
                    throw new IllegalArgumentException(
                            "Each IN value row must be a Collection, but found " + (rawRow == null ? "null" : rawRow.getClass().getName()));
                }
                final int width = row.size();
                if (width != columnCount) {
                    throw rowWidthMismatch(columnCount, width);
                }

                _sb.append(SK._PARENTHESIS_L);

                // Re-check iteration count after row.size() to guard against live/concurrent collections whose
                // iterator yields more or fewer elements than size() reported (avoiding AIOOBE or malformed tuples).
                int c = 0;
                for (final Object value : row) {
                    if (c == columnCount) {
                        throw new IllegalArgumentException("Each IN value row must have " + columnCount + " elements, but found more");
                    }

                    if (c > 0) {
                        _sb.append(_COMMA_SPACE);
                    }

                    if (indexedParamName) {
                        setParameter(baseParamNames[c] + (i + 1), value);
                    } else {
                        setParameter(propNames.get(c), value);
                    }

                    c++;
                }

                if (c != columnCount) {
                    throw rowWidthMismatch(columnCount, c);
                }

                _sb.append(SK._PARENTHESIS_R);
            }
        }

        _sb.append(SK._PARENTHESIS_R);
    }

    private static IllegalArgumentException rowWidthMismatch(final int expected, final int actual) {
        return new IllegalArgumentException("Each IN value row must have " + expected + " elements, but found " + actual);
    }

    /** The built-in IN and NOT IN constructors have already checked the width and copied each tuple to a list. */
    private void appendPositionalTuples(final List<?> rows, final int width) {
        final int rowCount = rows.size();
        final long markers = (long) rowCount * width;
        if (markers > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Too many placeholders for a row-value IN clause: " + markers);
        }
        // In addition to a flat marker list, each tuple needs parentheses and the entire IN needs its closing ')'.
        _sb.ensureCapacity(QueryUtil.checkPlaceholderLength((int) markers, _sb.length() + 2L * rowCount + 1));
        QueryUtil.ensureParameterCapacity(_parameters, markers);

        // All rows have the same width. Copy complete rows already written to the buffer,
        // doubling the run each time, without creating a separate placeholder string.
        final int start = _sb.length();
        _sb.append(SK._PARENTHESIS_L);
        QueryUtil.appendPlaceholders(_sb, width);
        _sb.append(SK._PARENTHESIS_R);
        final int stride = _sb.length() - start + _COMMA_SPACE.length;
        for (int written = 1; written < rowCount;) {
            final int copied = Math.min(written, rowCount - written);
            _sb.append(_COMMA_SPACE).append(_sb, start, start + copied * stride - _COMMA_SPACE.length);
            written += copied;
        }

        for (int i = 0; i < rowCount; i++) {
            final List<?> row = (List<?>) rows.get(i);
            for (int c = 0; c < width; c++) {
                _parameters.add(row.get(c));
            }
        }
        _hasGeneratedParameterPlaceholder = true;
    }

    /**
     * Renders an {@code IN} / {@code NOT IN} subquery clause, e.g. {@code col IN (subQuery)} for a single
     * column or {@code (col1, col2) IN (subQuery)} for multiple columns. The subquery is rendered through
     * {@link #appendCondition(Condition)}, so its parameters are merged into this builder's parameter list.
     *
     * @param propNames the property/column names (one or more)
     * @param operator the operator ({@link Operator#IN} or {@link Operator#NOT_IN})
     * @param subQuery the subquery whose result set the column value(s) are tested against
     * @throws IllegalStateException if this builder is closed, a nested structured subquery has incomplete or out-of-order clauses,
     *         or a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if a rendered column is blank, contains a SQL comment token, or leaves a quote open, or a nested condition, subquery,
     *         or raw numeric literal is rejected as described by {@link #appendCondition(Condition)}
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if a configured named-parameter handler or a raw value's custom string conversion throws an unchecked exception
     */
    private void appendInSubQueryClause(final List<String> propNames, final Operator operator, final SubQuery subQuery) {
        N.checkArgNotEmpty(propNames, cs.propNames);
        N.checkArgNotNull(operator, cs.operator);
        N.checkArgNotNull(subQuery, cs.subQuery);

        if (propNames.size() == 1) {
            appendPredicateColumn(propNames.get(0));
        } else {
            appendRowColumns(propNames);
        }
        _sb.append(_SPACE);
        _sb.append(operator.toString());
        _sb.append(SK.SPACE_PARENTHESIS_L);

        appendCondition(subQuery);

        _sb.append(SK._PARENTHESIS_R);
    }

    /** Both IN variants already hold an immutable list of columns in tuple order. */
    private void appendRowColumns(final List<String> propNames) {
        _sb.append(SK._PARENTHESIS_L);
        for (int i = 0, size = propNames.size(); i < size; i++) {
            if (i > 0) {
                _sb.append(_COMMA_SPACE);
            }
            appendPredicateColumn(propNames.get(i));
        }
        _sb.append(SK._PARENTHESIS_R);
    }

    /**
     * Renders {@code OPERATOR (inner)}, inserting a separating space only when the buffer does not already
     * end with a space or an opening parenthesis. Used for {@link Cell} and {@link ComposableCell}
     * conditions such as {@code NOT (...)} and {@code EXISTS (...)}.
     *
     * @param operator the cell operator (for example {@link Operator#NOT} or {@link Operator#EXISTS})
     * @param inner the condition to wrap in parentheses
     * @throws IllegalStateException if this builder is closed, a nested structured subquery has incomplete or out-of-order clauses,
     *         or a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if a rendered column is blank, contains a SQL comment token, or leaves a quote open, or a nested condition, subquery,
     *         or raw numeric literal is rejected as described by {@link #appendCondition(Condition)}
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if a configured named-parameter handler or a raw value's custom string conversion throws an unchecked exception
     */
    private void appendParenthesizedCondition(final Operator operator, final Condition inner) {
        N.checkArgNotNull(inner, cs.condition);
        appendParenthesizedOperator(operator);
        appendCondition(inner);
        _sb.append(_PARENTHESIS_R);
    }

    private void appendParenthesizedOperator(final Operator operator) {
        N.checkArgNotNull(operator, cs.operator);
        appendSpaceIfNeeded();
        _sb.append(operator.toString()).append(_SPACE).append(_PARENTHESIS_L);
    }

    /** Clause methods already leave a trailing space (for example, "WHERE "), which must not become a double space. */
    private void appendSpaceIfNeeded() {
        if (!_sb.isEmpty() && _sb.charAt(_sb.length() - 1) != _SPACE && _sb.charAt(_sb.length() - 1) != _PARENTHESIS_L) {
            _sb.append(_SPACE);
        }
    }

    /**
     * Instantiates the sub-query builder used when rendering a structured {@link SubQuery} condition.
     * Subclasses may override this factory method to return their own {@code SqlBuilder} subtype so
     * custom rendering hooks (such as overridden {@link #appendCondition(Condition)} or parameter setters)
     * remain active inside structured sub-queries.
     *
     * @param dialect the {@link SqlDialect} inherited from this builder
     * @return a fresh, open, unused, non-{@code null} {@code SqlBuilder} instance distinct from {@code this},
     *         configured with {@code dialect} (and its {@link SqlPolicy})
     */
    protected SqlBuilder createSubQueryBuilder(final SqlDialect dialect) {
        return new SqlBuilder(dialect);
    }

    /**
     * Allocates a fresh sub-query builder for a {@link SubQuery} condition, carrying over this builder's
     * {@link SqlDialect} so the sub-query is rendered with the same naming and parameter policy as the
     * enclosing statement.
     *
     * @param subQuery the sub-query condition being rendered
     * @return a fresh sub-query builder bound to the same {@link SqlDialect} as {@code this}
     * @throws IllegalArgumentException if {@code subQuery} has no selected property/column names;
     *         or if its entity name is blank, its entity class is not a bean class or maps to a table name that {@link #from(Class)}
     *         rejects, or a selected column contains an unsafe SQL fragment.
     * @throws IllegalStateException if {@link #createSubQueryBuilder(SqlDialect)} returns {@code null}, {@code this},
     *         a closed or already-used builder, or a builder with an incompatible {@link SqlDialect}
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    private SqlBuilder newSubQueryBuilder(final SubQuery subQuery) {
        final Collection<String> selectPropNames = subQuery.selectPropNames();
        N.checkArgNotEmpty(selectPropNames, SELECTION_PART_MSG);
        // Validate the subquery target before borrowing/invoking createSubQueryBuilder so uninitialized shells fail
        // cleanly with the 'entityName' argument name without allocating and releasing a sub-builder.
        final Class<?> entityClass = subQuery.entityClass();
        final String entityName = entityClass == null ? subQuery.entityName() : null;
        if (entityClass == null && QueryUtil.isBlankOrControlOrSpaceOnly(entityName)) {
            throw new IllegalArgumentException("entityName must not be null, empty, or blank");
        }

        final SqlBuilder subBuilder = createSubQueryBuilder(sqlDialect);
        // Check null, identity, closed, and unused state outside try so releaseFailedBuilder never closes 'this' or an external active builder.
        N.checkState(subBuilder != null, "createSubQueryBuilder(SqlDialect) must not return null");
        N.checkState(subBuilder != this, "createSubQueryBuilder(SqlDialect) must return a fresh SqlBuilder distinct from this");
        subBuilder.assertNotClosed();
        N.checkState(subBuilder.isFreshUnusedBuilder(), "createSubQueryBuilder(SqlDialect) must return a fresh, unused SqlBuilder");

        try {
            N.checkState(subBuilder._sqlPolicy == _sqlPolicy, "createSubQueryBuilder(SqlDialect) must return a SqlBuilder with the same SqlPolicy");
            N.checkState(hasCompatibleSubQueryDialect(subBuilder), "createSubQueryBuilder(SqlDialect) must return a SqlBuilder with a compatible SqlDialect");
            subBuilder._op = OperationType.QUERY;
            subBuilder._propOrColumnNames = selectPropNames;

            if (entityClass != null) {
                return subBuilder.from(entityClass);
            }

            return subBuilder.from(entityName);
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            Dsl.releaseFailedBuilder(subBuilder, e);
            throw e;
        }
    }

}
