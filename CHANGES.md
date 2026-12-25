## Unreleased
* Recompile clients that use `Selection.includedPropNames()` or `excludedPropNames()`. They now return `ImmutableList` and `ImmutableSet`.
* The `like` and `notLike` methods on `Filters` and `NamedProperty` now take string values through the `Object` overload. Recompile existing callers and update overrides of the removed `String` overloads.
* `All`, `Any` and `Some` now extend `AbstractQuantifiedSubQuery`. Use them as comparison operands. They no longer extend `ComposableCell`.
* The nested builder and concrete clause classes in `DynamicQuery` are now final.
* The string overloads of `where`, `having`, `on`, `groupBy` and `orderBy` on the builders now reject text that starts with a clause, such as `where("WHERE a = 1")` or `orderBy("FETCH FIRST 5 ROWS ONLY")`. Text that starts with `LIMIT`, `OFFSET`, `INTERSECT`, `EXCEPT` or `MINUS` is rejected only as a sort key, because these can also be column names. If the entity has a property with such a name, text in which an operator follows the name is still accepted, such as `where("where = 1")`.
* `set(...)` with a value now rejects an assignment as the column name, such as `set("a = 1", 2)`.
* The builders now reject sub-entity properties where they rendered invalid SQL: with an alias in the select list (`devices AS items`, `account.devices AS items`), in sort conditions, in `using(...)`, and as `parent.id` in a plain INSERT.
* In raw expressions, unqualified names and sub-entity paths such as `devices.name` inside a nested `(SELECT ...)` no longer map to the outer entity's columns. Qualify them with the outer alias to keep the mapping.
* An alias declared in raw FROM or JOIN text, or in the table text of `update(...)` or `deleteFrom(...)`, keeps its spelling when it qualifies a column. The select list is rendered by `from(...)`, so it does not know the aliases of later `join(...)` calls. Inside a nested query the rule applies only if the query does not also use the alias as a word on its own. If a nested query at any depth declares the alias again, in any letter case, its uses there now have the same spelling as that declaration. This does not cover an alias of the main table that is declared again in a parenthesized join, or in a nested query with a WITH clause or a set operator. Give the nested table another alias in that case.
* `selectModifier(...)` drops leading and trailing whitespace from its text.
* Structured conditions and `QueryUtil.convertPropName` now convert the names in an expression with `#` one by one. `flagBits # 1` becomes `flag_bits # 1`, not `flag_bits_#_1`.
* In a `SubQuery`, a line break now follows a select item with `#` or `//` on its last line, because MySQL and H2 read a comment there.
* A custom named-parameter handler now receives an empty `StringBuilder`, not the SQL built so far.
* Removed these protected members of `AbstractQueryBuilder`: the six cache maps, `TOP`, `UNIQUE`, `calledOpSet` (use `isClauseAppended(String)`), `isNamedSql`, `namedPlaceholders`, `parseInsertEntity`, `appendInsertProps(Map)`, `toInsertPropsList(Collection)` and `from(String, String)`.
* Removed `SqlExpression.like(String, String)` and `notLike(String, String)` (the `Object` overloads accept the same calls; recompile), the protected `SubQuery(String, boolean)` constructor and the internal `QueryUtil.withExecutableCommentDelimitersBlanked(String)`.
* `Using` stores its column names without surrounding whitespace.
* `ParsedSql` keeps the final `;` of a procedural block, parses statements that start with `;`, counts both markers of `TOP ? PERCENT ?`, finds the parameters after `ESCAPE '\'` (also with a comment before the `'\'`), and leaves comments out of a `#{...}` name.
* The `SqlParser` read checks accept bracketed names such as `[Exec Time (UTC)]` and reject `EXPORT`, `IMPORT`, `BACKUP` and `RESTORE` as the body of a CTE.
* Fixed a `NullPointerException` in `Join` conditions for a table text that contains `$` and the letters `on` or `using` but no quote character, such as `new CrossJoin("conn$x")`.

## 4.10.0
* Improvements and bug fixes

## 4.9.8
* Improvements and bug fixes

## 4.9.7
* Improvements and bug fixes

## 4.9.6
* Improvements and bug fixes

## 4.9.5
* Improvements and bug fixes

## 4.9.4
* Improvements and bug fixes

## 4.9.3
* Improvements and bug fixes

## 4.9.2
* Naming convention improvements
* Improvements and bug fixes

## 4.9.1
* Naming convention improvements
* Improvements and bug fixes

## 4.9.0
* Naming convention improvements
* Improvements and bug fixes

## 4.8.11
* Naming convention improvements
* Improvements and bug fixes

## 4.8.10
* Naming convention improvements
* Improvements and bug fixes

## 4.8.9
* Naming convention improvements
* Improvements and bug fixes

## 4.8.8
* Naming convention improvements
* Improvements and bug fixes

## 4.8.7
* Naming convention improvements
* Improvements and bug fixes

## 4.8.6
* Naming convention improvements
* Improvements and bug fixes

## 4.8.5
* Naming convention improvements
* Improvements and bug fixes

## 4.8.4
* Naming convention improvements
* Improvements and bug fixes

## 4.8.3
* Naming convention improvements
* Improvements and bug fixes

## 4.8.2
* Naming convention improvements
* Improvements and bug fixes

## 4.8.1
* Naming convention improvements
* Improvements and bug fixes

## 4.8.0
* Naming convention improvements
* Improvements and bug fixes

## 4.7.7
* Naming convention improvements
* Improvements and bug fixes

## 4.7.6
* Naming convention improvements
* Improvements and bug fixes

## 4.7.3
* Naming convention improvements
* Improvements and bug fixes

## 4.7.2
* Change <groupId>com.landawn</groupId> to <groupId>com.landawn.abacus</groupId>
* Naming convention improvements
* Improvements and bug fixes

## 4.7.1
* Naming convention improvements
* Improvements and bug fixes

## 4.7.0
* Naming convention improvements
* Improvements and bug fixes

## 4.6.11
* Naming convention improvements
* Improvements and bug fixes

## 4.6.10
* Naming convention improvements
* Improvements and bug fixes

## 4.6.9
* Naming convention improvements
* Improvements and bug fixes

## 4.6.8
* Naming convention improvements
* Improvements and bug fixes

## 4.6.7
* Naming convention improvements
* Improvements and bug fixes

## 4.6.6
* Naming convention improvements
* Improvements and bug fixes

## 4.6.5
* Naming convention improvements
* Improvements and bug fixes

## 4.6.4
* Naming convention improvements
* Improvements and bug fixes

## 4.6.3
* Naming convention improvements
* Improvements and bug fixes

## 4.6.2
* Naming convention improvements
* Improvements and bug fixes

## 4.6.1
* Naming convention improvements
* Improvements and bug fixes

## 4.6.0
* Naming convention improvements
* Improvements and bug fixes

## 4.3.1
* Naming convention improvements
* Improvements and bug fixes

## 4.3.0
* Naming convention improvements
* Improvements and bug fixes

## 4.2.1
* Naming convention improvements
* Improvements and bug fixes

## 4.2.0
* Naming convention improvements
* Improvements and bug fixes

## 4.1.2
* Improvements and bug fixes

## 4.1.1
* Improvements and bug fixes

## 4.1.0
* Improvements and bug fixes

## 4.0.2

* Improve javadoc and add unit tests

## 4.0.1

* Improve javadoc and add unit tests

## 4.0.0

* Improve javadoc and add unit tests

## 3.26.7

* Improve javadoc and add unit tests

## 3.26.6

* Improve javadoc and add unit tests

## 3.26.5

* Improve javadoc and add unit tests

## 3.26.3

* Improve javadoc and add unit tests

## 3.26.2

* Improve javadoc and add unit tests

## 3.25.12

* Improve javadoc and add unit tests

## 3.25.11

* Improve javadoc and add unit tests

## 3.25.1

* Improve javadoc and add unit tests

## 3.25.0

* Improve javadoc and add unit tests

## 3.2.7

* Improve javadoc and add unit tests

## 3.2.6

* Improvements

## 3.2.6

* Improvements

## 3.2.5

* Improvements

## 3.2.4

* Improvements

## 3.2.2

* Improvements

## 3.2.1

* Improvements

## 3.2.0

* Improvements

## 3.1.2

* Improvements

## 3.1.1

* Improvements

## 3.1.0

* Improvements

## 3.0.1

* Improvements

## 2.3.2

* Improvements

## 2.3.1

* Improvements

## 2.3.0

* Improvements

## 2.2.1

* Improvements

## 2.2.0

* Improvements

## 2.1.12

* Improvements

## 2.1.11

* Improvements

## 2.1.10

* Improvements

## 2.1.9

* Improvements

## 2.1.8

* Improvements

## 2.1.7

* Improvements

## 2.1.6

* Improvements

## 2.1.5

* Improvements

## 2.1.4

* Improvements

## 2.1.3

* Improvements

## 2.1.2

* Improvements

## 2.1.1

* Improvements

## 2.1.0

* Improvements

## 2.0.9

* Improvements

## 2.0.8

* Improvements

## 2.0.7

* Improvements

## 2.0.6

* Improvements

## 2.0.5

* Improvements

## 2.0.4

* Improvements

## 2.0.3

* Improvements

## 2.0.2

* Improvements

## 2.0.1

* Improvements

## 1.3.23

* Improvements


## 1.3.22

* Improvements


## 1.3.21

* Improvements


## 1.3.20

* Improvements


## 1.3.19

* Improvements


## 1.3.18

* Improvements


## 1.3.17

* Improvements


## 1.3.16

* Improvements


## 1.3.15

* Improvements


## 1.3.14

* Improvements


## 1.3.13

* Improvements


## 1.3.12

* Improvements


## 1.3.11

* Improvements


## 1.3.10

* Improvements


## 1.3.9

* Improvements

## 1.3.8

* Improvements

## 1.3.7

* Improvements


## 1.3.6

* Improvements


## 1.3.5

* Improvements


## 1.3.4

* Improvements


## 1.3.3

* Improvements


## 1.3.2

* Improvements


## 1.3.1

* Improvements


## 1.3.0

* Improvements


## 1.2.23

* Add  `SqlBuilder.toPreparedQuery`.
* Improvements


## 1.2.22

* Improvements


## 1.2.21

* Improvements


## 1.2.20

* Improvements


## 1.2.19

* Improvements


## 1.2.18

* Improvements


## 1.2.17

* Improvements by SonarLint


## 1.2.16

* Improvements


## 1.2.15

* Improvements


## 1.2.14

* Improvements


## 1.2.13

* Improvements


## 1.2.12

* Improvements


## 1.2.11

* Improvements


## 1.2.10

* Improvements


## 1.2.9

* Improvements


## 1.2.8

* Improvements


## 1.2.7

* Improvements


## 1.2.6

* Improvements


## 1.2.5

* Improvements


## 1.2.4

* Improvements

## 1.2.3

* Improvements

## 1.2.2

* Improvements

## 1.1

* Improvements


## 1.0

* A new start


## 0.8.2

* Remove supports for `DirtyMarker`.


## 0.8.1

* Improvements and bug fix.

## 0.8

* first release.