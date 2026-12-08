/*
 * Copyright (C) 2015 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.landawn.abacus.query;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import javax.xml.parsers.DocumentBuilder;

import org.w3c.dom.DOMException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.w3c.dom.Text;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import com.landawn.abacus.annotation.SuppressFBWarnings;
import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.exception.UncheckedException;
import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.PropertiesUtil;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Splitter;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.XmlUtil;

/**
 * A utility class for managing SQL scripts stored in XML files and mapping them to short identifiers.
 * This class provides a centralized way to manage SQL queries outside of application code,
 * making it easier to maintain and modify SQL statements without recompiling.
 * 
 * <p>SQL scripts are configured in XML format with the following structure:</p>
 * <pre>{@code
 * <sqlMapper>
 *     <sql id="findAccountById">select * from account where id = ?</sql>
 *     <sql id="updateAccountNameById">update account set name = ? where id = ?</sql>
 *     <sql id="batchInsertAccounts" batchSize="100" fetchSize="50" timeout="30">
 *         insert into account (id, name, email) values (?, ?, ?)
 *     </sql>
 * </sqlMapper>
 * }</pre>
 * 
 * <p>All XML attributes on {@code <sql>} elements other than {@code id} are copied after structural validation:
 * names must be nonempty, valid non-namespace XML attribute names (and not {@code xmlns}), and
 * values must be non-null. This class interprets only the {@code id} contract; remaining attributes
 * are stored verbatim for downstream callers such as JDBC executors:</p>
 * <ul>
 *   <li>{@code id} - unique identifier for the SQL (required, max {@value #MAX_ID_LENGTH} characters,
 *       must not contain whitespace)</li>
 *   <li>{@code batchSize} - default batch size for batch operations</li>
 *   <li>{@code fetchSize} - JDBC fetch size</li>
 *   <li>{@code resultSetType} - one of {@code FORWARD_ONLY}, {@code SCROLL_INSENSITIVE},
 *       {@code SCROLL_SENSITIVE} (see {@link #RESULT_SET_TYPE_MAP})</li>
 *   <li>{@code timeout} - query timeout in seconds</li>
 * </ul>
 *
 * <p>Instances are mutable and are not thread-safe. Complete configuration before sharing a mapper,
 * or provide external synchronization when reads and writes may occur concurrently.</p>
 * 
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Load from single file
 * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
 * 
 * // Load from multiple files
 * SqlMapper mapper = SqlMapper.loadFrom("sql/users.xml,sql/orders.xml");
 * 
 * // Get parsed SQL
 * ParsedSql sql = mapper.get("findAccountById");
 * 
 * // Get SQL attributes
 * ImmutableMap<String, String> attrs = mapper.attributes("batchInsertAccounts");
 * String batchSize = attrs.get("batchSize");
 * }</pre>
 *
 */
public final class SqlMapper {

    /**
     * Logger for this class.
     */
    static final Logger logger = LoggerFactory.getLogger(SqlMapper.class);

    /** Routes recoverable XML parser problems to the logger and rethrows fatal ones (see loadStream). */
    private static final ErrorHandler LOGGING_ERROR_HANDLER = new ErrorHandler() {
        @Override
        public void warning(final SAXParseException e) {
            logger.warn("SQL mapper XML warning: {}", describe(e));
        }

        @Override
        public void error(final SAXParseException e) {
            logger.warn("SQL mapper XML error: {}", describe(e));
        }

        @Override
        public void fatalError(final SAXParseException e) throws SAXException {
            throw e;
        }
    };

    /**
     * XML element name for the root sqlMapper element.
     */
    public static final String SQL_MAPPER = "sqlMapper";

    /**
     * XML element name for individual sql elements.
     */
    public static final String SQL = "sql";

    /**
     * XML attribute name for the SQL identifier.
     */
    public static final String ID = "id";

    /**
     * XML attribute name for batch size configuration.
     */
    public static final String BATCH_SIZE = "batchSize";

    /**
     * XML attribute name for JDBC fetch size configuration.
     */
    public static final String FETCH_SIZE = "fetchSize";

    /**
     * XML attribute name for JDBC result set type configuration.
     */
    public static final String RESULT_SET_TYPE = "resultSetType";

    /**
     * Mapping of result set type names to their JDBC constant values.
     * Supported types: FORWARD_ONLY, SCROLL_INSENSITIVE, SCROLL_SENSITIVE.
     */
    public static final ImmutableMap<String, Integer> RESULT_SET_TYPE_MAP = ImmutableMap.of("FORWARD_ONLY", ResultSet.TYPE_FORWARD_ONLY, "SCROLL_INSENSITIVE",
            ResultSet.TYPE_SCROLL_INSENSITIVE, "SCROLL_SENSITIVE", ResultSet.TYPE_SCROLL_SENSITIVE);

    /**
     * XML attribute name for query timeout configuration.
     */
    public static final String TIMEOUT = "timeout";

    /**
     * Maximum allowed length for SQL identifiers ({@value}).
     */
    public static final int MAX_ID_LENGTH = 128;

    /**
     * Registered SQL definitions keyed by id, in insertion order.
     */
    private final Map<String, ParsedSql> sqlMap = new LinkedHashMap<>();

    /**
     * Immutable non-empty attribute maps keyed by SQL id. Ids registered in {@link #sqlMap} without
     * attributes are omitted so attribute-free mappings pay no map-entry overhead.
     */
    private final Map<String, ImmutableMap<String, String>> attrsMap = new HashMap<>();

    /** Guards {@link #validationDocument}: DOM nodes are not thread-safe, so every use of the shared document is serialized. */
    private static final Object VALIDATION_LOCK = new Object();

    /** DOM document created lazily, once, to validate programmatic attribute names; guarded by {@link #VALIDATION_LOCK}. */
    private static Document validationDocument;

    /**
     * Creates an empty SqlMapper instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * boolean empty = mapper.isEmpty();   // true
     *
     * // Populate it programmatically
     * mapper.add("findUserById", ParsedSql.parse("select * from users where id = ?"));
     * boolean nowEmpty = mapper.isEmpty();   // false
     * }</pre>
     *
     */
    public SqlMapper() {
        // empty constructor
    }

    /**
     * Creates a SqlMapper instance by loading SQL definitions from one or more XML files.
     * Multiple file paths can be specified separated by comma (,) or semicolon (;).
     * 
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Single file
     * SqlMapper mapper = SqlMapper.loadFrom("config/sql-mapper.xml");
     * 
     * // Multiple files
     * SqlMapper mapper = SqlMapper.loadFrom("sql/users.xml,sql/orders.xml,sql/products.xml");
     * // or
     * SqlMapper mapper = SqlMapper.loadFrom("sql/users.xml;sql/orders.xml;sql/products.xml");
     * }</pre>
     *
     * @param filePaths one or more file paths separated by ',' or ';' (must not be {@code null} or empty).
     *        Each path is resolved against the literal location first; when no file exists there, the common
     *        configuration directories are searched as a fallback
     * @return a new SqlMapper instance loaded with SQL definitions from the specified files
     * @throws IllegalArgumentException if {@code filePaths} is {@code null}, empty, or resolves to no non-empty paths
     *         after splitting, if no file can be found for one of the paths, or if a loaded {@code <sql>} element has
     *         an invalid id (missing, empty, containing whitespace, exceeding {@link #MAX_ID_LENGTH} characters, or duplicated),
     *         a SQL body that {@link ParsedSql#parse(String)} rejects (blank, mixed parameter styles, or a malformed
     *         {@code #{...}} marker), or a {@code <sql>} attribute whose name is not a valid non-namespace XML name
     *         or whose value is {@code null}
     * @throws SecurityException if access to a mapper file or a searched configuration directory is denied
     * @throws UncheckedIOException if a mapper file cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate a mapper document
     * @throws ParsingException if the XML content is invalid, or if any loaded document does not have {@code <sqlMapper>} as its root element
     */
    public static SqlMapper loadFrom(final String filePaths) {
        N.checkArgNotEmpty(filePaths, cs.filePaths);
        final String[] rawFilePaths = Splitter.with(SK.COMMA).trimResults().splitToArray(filePaths.replace(SK.SEMICOLON, SK.COMMA));
        final List<String> parsedFilePaths = N.newArrayList(rawFilePaths.length);

        for (final String subFilePath : rawFilePaths) {
            if (!Strings.isEmpty(subFilePath)) {
                parsedFilePaths.add(subFilePath);
            }
        }

        N.checkArgument(!parsedFilePaths.isEmpty(), "File path is empty after splitting: %s", filePaths);

        final SqlMapper sqlMapper = new SqlMapper();

        for (final String subFilePath : parsedFilePaths) {
            final File foundFile = PropertiesUtil.findFile(subFilePath);

            // findFile returns null when the path exists neither literally nor in the common
            // configuration directories; without this check formatPath would throw a bare NPE.
            // It can also resolve to a directory, which is not a loadable file.
            N.checkArgument(foundFile != null && foundFile.isFile(), "No file found for path: %s", subFilePath);

            loadFile(sqlMapper, PropertiesUtil.formatPath(foundFile));
        }

        return sqlMapper;
    }

    /**
     * Creates a SqlMapper by loading separately supplied file paths.
     * Unlike {@link #loadFrom(String)}, each path is used as given and is not split on ',' or ';'. Each path is
     * resolved against the literal location first; when no file exists there, the common configuration
     * directories are searched as a fallback. Duplicate ids across files are rejected.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom("sql/users.xml", "sql/orders.xml");
     * }</pre>
     *
     * @param firstFilePath the first XML mapper path; must not be {@code null} or empty
     * @param additionalFilePaths additional XML mapper paths; no element may be {@code null} or empty
     * @return a new mapper containing definitions from every supplied path
     * @throws IllegalArgumentException if {@code firstFilePath} is {@code null} or empty, if {@code additionalFilePaths}
     *         is {@code null} or contains a {@code null} or empty element, if no file can be found for one of the paths,
     *         or if a loaded {@code <sql>} element has an invalid id (missing, empty, containing whitespace, exceeding
     *         {@link #MAX_ID_LENGTH} characters, or duplicated), a SQL body that {@link ParsedSql#parse(String)} rejects
     *         (blank, mixed parameter styles, or a malformed {@code #{...}} marker), or a {@code <sql>} attribute whose
     *         name is not a valid non-namespace XML name or whose value is {@code null}
     * @throws SecurityException if access to a mapper file or a searched configuration directory is denied
     * @throws UncheckedIOException if a mapper file cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate a mapper document
     * @throws ParsingException if any XML document is invalid or does not have {@code <sqlMapper>} as its root element
     */
    public static SqlMapper loadFrom(final String firstFilePath, final String... additionalFilePaths) {
        N.checkArgNotEmpty(firstFilePath, cs.firstFilePath);
        N.checkArgNotNull(additionalFilePaths, cs.additionalFilePaths);

        for (final String filePath : additionalFilePaths) {
            N.checkArgNotEmpty(filePath, cs.additionalFilePath);
        }

        final SqlMapper sqlMapper = new SqlMapper();
        loadPath(sqlMapper, firstFilePath);

        for (final String filePath : additionalFilePaths) {
            loadPath(sqlMapper, filePath);
        }

        return sqlMapper;
    }

    /**
     * Resolves {@code filePath} (literal location first, then the common configuration directories as a
     * fallback) and loads the SQL definitions of the resolved file into {@code sqlMapper}.
     *
     * @param sqlMapper the mapper to populate
     * @param filePath the XML mapper path to resolve and load
     * @throws IllegalArgumentException if no file can be found for {@code filePath}, or if a loaded
     *         {@code <sql>} has a missing, whitespace-containing, overlong, or duplicate id; a blank SQL body,
     *         mixed parameter styles, or malformed parameter text; or an invalid or namespace-qualified XML
     *         attribute name or a null attribute value
     * @throws SecurityException if access to {@code filePath} or a searched configuration directory is denied
     * @throws UncheckedIOException if the resolved mapper file cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws ParsingException if the XML content is invalid or does not have {@code <sqlMapper>} as its root element
     */
    private static void loadPath(final SqlMapper sqlMapper, final String filePath) {
        final File foundFile = PropertiesUtil.findFile(filePath);

        N.checkArgument(foundFile != null && foundFile.isFile(), "No file found for path: %s", filePath);

        loadFile(sqlMapper, PropertiesUtil.formatPath(foundFile));
    }

    /**
     * Creates a SqlMapper instance by loading SQL definitions from one or more XML files.
     * Each file must contain a {@code <sqlMapper>} root element; definitions from all files are merged
     * into a single mapper. Duplicate ids across files are rejected, just as within a single file.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom(new File("sql/users.xml"), new File("sql/orders.xml"));
     * }</pre>
     *
     * @param files one or more XML files to load (must not be {@code null} or empty, and no element may be {@code null})
     * @return a new SqlMapper instance loaded with SQL definitions from the specified files
     * @throws IllegalArgumentException if {@code files} is {@code null} or empty, if any element of {@code files} is
     *         {@code null}, or if a loaded {@code <sql>} element has an invalid id (missing, empty, containing whitespace,
     *         exceeding {@link #MAX_ID_LENGTH} characters, or duplicated), a SQL body that
     *         {@link ParsedSql#parse(String)} rejects (blank, mixed parameter styles, or a malformed
     *         {@code #{...}} marker), or an attribute whose name is not a valid non-namespace XML name
     *         or whose value is {@code null}
     * @throws SecurityException if access to a supplied mapper file is denied
     * @throws UncheckedIOException if a file does not exist, is not a regular file, or cannot be opened, read, or
     *         closed (unlike {@link #loadFrom(String)}, a missing file is not an
     *         {@code IllegalArgumentException} here)
     * @throws UncheckedException if the XML parser cannot be configured to load or validate a mapper document
     * @throws ParsingException if the XML content is invalid, or if any loaded document does not have {@code <sqlMapper>} as its root element
     */
    public static SqlMapper loadFrom(final File... files) {
        N.checkArgNotEmpty(files, cs.files);

        for (final File file : files) {
            N.checkArgNotNull(file, cs.file);
        }

        final SqlMapper sqlMapper = new SqlMapper();

        for (final File file : files) {
            loadFile(sqlMapper, file);
        }

        return sqlMapper;
    }

    /**
     * Creates a SqlMapper instance by loading SQL definitions from the supplied input stream.
     * The stream content must contain a {@code <sqlMapper>} root element.
     *
     * <p>The caller opens the stream and remains responsible for closing it (typically via
     * try-with-resources). This method does not explicitly close the stream, but the underlying
     * JAXP parser may do so. The stream is consumed and must not be reused after this call returns.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream is = new FileInputStream("sql/queries.xml")) {
     *     SqlMapper mapper = SqlMapper.loadFrom(is);
     * }
     * }</pre>
     *
     * @param inputStream the input stream to read the XML SQL definitions from (must not be {@code null})
     * @return a new SqlMapper instance loaded with SQL definitions from the stream
     * @throws IllegalArgumentException if {@code inputStream} is {@code null}, or if a loaded {@code <sql>} element has an invalid
     *         id (missing, empty, containing whitespace, exceeding {@link #MAX_ID_LENGTH} characters, or duplicated), a SQL body that
     *         {@link ParsedSql#parse(String)} rejects (blank, mixed parameter styles, or a malformed {@code #{...}} marker),
     *         or an attribute whose name is not a valid non-namespace XML name or whose value is {@code null}
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws UncheckedIOException if the XML parser cannot read {@code inputStream}
     * @throws ParsingException if the XML content is invalid, or does not have {@code <sqlMapper>} as its root element
     */
    public static SqlMapper loadFrom(final InputStream inputStream) {
        N.checkArgNotNull(inputStream, cs.inputStream);

        final SqlMapper sqlMapper = new SqlMapper();
        loadStream(sqlMapper, inputStream, "input stream");

        return sqlMapper;
    }

    /**
     * Loads the SQL definitions from {@code file} into {@code sqlMapper}, opening and closing the file stream.
     *
     * @param sqlMapper the mapper to populate
     * @param file the XML file to read
     * @throws SecurityException if access to {@code file} is denied
     * @throws UncheckedIOException if {@code file} cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws ParsingException if the XML content is invalid or does not have {@code <sqlMapper>} as its root element
     * @throws IllegalArgumentException if a loaded {@code <sql>} has a missing, whitespace-containing, overlong,
     *         or duplicate id; a blank SQL body, mixed parameter styles, or malformed parameter text; or an
     *         invalid or namespace-qualified XML attribute name or a null attribute value
     */
    private static void loadFile(final SqlMapper sqlMapper, final File file) {
        if (logger.isInfoEnabled()) {
            logger.info("Loading SQL mapper from file: {}", file.getAbsolutePath());
        }

        try (InputStream inputStream = new FileInputStream(file)) {
            loadStream(sqlMapper, inputStream, file.getAbsolutePath());
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to read SQL mapper file: " + file.getAbsolutePath(), e);
        }
    }

    /**
     * Parses the XML from {@code inputStream} and merges its {@code <sql>} definitions into {@code sqlMapper}.
     * This method does not close the stream itself; it is fully consumed (and may additionally be
     * closed by the underlying JAXP parser), so it must not be reused after this call returns.
     *
     * @param sqlMapper the mapper to populate
     * @param inputStream the input stream to read
     * @param sourceLabel a human-readable label identifying the source, used in log and error messages
     *        (an {@code IllegalArgumentException} raised by an invalid {@code <sql>} definition is
     *        rethrown with this label prepended to its message)
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws UncheckedIOException if the XML parser cannot read {@code inputStream}
     * @throws ParsingException if the XML content is invalid or does not have {@code <sqlMapper>} as its root element
     * @throws IllegalArgumentException if a loaded {@code <sql>} has a missing, whitespace-containing, overlong,
     *         or duplicate id; a blank SQL body, mixed parameter styles, or malformed parameter text; or an
     *         invalid or namespace-qualified XML attribute name or a null attribute value
     */
    private static void loadStream(final SqlMapper sqlMapper, final InputStream inputStream, final String sourceLabel) {
        try {
            final DocumentBuilder parser = XmlUtil.createDOMParser(true, true);
            // The JDK's default ErrorHandler prints every problem to System.err ("[Fatal Error] :1:37: ..."), outside the
            // logger; a fatal error is reported through the ParsingException below instead.
            parser.setErrorHandler(LOGGING_ERROR_HANDLER);
            final Document doc = parser.parse(inputStream);
            final Element sqlMapperElement = doc.getDocumentElement();

            if (sqlMapperElement == null || !SqlMapper.SQL_MAPPER.equals(sqlMapperElement.getTagName())) {
                throw new ParsingException("Root element must be '" + SqlMapper.SQL_MAPPER + "' in: " + sourceLabel);
            }

            // Names read out of an XML 1.0 document are already valid XML 1.0 Names, so only the cheap checks apply. XML 1.1
            // Names are wider than what saveTo(...), an XML 1.0 serializer, accepts, so any other version is still validated.
            final boolean validateNames = !"1.0".equals(doc.getXmlVersion());
            final NodeList children = sqlMapperElement.getChildNodes();
            int loadedCount = 0;

            for (int idx = 0, childCount = children.getLength(); idx < childCount; idx++) {
                final Node child = children.item(idx);

                if (child.getNodeType() != Node.ELEMENT_NODE) {
                    continue;
                }

                final Element sqlElement = (Element) child;

                if (!SQL.equals(sqlElement.getTagName())) {
                    throw new ParsingException("Unexpected child element '<" + sqlElement.getTagName() + ">' under '<" + SQL_MAPPER + ">' in: " + sourceLabel);
                }

                for (Node inner = sqlElement.getFirstChild(); inner != null; inner = inner.getNextSibling()) {
                    if (inner.getNodeType() == Node.ELEMENT_NODE) {
                        throw new ParsingException(
                                "Nested XML element '<" + inner.getNodeName() + ">' is not allowed inside '<" + SQL + ">' in: " + sourceLabel);
                    }
                }

                final NamedNodeMap attributes = sqlElement.getAttributes();
                final int attrCount = attributes == null ? 0 : attributes.getLength();
                String id = null;
                Map<String, String> attrMap = null;

                for (int a = 0; a < attrCount; a++) {
                    final Node attr = attributes.item(a);
                    final String attrName = attr.getNodeName();
                    final String attrValue = attr.getNodeValue();

                    if (ID.equals(attrName)) {
                        id = attrValue;
                    } else {
                        if (attrMap == null) {
                            attrMap = new LinkedHashMap<>(attrCount);
                        }

                        attrMap.put(attrName, attrValue);
                    }
                }

                try {
                    sqlMapper.add(id, XmlUtil.getTextContent(sqlElement), attrMap, validateNames);
                    loadedCount++;
                } catch (final IllegalArgumentException e) {
                    // Name the offending source so a failure while loading multiple files/streams
                    // is diagnosable (the id/body validation in add(...) knows nothing about it).
                    throw new IllegalArgumentException("Invalid <sql> definition in " + sourceLabel + ": " + e.getMessage(), e);
                }
            }

            if (logger.isDebugEnabled()) {
                logger.debug("Loaded {} SQL statements from: {}", loadedCount, sourceLabel);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to read SQL mapper XML from: " + sourceLabel, e);
        } catch (final SAXException e) {
            throw new ParsingException("Failed to parse SQL mapper XML from: " + sourceLabel + ": " + describe(e), e);
        }
    }

    /**
     * The parser's message (or, if it has none, the exception's class name), prefixed with the line and column of a
     * {@link SAXParseException}.
     */
    private static String describe(final SAXException e) {
        final String message = e.getMessage() == null ? e.getClass().getName() : e.getMessage();

        return e instanceof final SAXParseException pe ? "line " + pe.getLineNumber() + ", column " + pe.getColumnNumber() + ": " + message : message;
    }

    /**
     * Returns an immutable snapshot of all SQL identifiers registered in this mapper.
     * The returned set is a copy taken at call time; subsequent modifications to this mapper
     * (via {@link #add}, {@link #remove}, etc.) are <i>not</i> reflected in a previously returned set.
     * The snapshot maintains the insertion order of SQL definitions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
     * ImmutableSet<String> ids = mapper.ids();
     * ids.forEach(id -> System.out.println("Available SQL: " + id));
     * }</pre>
     *
     * @return an immutable snapshot of all SQL identifiers in this mapper, maintaining insertion order
     */
    public ImmutableSet<String> ids() {
        if (sqlMap.isEmpty()) {
            return ImmutableSet.empty();
        }

        // Snapshot the keys into a private LinkedHashSet, which keeps the documented insertion
        // order, and wrap it: nothing else references the copy, so wrap(...) is safe and makes
        // exactly one copy.
        return ImmutableSet.wrap(new LinkedHashSet<>(sqlMap.keySet()));
    }

    /**
     * Retrieves the parsed SQL associated with the specified identifier.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
     *
     * ParsedSql sql = mapper.get("findAccountById");
     * if (sql != null) {
     *     String parameterizedSql = sql.parameterizedSql();
     *     // Use with PreparedStatement
     *     PreparedStatement stmt = connection.prepareStatement(parameterizedSql);
     * }
     *
     * // Returns null for unknown ids
     * ParsedSql unknown = mapper.get("nonExistentId");
     * // unknown is null
     * }</pre>
     *
     * @param id the SQL identifier to look up
     * @return the {@link ParsedSql} object, or {@code null} if the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} characters, or is not found
     */
    public ParsedSql get(final String id) {
        if (!isValidLookupId(id)) {
            return null;
        }

        return sqlMap.get(id);
    }

    /**
     * Returns {@code true} if this mapper contains an SQL registered under the specified identifier.
     * The id is validated using the same rules as {@link #get(String)}: an id that is {@code null},
     * empty, or exceeds {@link #MAX_ID_LENGTH} characters can never be present and therefore yields
     * {@code false} without throwing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
     * boolean present = mapper.containsId("findAccountById");
     * boolean absent = mapper.containsId("nonExistentId");   // false
     * }</pre>
     *
     * @param id the SQL identifier to test
     * @return {@code true} if a matching SQL is registered; {@code false} if the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} characters, or is not found
     * @see #get(String)
     */
    public boolean containsId(final String id) {
        return isValidLookupId(id) && sqlMap.containsKey(id);
    }

    /**
     * Retrieves the attributes associated with the specified SQL identifier.
     * Attributes may include batchSize, fetchSize, resultSetType, timeout, etc.
     *
     * <p>If a caller supplied an {@code "id"} entry in the attributes map to
     * {@link #add(String, ParsedSql, Map)} or {@link #add(String, String, Map)}, it is present in the returned map; it is informational
     * only and is ignored by the {@code saveTo} methods, which always write the canonical identifier.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Given XML: <sql id="batchInsert" batchSize="100" timeout="30">...</sql>
     * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
     *
     * ImmutableMap<String, String> attrs = mapper.attributes("batchInsert");
     * if (attrs != null) {
     *     String batchSize = attrs.get("batchSize");   // "100"
     *     String timeout = attrs.get("timeout");       // "30"
     * }
     *
     * // Returns null for unknown ids
     * ImmutableMap<String, String> unknown = mapper.attributes("nonExistentId");
     * // unknown is null
     * }</pre>
     *
     * @param id the SQL identifier to look up
     * @return an immutable map of attribute names to values, or {@code null} if the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} characters, or is not found
     */
    public ImmutableMap<String, String> attributes(final String id) {
        if (!isValidLookupId(id)) {
            return null; // NOSONAR
        }

        final ImmutableMap<String, String> attrs = attrsMap.get(id);

        if (attrs != null) {
            return attrs;
        }

        return sqlMap.containsKey(id) ? ImmutableMap.empty() : null; // NOSONAR
    }

    /**
     * Adds a parsed SQL with the specified identifier and no attributes
     * ({@link #attributes(String)} returns an empty map for it).
     * This method validates the ID and throws an exception if an SQL with the same ID already exists.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * ParsedSql parsedSql = ParsedSql.parse("select * from users where id = ?");
     * mapper.add("findUserById", parsedSql);
     *
     * // Later, retrieve the SQL
     * ParsedSql retrieved = mapper.get("findUserById");   // returns the same parsedSql instance just added
     * }</pre>
     *
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} characters)
     * @param sql the parsed SQL to associate with the identifier (must not be {@code null})
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} characters, or already exists, or if {@code sql} is {@code null}
     */
    public void add(final String id, final ParsedSql sql) {
        checkId(id);
        N.checkArgNotNull(sql, cs.sql);

        sqlMap.put(id, sql);

        if (logger.isDebugEnabled()) {
            logger.debug("Added SQL mapping: id='{}'", id);
        }
    }

    /**
     * Adds a parsed SQL with the specified identifier and attributes.
     * This method validates the ID and throws an exception if an SQL with the same ID already exists.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * ParsedSql parsedSql = ParsedSql.parse("insert into users (id, name) values (?, ?)");
     * Map<String, String> attrs = new HashMap<>();
     * attrs.put("batchSize", "100");
     * mapper.add("insertUser", parsedSql, attrs);
     * }</pre>
     *
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} characters)
     * @param sql the parsed SQL to associate with the identifier (must not be {@code null})
     * @param attributes additional XML attributes for the SQL (e.g., batchSize, fetchSize, resultSetType, timeout);
     *              may be null or empty, but keys must be valid non-namespace XML attribute names and values must be non-null.
     *              The key {@code "id"} ({@link #ID}) is reserved: a caller-supplied {@code "id"} entry is stored and
     *              returned by {@link #attributes(String)}, but is ignored by the {@code saveTo} methods, which always
     *              write the canonical identifier
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} characters, or already exists; if {@code sql} is {@code null};
     *                                  or if {@code attributes} contains a {@code null}/empty/invalid or namespace-qualified
     *                                  XML attribute name, or a {@code null} value
     * @throws UncheckedException if {@code attributes} contains a name requiring DOM fallback validation and the XML
     *         parser cannot be configured
     */
    public void add(final String id, final ParsedSql sql, final Map<String, String> attributes) {
        checkId(id);
        N.checkArgNotNull(sql, cs.sql);

        final ImmutableMap<String, String> immutableAttrs = copyAttributes(attributes, true);
        sqlMap.put(id, sql);

        if (!immutableAttrs.isEmpty()) {
            attrsMap.put(id, immutableAttrs);
        }

        if (logger.isDebugEnabled()) {
            logger.debug("Added SQL mapping: id='{}'", id);
        }
    }

    /**
     * Adds a SQL string with the specified identifier and no attributes.
     * The SQL string will be parsed using {@link ParsedSql#parse(String)} before storing.
     * This is a convenience overload of {@link #add(String, String, Map)} with an empty attribute map.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * mapper.add("findAll", "select * from users");
     * }</pre>
     *
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} characters)
     * @param sql the SQL string to parse and store (must not be {@code null} or blank)
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} characters, or already exists, or if {@code sql} is {@code null}
     *                                  or is rejected by {@link ParsedSql#parse(String)} (blank SQL, mixed parameter styles,
     *                                  or malformed parameters)
     */
    public void add(final String id, final String sql) {
        add(id, sql, null);
    }

    /**
     * Adds a SQL string with the specified identifier and attributes.
     * The SQL string will be parsed using {@link ParsedSql#parse(String)} before storing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * Map<String, String> attrs = new HashMap<>();
     * attrs.put("batchSize", "100");
     * attrs.put("timeout", "30");
     * mapper.add("insertUser", "insert into users (id, name) values (?, ?)", attrs);
     * }</pre>
     *
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} characters)
     * @param sql the SQL string to parse and store (must not be {@code null} or blank)
     * @param attributes additional XML attributes for the SQL (e.g., batchSize, fetchSize, resultSetType, timeout);
     *              may be null or empty, but keys must be valid non-namespace XML attribute names and values must be non-null.
     *              The key {@code "id"} ({@link #ID}) is reserved: a caller-supplied {@code "id"} entry is stored and
     *              returned by {@link #attributes(String)}, but is ignored by the {@code saveTo} methods, which always
     *              write the canonical identifier
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} characters, or already exists; if {@code sql} is {@code null}
     *                                  or is rejected by {@link ParsedSql#parse(String)} (blank SQL, mixed parameter styles,
     *                                  or malformed parameters); or if {@code attributes} contains a {@code null}/empty/invalid
     *                                  or namespace-qualified XML attribute name, or a {@code null} value
     * @throws UncheckedException if {@code attributes} contains a name requiring DOM fallback validation and the XML
     *         parser cannot be configured
     */
    public void add(final String id, final String sql, final Map<String, String> attributes) {
        add(id, sql, attributes, true);
    }

    /**
     * Implementation of {@link #add(String, String, Map)}; {@code validateNames} is {@code false} only for attributes
     * read out of a parsed XML 1.0 document, whose names are valid XML 1.0 Names by construction.
     */
    private void add(final String id, final String sql, final Map<String, String> attributes, final boolean validateNames) {
        checkId(id);
        N.checkArgNotNull(sql, cs.sql);

        final ParsedSql parsedSql = ParsedSql.parse(sql);
        final ImmutableMap<String, String> immutableAttrs = copyAttributes(attributes, validateNames);
        sqlMap.put(id, parsedSql);

        if (!immutableAttrs.isEmpty()) {
            attrsMap.put(id, immutableAttrs);
        }

        if (logger.isDebugEnabled()) {
            logger.debug("Added SQL mapping: id='{}'", id);
        }
    }

    /**
     * Validates the SQL identifier according to the following rules:
     * <ul>
     *   <li>Must not be {@code null} or empty</li>
     *   <li>Must not contain whitespace</li>
     *   <li>Must not exceed {@value #MAX_ID_LENGTH} characters</li>
     *   <li>Must not already exist in the mapper</li>
     * </ul>
     *
     * @param id the identifier to validate
     * @throws IllegalArgumentException if {@code id} is {@code null} or empty, contains whitespace, exceeds
     *         {@value #MAX_ID_LENGTH} characters, or is already registered in this mapper
     */
    private void checkId(final String id) {
        N.checkArgNotEmpty(id, cs.id);

        N.checkArgument(!Strings.containsWhitespace(id), "SQL id '%s' contains whitespace characters", id);
        N.checkArgument(id.length() <= MAX_ID_LENGTH, "SQL id '%s' exceeds maximum length of %s characters", id, MAX_ID_LENGTH);
        N.checkArgument(!sqlMap.containsKey(id), "SQL id '%s' already exists. Use a unique identifier", id);
    }

    /**
     * Validates and copies the supplied XML attribute map into an immutable map. Each attribute name
     * must be non-empty and a valid non-namespace XML attribute name ({@code xmlns} and names
     * containing {@code ':'} are rejected), and each value must be non-{@code null}.
     *
     * @param attrs the attributes to copy (may be {@code null} or empty)
     * @param validateNames whether to check each name against the XML Name grammar; {@code false} only for
     *        attributes read out of a parsed XML 1.0 document, which are valid by construction
     * @return an immutable copy of {@code attrs}, or an empty immutable map if {@code attrs} is {@code null} or empty
     * @throws UncheckedException if {@code validateNames} is {@code true}, an attribute name is not a plain ASCII XML Name
     *         (so it needs the DOM fallback validation), and the XML parser cannot be configured
     * @throws IllegalArgumentException if an attribute name is {@code null}, empty, namespace-qualified,
     *         or (when {@code validateNames}) not a valid XML attribute name, or if an attribute value is {@code null}
     */
    private static ImmutableMap<String, String> copyAttributes(final Map<String, String> attrs, final boolean validateNames) {
        if (attrs == null || attrs.isEmpty()) {
            return ImmutableMap.empty();
        }

        // Copy first so validation and the stored map see one stable set of entries.
        final ImmutableMap<String, String> copy = ImmutableMap.copyOf(attrs);

        for (final Map.Entry<String, String> entry : copy.entrySet()) {
            N.checkArgNotEmpty(entry.getKey(), "XML attribute name must not be null or empty");
            N.checkArgNotNull(entry.getValue(), "XML attribute value for '" + entry.getKey() + "' must not be null");

            N.checkArgument(entry.getKey().indexOf(':') < 0 && !"xmlns".equals(entry.getKey()), "Namespace-qualified XML attributes are not supported: %s",
                    entry.getKey());

            if (validateNames) {
                checkXmlAttributeName(entry.getKey());
            }
        }

        return copy;
    }

    /**
     * Validates {@code name} against the XML Name grammar.
     *
     * @param name the attribute name to validate
     * @throws UncheckedException if {@code name} requires DOM fallback validation and the XML parser cannot be configured
     * @throws IllegalArgumentException if {@code name} is not a valid XML attribute name
     */
    private static void checkXmlAttributeName(final String name) {
        // Lock-free fast path for ordinary ASCII XML 1.0 Names (":" and "xmlns" are already rejected by copyAttributes).
        if (isAsciiXmlAttributeName(name)) {
            return;
        }

        // Delegate full XML Name validation (including non-ASCII Unicode NameStartChar/NameChar ranges and
        // invalid-name rejection) to the same DOM implementation used by saveTo(...). One document is created
        // lazily and shared (a DocumentBuilder per call was the dominant cost of add); DOM nodes are not
        // thread-safe, hence the lock.
        synchronized (VALIDATION_LOCK) {
            if (validationDocument == null) {
                validationDocument = XmlUtil.createDOMParser(true, true).newDocument();
            }

            try {
                validationDocument.createAttribute(name);
            } catch (final DOMException e) {
                throw new IllegalArgumentException("Invalid XML attribute name: " + name, e);
            }
        }
    }

    /** Returns {@code true} if {@code name} matches the non-colon ASCII XML 1.0 Name grammar {@code [A-Za-z_][A-Za-z0-9_.-]*}. */
    private static boolean isAsciiXmlAttributeName(final String name) {
        final int len = name.length();

        if (len == 0) {
            return false;
        }

        final char first = name.charAt(0);

        if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || first == '_')) {
            return false;
        }

        for (int i = 1; i < len; i++) {
            final char ch = name.charAt(i);

            if (!((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-' || ch == '.')) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns {@code true} if {@code id} could plausibly be a stored key: non-empty and no longer
     * than {@link #MAX_ID_LENGTH}. Used by the silent lookup/remove methods to skip ids that can
     * never be present (as opposed to {@link #checkId(String)}, which throws on invalid input).
     *
     * @param id the identifier to test
     * @return {@code true} if the id is non-null, non-empty, and does not exceed {@link #MAX_ID_LENGTH} characters
     */
    private static boolean isValidLookupId(final String id) {
        return Strings.isNotEmpty(id) && id.length() <= MAX_ID_LENGTH;
    }

    /**
     * Removes the SQL and its attributes associated with the specified identifier.
     * If the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} characters, or is not found, this method does nothing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
     * mapper.remove("deprecatedQuery");
     * // Verify removal
     * boolean removed = mapper.get("deprecatedQuery") == null;
     * }</pre>
     *
     * @param id the SQL identifier to remove
     */
    public void remove(final String id) {
        if (!isValidLookupId(id)) {
            return;
        }

        final boolean removedSql = sqlMap.remove(id) != null;
        final boolean removedAttrs = attrsMap.remove(id) != null;

        if ((removedSql || removedAttrs) && logger.isDebugEnabled()) {
            logger.debug("Removed SQL mapping: id='{}'", id);
        }
    }

    /**
     * Creates a shallow copy of this SqlMapper instance.
     * The copy contains references to the same ParsedSql objects and attribute maps from the original.
     * Modifications to one mapper (adding/removing entries) will not affect the other.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper original = SqlMapper.loadFrom("sql/queries.xml");
     * SqlMapper copy = original.copy();
     *
     * // Modifications to the copy do not affect the original
     * copy.add("newQuery", ParsedSql.parse("SELECT 1"));
     * boolean originalHasIt = original.get("newQuery") != null;  // false
     * boolean copyHasIt = copy.get("newQuery") != null;          // true
     * }</pre>
     *
     * @return a new SqlMapper instance with the same SQL definitions and attributes
     */
    public SqlMapper copy() {
        final SqlMapper copy = new SqlMapper();

        copy.sqlMap.putAll(sqlMap);
        copy.attrsMap.putAll(attrsMap);

        return copy;
    }

    /**
     * Saves all SQL definitions in this mapper to an XML file.
     * The output format matches the expected input format for {@link #loadFrom(String)}.
     * If the file already exists, it will be overwritten.
     *
     * <p>The canonical SQL identifier (the registered map key) is always written as the
     * {@code id} attribute and is protected from being overridden: any stray {@code id}
     * entry in a SQL's attributes map is ignored when emitting attributes.</p>
     *
     * <p>Structure of the output (the actual output adds no indentation or line breaks between elements, so it is a
     * single line unless a SQL body contains line breaks; it is prefixed by an XML declaration, with attributes in
     * name order; the {@code id} attribute is sorted together with the others):</p>
     * <pre>{@code
     * <sqlMapper>
     *     <sql fetchSize="100" id="findUser">select * from users where id = ?</sql>
     *     <sql id="updateUser">update users set name = ? where id = ?</sql>
     * </sqlMapper>
     * }</pre>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * mapper.add("findUser", "select * from users where id = ?", Collections.emptyMap());
     * mapper.saveTo(new File("sql/queries.xml"));
     * }</pre>
     *
     * @param file the file to write to (will be created if it doesn't exist; parent directories will be created if needed)
     * @throws IllegalArgumentException if {@code file} is {@code null}
     * @throws IllegalStateException if a stored identifier, SQL body, or emitted attribute value contains an
     *         unpaired surrogate or an XML 1.0-invalid character; checked before creating directories or opening the file
     * @throws SecurityException if creating parent directories or opening {@code file} for writing is denied
     * @throws UncheckedIOException if creating, opening, writing, flushing, or closing the file fails
     * @throws UncheckedException if the XML parser or transformer cannot be configured or XML serialization fails
     */
    @SuppressFBWarnings("RV_RETURN_VALUE_IGNORED_BAD_PRACTICE")
    public void saveTo(final File file) {
        N.checkArgNotNull(file, cs.file);
        checkXmlContent();

        final File parent = file.getParentFile();

        // mkdirs-then-isDirectory is the race-free idiom: mkdirs() returns false when another thread or
        // process created the directory between any exists() check and the call.
        if (parent != null && !(parent.mkdirs() || parent.isDirectory())) {
            throw new UncheckedIOException(new IOException("Failed to create parent directories for file: " + file.getAbsolutePath()));
        }

        try (OutputStream os = new FileOutputStream(file)) {
            saveValidatedTo(os);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Writes this mapper to the specified file path.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * mapper.add("findUser", "select * from users where id = ?");
     * mapper.saveTo("sql/queries.xml");
     * }</pre>
     *
     * @param filePath the target file path; must not be {@code null}, empty, or blank
     * @throws IllegalArgumentException if {@code filePath} is {@code null}, empty, or blank
     * @throws IllegalStateException if a stored identifier, SQL body, or emitted attribute value contains an
     *         unpaired surrogate or an XML 1.0-invalid character; checked before creating directories or opening the file
     * @throws SecurityException if creating parent directories or opening {@code filePath} for writing is denied
     * @throws UncheckedIOException if creating, opening, writing, flushing, or closing the file fails
     * @throws UncheckedException if the XML parser or transformer cannot be configured or XML serialization fails
     */
    public void saveTo(final String filePath) {
        N.checkArgNotBlank(filePath, cs.filePath);
        saveTo(new File(filePath));
    }

    /**
     * Writes all SQL definitions in this mapper to the supplied output stream as XML.
     * The output format matches the expected input format for {@link #loadFrom(InputStream)}.
     * The stream is flushed but <i>not</i> closed by this method; the caller retains ownership
     * and is responsible for closing it.
     *
     * <p>The canonical SQL identifier (the registered map key) is always written as the
     * {@code id} attribute and is protected from being overridden: any stray {@code id}
     * entry in a SQL's attributes map is ignored when emitting attributes.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * mapper.add("findUser", "select * from users where id = ?");
     * try (OutputStream os = new FileOutputStream("sql/queries.xml")) {
     *     mapper.saveTo(os);
     * }
     * }</pre>
     *
     * @param outputStream the output stream to write to (not closed by this method)
     * @throws IllegalArgumentException if {@code outputStream} is {@code null}
     * @throws IllegalStateException if a stored identifier, SQL body, or emitted attribute value contains an
     *         unpaired surrogate or an XML 1.0-invalid character; checked before writing or flushing the stream
     * @throws UncheckedException if the XML parser or transformer cannot be configured or XML serialization fails
     * @throws UncheckedIOException if an I/O error occurs while writing to or flushing the stream
     */
    public void saveTo(final OutputStream outputStream) {
        N.checkArgNotNull(outputStream, cs.outputStream);
        checkXmlContent();
        saveValidatedTo(outputStream);
    }

    /** Serializes this mapper after {@link #checkXmlContent()} has already verified all entries. */
    private void saveValidatedTo(final OutputStream outputStream) {
        try {
            final Document doc = XmlUtil.createDOMParser(true, true).newDocument();
            final Element sqlMapperNode = doc.createElement(SqlMapper.SQL_MAPPER);

            for (final Map.Entry<String, ParsedSql> sqlEntry : sqlMap.entrySet()) {
                final Element sqlNode = doc.createElement(SQL);

                final Map<String, String> attrs = attrsMap.get(sqlEntry.getKey());

                if (!N.isEmpty(attrs)) {
                    for (final Map.Entry<String, String> entry : attrs.entrySet()) {
                        // Skip any stray "id" attribute in the attrs map so it cannot
                        // overwrite the canonical id we are about to set below.
                        if (ID.equals(entry.getKey())) {
                            continue;
                        }
                        sqlNode.setAttribute(entry.getKey(), entry.getValue());
                    }
                }

                // Set the id last to guarantee the entry key wins regardless of attrs contents.
                sqlNode.setAttribute(ID, sqlEntry.getKey());

                final Text sqlToken = doc.createTextNode(sqlEntry.getValue().originalSql());
                sqlNode.appendChild(sqlToken);
                sqlMapperNode.appendChild(sqlNode);
            }

            doc.appendChild(sqlMapperNode);

            XmlUtil.transform(doc, outputStream);

            outputStream.flush();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final UncheckedException e) {
            // XmlUtil.transform wraps serializer failures as UncheckedException(TransformerException). A write or
            // flush failure on outputStream arrives here as TransformerException <- SAXException <- IOException;
            // surface it under the documented type instead of leaking the transformer wrapper. The chain is walked
            // for the FIRST IOException rather than the root cause, because the IOException may itself carry a cause.
            // UncheckedIOException extends UncheckedException, so an already-wrapped one - caught directly (a stream
            // whose flush() throws it) or nested by the transformer (UncheckedException <- TransformerException <-
            // UncheckedIOException("custom message") <- IOException) - is rethrown as it is: rebuilding it from its
            // inner IOException would discard its own message.
            if (e instanceof UncheckedIOException) {
                throw e;
            }

            int depth = 0;

            for (Throwable cause = e.getCause(); cause != null && depth < 64; cause = cause.getCause(), depth++) {
                if (cause instanceof UncheckedIOException uioe) {
                    throw uioe;
                }

                if (cause instanceof IOException ioe) {
                    throw new UncheckedIOException(ioe);
                }
            }

            throw e;
        }
    }

    /**
     * Checks every value that will be serialized before a destination file or stream is modified.
     *
     * @throws IllegalStateException if a stored identifier, SQL body, or emitted attribute value contains
     *         an unpaired surrogate or a character excluded by the XML 1.0 {@code Char} production
     */
    private void checkXmlContent() {
        for (final Map.Entry<String, ParsedSql> entry : sqlMap.entrySet()) {
            final String id = entry.getKey();
            checkXmlCharacters(id, null, null);
            checkXmlCharacters(entry.getValue().originalSql(), id, null);

            final ImmutableMap<String, String> attrs = attrsMap.get(id);

            if (attrs != null) {
                for (final Map.Entry<String, String> attribute : attrs.entrySet()) {
                    final String attrName = attribute.getKey();

                    if (!ID.equals(attrName)) {
                        checkXmlCharacters(attribute.getValue(), id, attrName);
                    }
                }
            }
        }
    }

    /**
     * Validates XML 1.0 text without depending on a serializer's handling of malformed UTF-16.
     * Diagnostic descriptions are built lazily only when an invalid character is encountered.
     *
     * @param value the stored non-null value to inspect
     * @param sqlId the owning SQL identifier, or {@code null} when checking the identifier itself
     * @param attrName the attribute name, or {@code null} when checking the identifier or SQL body
     * @throws IllegalStateException if {@code value} contains a character that XML 1.0 cannot represent
     */
    private static void checkXmlCharacters(final String value, final String sqlId, final String attrName) {
        for (int index = 0; index < value.length();) {
            final int codePoint = value.codePointAt(index);

            if (!(codePoint == '\t' || codePoint == '\n' || codePoint == '\r' || codePoint >= 0x20 && codePoint <= 0xD7FF
                    || codePoint >= 0xE000 && codePoint <= 0xFFFD || codePoint >= 0x10000)) {
                final String description = attrName != null ? "Attribute '" + attrName + "' for '" + sqlId + "'"
                        : sqlId != null ? "SQL body for '" + sqlId + "'" : "SQL identifier";
                throw new IllegalStateException(description + " contains an invalid XML 1.0 character at index " + index + ": U+"
                        + Integer.toHexString(codePoint).toUpperCase(Locale.ROOT));
            }

            index += Character.charCount(codePoint);
        }
    }

    /**
     * Returns the number of SQL definitions registered in this mapper.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * int empty = mapper.size();   // 0
     * mapper.add("findAll", ParsedSql.parse("SELECT * FROM users"));
     * int one = mapper.size();     // 1
     * }</pre>
     *
     * @return the number of registered SQL definitions
     */
    public int size() {
        return sqlMap.size();
    }

    /**
     * Checks if this mapper contains no SQL definitions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper emptyMapper = new SqlMapper();
     * boolean empty = emptyMapper.isEmpty();  // true
     *
     * SqlMapper loadedMapper = SqlMapper.loadFrom("sql/queries.xml");
     * boolean hasEntries = !loadedMapper.isEmpty();  // true (assuming file has SQL definitions)
     * }</pre>
     *
     * @return {@code true} if the mapper contains no SQL definitions, {@code false} otherwise
     */
    public boolean isEmpty() {
        return sqlMap.isEmpty();
    }

    /**
     * Returns the hash code value for this {@code SqlMapper}.
     * The hash code is based on the internal SQL map and the attributes map.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper a = new SqlMapper();
     * a.add("q", ParsedSql.parse("SELECT 1"));
     * SqlMapper b = new SqlMapper();
     * b.add("q", ParsedSql.parse("SELECT 1"));
     * // Equal mappers produce equal hash codes
     * boolean sameHash = a.hashCode() == b.hashCode();   // true
     * }</pre>
     *
     * @return the hash code value
     */
    @Override
    public int hashCode() {
        return Objects.hash(sqlMap, attrsMap);
    }

    /**
     * Compares this {@code SqlMapper} to another object for equality.
     * Two {@code SqlMapper} instances are considered equal if they contain the same id-to-SQL mappings
     * and id-to-attributes mappings (order-independent, per {@link Map#equals(Object)}).
     * Note: equality ignores entry order, although {@link #ids()} and {@link #toString()} reflect insertion order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper a = new SqlMapper();
     * a.add("q", ParsedSql.parse("SELECT 1"));
     * SqlMapper b = new SqlMapper();
     * b.add("q", ParsedSql.parse("SELECT 1"));
     * SqlMapper c = new SqlMapper();
     * c.add("q", ParsedSql.parse("SELECT 2"));
     *
     * boolean eq = a.equals(b);                // true (same id-to-SQL mappings)
     * boolean ne = a.equals(c);                // false (different SQL for "q")
     * boolean notMapper = a.equals("text");    // false (not a SqlMapper)
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if {@code obj} is a {@code SqlMapper} whose internal SQL and attribute maps
     *         are equal to this mapper's; {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        return this == obj || (obj instanceof SqlMapper && N.equals(((SqlMapper) obj).sqlMap, sqlMap) && N.equals(((SqlMapper) obj).attrsMap, attrsMap));
    }

    /**
     * Returns a string representation of this {@code SqlMapper}.
     * The string contains all SQL definitions in the mapper, in insertion order; attributes are not included.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = new SqlMapper();
     * String empty = mapper.toString();   // "{}"
     *
     * mapper.add("findUser", ParsedSql.parse("select * from users where id = ?"));
     * String s = mapper.toString();       // contains "findUser" and the parsed SQL
     * }</pre>
     *
     * @return a string representation of this SQL mapper
     */
    @Override
    public String toString() {
        return sqlMap.toString();
    }
}
