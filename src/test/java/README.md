# Query unit tests

Run the suite with `mvn test`. Run `mvn clean test jacoco:report` for a fresh
coverage report. Maven failures fail the build, and its JVM arguments retain
the JaCoCo agent. The compiler target is Java 21.

After moving or renaming test classes, run `mvn clean test` once to remove stale
compiled test classes before using incremental `mvn test` runs.

`AbacusQueryTestSuite` selects `com.landawn.abacus.query` and its subpackages,
including nested tests, and excludes `slow-test`. Discovery does not require a
year tag or inheritance from `TestBase`. The latter supplies shared assertions
and the optional `unit` tag. Preserve that distinction when moving a test.

## Ownership and organization

- Keep tests in the package of the production unit they exercise.
- Use `<Unit>Test` as the main owner. `DslTest` covers individual DSL factory
  variants, `SqlBuilderTest` covers built queries, and `AbstractQueryBuilderTest`
  covers shared builder operations and lifecycle.
- Follow the production source order for methods and behaviors. Use `@Nested`
  groups in large classes and keep overloads and related scenarios together.
  Tests must run independently of source order.
- Give a contract shared by several implementations its own descriptive class.
  Examples include `DslFactoryContractTest`, `SqlBuilderSetOperationTest`,
  `TokenAndBindingConsistencyTest` and `condition/ConditionCompositionContractTest`.
- Use package-private `test<Method><Scenario>` methods with JUnit annotations.
  Preserve descriptive regression names and comments explaining the contract.
  Name each test for the behavior it verifies.
- Put setup fields and lifecycle methods first, tests next, and private helpers
  and entity fixtures last. Preserve entity field order because it can affect SQL.
- Use explicit static JUnit assertion imports. Keep expected values before
  actual values. Prefer exact SQL **and ordered bindings**, using
  `QueryTestSupport.assertSql`, when both belong to the contract.
- Keep materially different entities, policies, overloads, and validation
  precedence cases distinct. Parameterize cases only when setup and assertions
  are equivalent. Give each invocation a descriptive name. Keep operations
  that check a sequence of mutations or reuse the same state in one test.
- Use fixed dates and `@TempDir` where applicable. Restore any global state in
  `finally` or lifecycle cleanup.

`SqlBuilderSupportedSqlTest` is the executable supported-SQL catalog.
`SqlDialectPaginationTest` covers pagination. Product detection, version checks
and quoting belong in `SqlDialectTest`. `ParsedSqlTest` groups parser behaviors
from `InputValidation` through `EqualityAndStringRepresentation`.
`SKTest` tests the `abacus-common` keyword constants used by query code.

Shared query assertions, selection construction, and the shared `Order` entity
live in `QueryTestSupport`. The `entity` package contains reusable domain
fixtures. Manual Java maintenance tools live under `scripts/java`, outside test
compilation and discovery.

`AbstractConditionTest.PropertiesAndSorting` owns the `createSortSpec` helper
contracts. `GroupByTest` and `OrderByTest` own their clause behavior. The other
large condition and query suites use nested groups for construction, rendering,
parameters, validation, and their unit-specific operations. Keep static method
sources with their parameterized tests when introducing a nested group.

## Auditing changes

See [the audit tools](../../../scripts/test_audit/README.md). Generate reports
from current sources and use fresh Surefire results as the discovery baseline.
Compare JUnit invocations because parameterized methods run once per input.
Remove a duplicate only after checking that another test has the same fixtures,
inputs, execution path, observable results and failure conditions.

The [initial cleanup record](../../../docs/testing/test-cleanup-2026-10-12.md)
and [second-pass record](../../../docs/testing/test-cleanup-2026-10-13.md) record
the earlier consolidation. See the [October verification](../../../docs/testing/test-cleanup-2026-10-15.md)
and the [December reorganization](../../../docs/testing/test-cleanup-2026-12-24.md)
for the moves, duplicate reviews and coverage comparisons.

Run `python -B scripts/test_audit/check_test_layout.py` from the repository root
to check naming and visibility. The script also flags alphabetical inversions.
Review those against production declaration order, which takes precedence.
