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

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.landawn.abacus.util.SK;

/**
 * Enumeration representing SQL operation types.
 * This enum provides a list of SQL operations including DML, DDL, and TCL commands.
 * Pass a single operation token to {@link #of(String)}. For a statement beginning with
 * {@code WITH}, use a predicate such as {@link SqlParser#isSelectQuery(String)} to identify
 * the operation that follows the common table expressions.
 *
 * <p>Supported operations include:</p>
 * <ul>
 *   <li>DML (Data Manipulation Language): SELECT, INSERT, UPDATE, DELETE, MERGE</li>
 *   <li>DDL (Data Definition Language): CREATE, DROP, ALTER, RENAME</li>
 *   <li>Utility: USE</li>
 *   <li>TCL (Transaction Control Language): BEGIN_TRANSACTION, COMMIT, ROLLBACK</li>
 *   <li>Other: SHOW, DESCRIBE, CALL, UNKNOWN</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Get operation from SQL statement (of() is case-insensitive)
 * String sql = "-- user list\nSELECT * FROM users";
 * String firstWord = SqlParser.nextToken(sql, 0);   // SELECT
 * SqlOperation op = SqlOperation.of(firstWord);
 *
 * if (op == SqlOperation.SELECT) {
 *     // Handle SELECT query
 * }
 * // Multi-word operations need the complete token or the enum constant name.
 * SqlOperation transaction = SqlOperation.of("BEGIN TRANSACTION");
 * }</pre>
 *
 * @see SqlParser
 * @see ParsedSql
 */
public enum SqlOperation {
    /**
     * SELECT operation for data retrieval.
     */
    SELECT(SK.SELECT),

    /**
     * INSERT operation for adding new records.
     */
    INSERT(SK.INSERT),

    /**
     * UPDATE operation for modifying existing records.
     */
    UPDATE(SK.UPDATE),

    /**
     * DELETE operation for removing records.
     */
    DELETE(SK.DELETE),

    /**
     * MERGE operation for conditionally inserting, updating, or deleting records, depending on the database dialect.
     */
    MERGE(SK.MERGE),

    /**
     * CREATE operation for creating database objects.
     */
    CREATE(SK.CREATE),

    /**
     * DROP operation for removing database objects.
     */
    DROP(SK.DROP),

    /**
     * ALTER operation for modifying database object structure.
     */
    ALTER(SK.ALTER),

    /**
     * SHOW operation for displaying database information.
     */
    SHOW(SK.SHOW),

    /**
     * DESCRIBE operation for showing table structure.
     */
    DESCRIBE(SK.DESCRIBE),

    /**
     * USE operation for selecting a database.
     */
    USE(SK.USE),

    /**
     * RENAME operation for renaming database objects.
     */
    RENAME(SK.RENAME),

    /**
     * BEGIN TRANSACTION operation for starting a transaction.
     */
    BEGIN_TRANSACTION(SK.BEGIN_TRANSACTION),

    /**
     * COMMIT operation for committing a transaction.
     */
    COMMIT(SK.COMMIT),

    /**
     * ROLLBACK operation for rolling back a transaction.
     */
    ROLLBACK(SK.ROLLBACK),

    /**
     * CALL operation for executing stored procedures.
     */
    CALL(SK.CALL),

    /**
     * UNKNOWN operation for unrecognized SQL commands.
     *
     * <p>Note: {@link #of(String)} returns {@code null} (not this constant) for unrecognized names;
     * use {@link #fromOrUnknown(String)} when an unrecognized token should resolve to {@code UNKNOWN}
     * instead. The literal name {@code "UNKNOWN"} itself (case-insensitively) does resolve to this
     * constant through {@code of(String)}.</p>
     */
    UNKNOWN("UNKNOWN");

    /** The canonical SQL keyword text for this operation (e.g. "SELECT", "BEGIN TRANSACTION"). */
    private final String sqlToken;

    /**
     * Creates an enum constant with the given SQL token.
     *
     * @param sqlToken the canonical SQL keyword text for this operation
     */
    SqlOperation(final String sqlToken) {
        this.sqlToken = sqlToken;
    }

    /** Case-insensitive lookup table keyed by SQL token and enum constant name, in both upper and lower case. */
    private static final Map<String, SqlOperation> operationMap;

    /** Length of the shortest SQL token or enum constant name; {@link #of(String)} rejects shorter input up front. */
    private static final int MIN_NAME_LENGTH;

    /** Length of the longest SQL token or enum constant name; {@link #of(String)} rejects longer input up front. */
    private static final int MAX_NAME_LENGTH;

    static {
        final SqlOperation[] values = SqlOperation.values();
        final Map<String, SqlOperation> tempMap = HashMap.newHashMap((values.length + 1) * 2);
        int minLength = Integer.MAX_VALUE;
        int maxLength = 0;

        for (final SqlOperation value : values) {
            tempMap.put(value.sqlToken, value);
            tempMap.put(value.sqlToken.toLowerCase(Locale.ROOT), value);
            if (!value.name().equals(value.sqlToken)) {
                tempMap.put(value.name(), value);
                tempMap.put(value.name().toLowerCase(Locale.ROOT), value);
            }

            minLength = Math.min(minLength, Math.min(value.sqlToken.length(), value.name().length()));
            maxLength = Math.max(maxLength, Math.max(value.sqlToken.length(), value.name().length()));
        }

        operationMap = Map.copyOf(tempMap);
        MIN_NAME_LENGTH = minLength;
        MAX_NAME_LENGTH = maxLength;
    }

    /**
     * Retrieves the {@code SqlOperation} enum value corresponding to the given operation name.
     * Matching ignores ASCII case for both SQL tokens and enum constant names. Surrounding
     * whitespace is significant. Non-ASCII input, {@code null}, empty, blank and unsupported
     * names return {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlOperation selectOp = SqlOperation.of("SELECT");      // returns SELECT
     * SqlOperation insertOp = SqlOperation.of("INSERT");      // returns INSERT
     * SqlOperation mergeOp = SqlOperation.of("MERGE");        // returns MERGE
     *
     * // Case-insensitive; multi-word and enum constant names are accepted
     * SqlOperation lower = SqlOperation.of("select");                  // returns SELECT
     * SqlOperation tx = SqlOperation.of("begin transaction");          // returns BEGIN_TRANSACTION
     * SqlOperation txByName = SqlOperation.of("BEGIN_TRANSACTION");    // returns BEGIN_TRANSACTION
     *
     * // Edge cases
     * SqlOperation unsupported = SqlOperation.of("TRUNCATE");   // returns null (not supported)
     * SqlOperation blank = SqlOperation.of("");                 // returns null
     * SqlOperation nil = SqlOperation.of(null);                 // returns null
     * }</pre>
     *
     * @param name the exact SQL operation token or enum constant name to look up (case-insensitive,
     *             without surrounding whitespace); may be {@code null}
     * @return the corresponding {@code SqlOperation} enum value, or {@code null} if {@code name} is
     *         {@code null} or no matching operation is found
     * @see #fromOrUnknown(String)
     */
    public static SqlOperation of(final String name) {
        if (name == null) {
            return null;
        }

        final int len = name.length();

        if (len < MIN_NAME_LENGTH || len > MAX_NAME_LENGTH) {
            return null;
        }

        final SqlOperation value = operationMap.get(name);

        if (value != null) {
            return value;
        }

        // SQL operation names are pure ASCII; reject non-ASCII characters (such as U+212A KELVIN SIGN) and
        // skip allocating a lower-cased copy when the input is already all-uppercase or all-lowercase.
        boolean hasUpper = false;
        boolean hasLower = false;

        for (int i = 0; i < len; i++) {
            final char ch = name.charAt(i);

            if (ch >= 0x80) {
                return null;
            }

            if (ch >= 'A' && ch <= 'Z') {
                hasUpper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                hasLower = true;
            }
        }

        return hasUpper && hasLower ? operationMap.get(name.toLowerCase(Locale.ROOT)) : null;
    }

    /**
     * Resolves an operation token, returning {@link #UNKNOWN} for {@code null} or unsupported input.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlOperation.fromOrUnknown("select");   // SELECT
     * SqlOperation.fromOrUnknown("TRUNCATE"); // UNKNOWN
     * SqlOperation.fromOrUnknown(null);       // UNKNOWN
     * }</pre>
     *
     * @param token the SQL operation token or enum constant name; may be {@code null}
     * @return the resolved operation, or {@link #UNKNOWN} when no operation matches
     * @see #of(String)
     */
    public static SqlOperation fromOrUnknown(final String token) {
        final SqlOperation operation = of(token);
        return operation == null ? UNKNOWN : operation;
    }

    /**
     * Returns the SQL text representation of this operation.
     *
     * <p>This method returns the canonical SQL keyword associated with this operation.
     * For standard SQL operations, this will be the standard SQL keyword (e.g., "SELECT", "INSERT").
     * For composite operations like BEGIN_TRANSACTION, it returns the full command text
     * (e.g., "BEGIN TRANSACTION").</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlOperation op = SqlOperation.SELECT;
     * String sqlKeyword = op.sqlToken();   // Returns "SELECT"
     *
     * SqlOperation txOp = SqlOperation.BEGIN_TRANSACTION;
     * String txText = txOp.sqlToken();   // Returns "BEGIN TRANSACTION"
     * }</pre>
     *
     * @return the SQL keyword string representation of this operation, never {@code null}
     */
    public String sqlToken() {
        return sqlToken;
    }

    /**
     * Returns the string representation of this SQL operation.
     * This method returns the same value as {@link #sqlToken()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String select = SqlOperation.SELECT.toString();             // "SELECT"
     * String insert = SqlOperation.INSERT.toString();             // "INSERT"
     * String tx = SqlOperation.BEGIN_TRANSACTION.toString();      // "BEGIN TRANSACTION"
     * String unknown = SqlOperation.UNKNOWN.toString();           // "UNKNOWN"
     *
     * // toString() always equals sqlToken()
     * boolean same = SqlOperation.DELETE.toString().equals(SqlOperation.DELETE.sqlToken()); // true
     * }</pre>
     *
     * @return the SQL keyword string representation of this operation, never {@code null}
     */
    @Override
    public String toString() {
        return sqlToken;
    }
}
