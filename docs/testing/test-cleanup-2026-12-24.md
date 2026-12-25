# Query unit test reorganization, December 24, 2026

The baseline included staged, unstaged and untracked local edits. Both builds used fresh copies of the working tree's `src` and `pom.xml` with empty build directories. The 85 production Java files, Maven configuration, suite, shared test support and reusable entity fixtures matched byte for byte across the runs.

## Verification

Both runs used Oracle JDK 25 (build 25+37), the configured `--release 21` and `mvn -o -B -ntp test jacoco:report`. Both had `JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=4 -Xms64m -Xmx1536m`. For a checkout with compiled classes from the old layout, run `mvn clean test jacoco:report` to clear stale classes.

| Measure | Before | After | Change |
| --- | ---: | ---: | ---: |
| Top-level test classes | 118 | 141 | +23 |
| Test methods | 7,939 | 8,095 | +156 |
| Parameterized methods, included above | 44 | 145 | +101 |
| JUnit invocations | 8,372 | 8,876 | +504 |
| Failures, errors, skips | 0 | 0 | 0 |

Every annotated method in each Java source inventory appeared in its corresponding Surefire XML. The suite still selects `com.landawn.abacus.query` and subpackages and excludes `slow-test`. Each moved test kept its previous `unit` tag or untagged status. The time-zone resource lock and cleanup stayed with the snapshot test. Composition tests initialize their own conditions per invocation.

Matching parsed Java bodies, method annotations, parameters and inherited tag status accounted for 7,706 original methods. The other 233 comprised 227 methods that were split, combined or edited and six exact behavioral duplicates. The local `target/test-reorganization/test-moves.tsv` maps all 7,939 original methods to their current owners, including each retained equivalent. The local `before` and `after` directories alongside it contain the JaCoCo reports. These generated files are outside version control.

## Test ownership

Large classes follow the production methods and behaviors in source order. Nested containers keep overloads, argument validation and related regressions together. The 16 retired file names and 39 new ones reflect the following moves.

| Previous grouping | Current owners and behaviors |
| --- | --- |
| `LineCoverageGapTest` | Parser and metadata checks moved to `SqlParserTest` and `QueryUtilTest`. Dedicated suites cover projection scope, clause state, input validation, named parameters, operator binding and condition equality. |
| `QueryLexicalRegressionTest`, `QueryUtilityRegressionTest`, `QueryUtilityTuningTest` | Literal rendering, operand snapshots, property validation, comment boundaries, buffer reuse, sort items and dynamic clause inputs each have a focused owner. |
| `SqlBindingRegressionTest`, `SqlOperatorAndLiteralRegressionTest`, `SqlTokenBoundaryTest` | `ParsedSqlBindingSyntaxTest`, `SqlParserLexicalBoundaryTest` and `TokenAndBindingConsistencyTest` separate binding syntax, token boundaries and agreement between the two APIs. |
| `QueryBuilderBoundaryTest`, `QueryBuilderDialectRegressionTest` | Separate suites exercise statement, join and subquery validation, comment rendering, dialect expressions, ordering, boolean conditions, composition and binding boundaries. |
| `QueryBuilderCompositionTuningTest`, `QueryBuilderSelectionTuningTest` | `QueryBuilderCompositionTest`, `QueryBuilderSelectionTest` and `QueryBuilderLexicalReadingTest` cover composition, selection and lexical interpretation. |
| `BatchInsertRegressionTest` and mixed DSL or filter cases | `DslBatchInsertTest` groups row validation, bean and map columns, and bindings. `DslFactoryContractTest`, `FiltersBindingInputTest` and `FiltersCriteriaContractTest` cover shared contracts. |
| `ConditionBoundaryTest`, `ConditionExpressionBoundaryTest`, `ConditionListBoundaryTest`, `ConditionRegressionTest` | Cases now live with join, SQL expression, pagination and subquery fragments or the relevant snapshot, predicate, quoting, serialization and sort-key contracts. |

Other extractions include `ConditionValuesTest`, `ConditionCompositionContractTest`, `ConditionInitializationContractTest`, `JunctionOperandTest` and `SubQueryOperandContractTest`. `SqlDialectPaginationTest` retains pagination. Product detection, version and quoting tests moved to `SqlDialectTest`.

## Invocation reconciliation

The groups below follow the origin of the tests. For example, the equality cases that moved from `LineCoverageGapTest` to `condition/ConditionEqualityStateTest` are counted with the original utility cases.

| Origin | Before | After | Independent scenarios split out | Extra parameter rows | New cases | Duplicates removed |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Query builders | 1,527 | 1,603 | 69 | 4 | 3 | 0 |
| DSL, filters, dynamic queries, parsed SQL, selection and mapper | 2,160 | 2,237 | 49 | 28 | 0 | 0 |
| Conditions | 3,436 | 3,712 | 73 | 208 | 0 | 5 |
| Parser, utilities, dialects, enums and shared cases | 1,249 | 1,324 | 58 | 18 | 0 | 1 |
| **Total** | **8,372** | **8,876** | **249** | **258** | **3** | **6** |

- `SqlBuilderSetOperationTest` exercises five operators with the same SQL and binding contracts. Three new `UNION` rows cover the multi-column builder with self-reference rejection, complete query text and a column collection. Named-parameter collisions now report each operator independently.
- Two loops across 15 DSL factories now report each factory separately. Repeated boolean appends, direction predicates, condition inputs, mapper cases and parser inputs use JUnit sources. State-dependent sequences, rollback, sequential and parallel paths, allocation limits, exact error checks and ordered bindings remain distinct.
- In `UsingTest`, two redundant tests passed `new String[0]` directly to the constructor. Three others repeated the empty collection, null array and null collection constructor paths. The retained tests use the same arguments and expect `IllegalArgumentException`. Factory calls and different collection types remain separate.
- In `SortDirectionTest`, `testSortDirection_isAscending` repeated `testIsAscending` with the same ASC then DESC calls and true then false assertions. Only the local variables differed.

## Coverage and remaining gaps

JaCoCo 0.8.16 reported identical covered and missed instruction and branch counts on every production source line. The instrumentation exclusions stayed unchanged.

| Counter | Before and after | Coverage |
| --- | ---: | ---: |
| Classes | 193 / 193 | 100% |
| Methods | 3,165 / 3,166 | 99.97% |
| Lines | 24,888 / 24,989 | 99.60% |
| Branches | 29,180 / 31,373 | 93.01% |
| Instructions | 135,879 / 136,889 | 99.26% |

The 101 missed lines belong to `AbstractQueryBuilder` (51), `ParsedSql` (17), `QueryUtil` (13), `SqlParser` (8), `Dsl` (6), `ConditionValues` (3), `SubQuery` (2) and `Join` (1). The only missed method is the compiler-generated lambda at `QueryUtil.java:3482`. There are 2,193 uncovered branches.

One isolated run during concurrent builds exceeded the existing two-second limit in `SqlParserTest.ScanComplexity.testDmlTopSubWalksBeforeHashCommentLinesAreLinear`. The test passed alone and in the full suite without changing the timeout.

The existing layout script checks alphabetical order within each class. It reported 2,030 ordering findings and no naming or visibility issues. The new layout follows production order where the two conventions differ. The script is unchanged.
