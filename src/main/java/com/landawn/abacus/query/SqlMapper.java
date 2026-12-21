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

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;

import org.w3c.dom.DOMException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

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
 *     <sql id="batchInsertAccounts" batchSize="100" timeout="30">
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
 *   <li>{@code id} - unique identifier for the SQL (required, max {@value #MAX_ID_LENGTH} UTF-16 code units,
 *       must not contain whitespace, including non-breaking spaces)</li>
 *   <li>{@code batchSize} - default batch size for batch operations</li>
 *   <li>{@code fetchSize} - JDBC fetch size</li>
 *   <li>{@code resultSetType} - one of {@code FORWARD_ONLY}, {@code SCROLL_INSENSITIVE},
 *       {@code SCROLL_SENSITIVE} (see {@link #RESULT_SET_TYPE_MAP})</li>
 *   <li>{@code timeout} - query timeout in seconds</li>
 * </ul>
 *
 * <p>The root element must be an unnamespaced {@code <sqlMapper>} without attributes, and its only child elements may be unnamespaced
 * {@code <sql>} elements. A
 * {@code <sql>} element may hold only character data (CDATA sections are allowed; comments and processing instructions
 * are dropped without inserting whitespace, so a comment placed between two SQL tokens joins them). Any attribute on
 * the root element, any other child element of the root, any non-XML-whitespace text (or CDATA) placed directly under
 * the root outside every {@code <sql>}, or
 * any element nested inside a {@code <sql>}, is rejected with a {@link ParsingException}, as is a DOCTYPE declaration;
 * XML whitespace ({@code ' '}, {@code '\t'}, {@code '\n'}, {@code '\r'}), comments, and processing instructions between
 * the {@code <sql>} elements are ignored. Each SQL body is
 * parsed with {@link ParsedSql#parse(String)}, which trims it using {@link String#trim()} and rejects blank bodies,
 * including those consisting solely of nonbreaking spaces. Because the {@code saveTo}
 * methods write XML 1.0, a document declaring another XML version (such as 1.1) must not use attribute names or
 * characters (for example {@code &#1;}) that XML 1.0 cannot represent; such a definition is rejected with an
 * {@link IllegalArgumentException} when it is loaded.</p>
 *
 * <p>Saving takes a shallow snapshot of the definitions in insertion order, validates all values before touching
 * the destination and writes UTF-8 XML. The mapper retains no reference to the destination. Instances are mutable.
 * Complete configuration before sharing a mapper, or synchronize concurrent access if any thread modifies it.</p>
 * 
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * SqlMapper mapper = SqlMapper.loadFrom("sql/queries.xml");
 * // For multiple files, use SqlMapper.loadFrom("sql/users.xml", "sql/orders.xml").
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
     * Maximum allowed SQL identifier length in UTF-16 code units, as measured by {@link String#length()}.
     * A supplementary character uses two of the {@value} units.
     */
    public static final int MAX_ID_LENGTH = 128;

    /**
     * Registered SQL definitions keyed by id, in insertion order.
     */
    private final Map<String, ParsedSql> sqlMap;

    /**
     * Immutable non-empty attribute maps keyed by SQL id. Ids registered in {@link #sqlMap} without
     * attributes are omitted so attribute-free mappings pay no map-entry overhead.
     */
    private final Map<String, ImmutableMap<String, String>> attrsMap;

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
        sqlMap = new LinkedHashMap<>();
        attrsMap = new HashMap<>();
    }

    private SqlMapper(final int sqlCapacity, final int attrsCapacity) {
        sqlMap = LinkedHashMap.newLinkedHashMap(sqlCapacity);
        attrsMap = HashMap.newHashMap(attrsCapacity);
    }

    /**
     * Creates a SqlMapper instance by loading SQL definitions from one or more XML files.
     * Commas and semicolons separate paths. Each path is trimmed and blank segments are skipped.
     * To use a literal file name containing a comma or semicolon, call {@link #loadFrom(File...)}.
     * 
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Single file
     * SqlMapper mapper = SqlMapper.loadFrom("config/sql-mapper.xml");
     * 
     * // Multiple files
     * SqlMapper commaSeparated = SqlMapper.loadFrom("sql/users.xml,sql/orders.xml,sql/products.xml");
     * // or
     * SqlMapper semicolonSeparated = SqlMapper.loadFrom("sql/users.xml;sql/orders.xml;sql/products.xml");
     * }</pre>
     *
     * @param filePaths one or more file paths separated by ',' or ';' (must not be {@code null} or empty).
     *        Each path is resolved against the literal location first; when no file exists there, the common
     *        configuration directories and the working directory are searched recursively (case-insensitively) as a
     *        fallback, see {@link PropertiesUtil#findFile(String)}
     * @return a new SqlMapper instance loaded with SQL definitions from the specified files
     * @throws IllegalArgumentException if {@code filePaths} is {@code null}, empty, or resolves to no non-blank paths
     *         after splitting, if no file can be found for one of the paths, or if a loaded {@code <sql>} element has
     *         an invalid id (missing, empty, containing whitespace, exceeding {@link #MAX_ID_LENGTH} UTF-16 code units, or duplicated),
     *         a SQL body that {@link ParsedSql#parse(String)} rejects (blank, mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --}
     *         line ended by a lone CR, invisible identifier-ignorable characters in a parameter name, or a malformed
     *         {@code #{...}} marker), a {@code <sql>} attribute whose name is not a valid non-namespace XML name,
     *         or (in a document whose XML version is not 1.0) an id, SQL body, or
     *         attribute value containing a character that XML 1.0 cannot represent; the message names the offending
     *         definition and file
     * @throws SecurityException if access to a mapper file or a searched configuration directory is denied
     * @throws UncheckedIOException if a mapper file cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate a mapper document
     * @throws ParsingException if the XML content is invalid, or if any loaded document does not have an unnamespaced
     *         attributeless {@code <sqlMapper>} as its root element, has a child element other than an unnamespaced {@code <sql>} or
     *         non-XML-whitespace text under the root, has an element nested inside a {@code <sql>}, or declares a DOCTYPE
     */
    public static SqlMapper loadFrom(final String filePaths) {
        N.checkArgNotEmpty(filePaths, cs.filePaths);
        final String[] rawFilePaths = Splitter.with(SK._COMMA).trimResults().splitToArray(filePaths.replace(SK._SEMICOLON, SK._COMMA));
        final SqlMapper sqlMapper = new SqlMapper();
        final DocumentBuilder[] parserRef = new DocumentBuilder[1];
        boolean hasPath = false;

        for (final String subFilePath : rawFilePaths) {
            // Skip ASCII whitespace, Unicode space separators (e.g. U+00A0, U+3000), and control-only segments so they
            // never trigger a recursive working-directory walk via PropertiesUtil.findFile.
            if (!QueryUtil.isBlankOrControlOrSpaceOnly(subFilePath)) {
                loadPath(sqlMapper, subFilePath, parserRef);
                hasPath = true;
            }
        }

        N.checkArgument(hasPath, "File path is empty after splitting: %s", filePaths);

        return sqlMapper;
    }

    /**
     * Creates a SqlMapper by loading separately supplied file paths.
     * Unlike {@link #loadFrom(String)}, each path is used as given and is not split on ',' or ';'. Each path is
     * resolved against the literal location first; when no file exists there, the common configuration
     * directories and the working directory are searched recursively (case-insensitively) as a fallback, see
     * {@link PropertiesUtil#findFile(String)}. The supplied paths are snapshotted and validated before
     * the first file is opened. Duplicate ids across files are rejected.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper mapper = SqlMapper.loadFrom("sql/users.xml", "sql/orders.xml");
     * }</pre>
     *
     * @param firstFilePath the first XML mapper path; must not be {@code null}, empty, or consist only of whitespace,
     *        Unicode space characters, or ASCII control characters (including DEL)
     * @param additionalFilePaths additional XML mapper paths; no element may be {@code null}, empty, or consist only of
     *        whitespace, Unicode space characters, or ASCII control characters (including DEL)
     * @return a new mapper containing definitions from every supplied path
     * @throws IllegalArgumentException if {@code firstFilePath} is {@code null}, empty, or consists only of whitespace,
     *         Unicode space characters, or ASCII control characters (including DEL), if {@code additionalFilePaths}
     *         is {@code null} or contains such an element, if no file can be found for one of the
     *         paths, or if a loaded {@code <sql>} element has an invalid id (missing, empty, containing whitespace, exceeding
     *         {@link #MAX_ID_LENGTH} UTF-16 code units, or duplicated), a SQL body that {@link ParsedSql#parse(String)} rejects
     *         (blank, mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --} line ended by a lone CR,
     *         invisible identifier-ignorable characters in a parameter name, or a malformed {@code #{...}} marker), a {@code <sql>} attribute whose
     *         name is not a valid non-namespace XML name, or (in a document whose XML
     *         version is not 1.0) an id, SQL body, or attribute value containing a character that XML 1.0 cannot
     *         represent; the message names the offending definition and file
     * @throws SecurityException if access to a mapper file or a searched configuration directory is denied
     * @throws UncheckedIOException if a mapper file cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate a mapper document
     * @throws ParsingException if any XML document is invalid, does not have an unnamespaced attributeless {@code <sqlMapper>} as its root element, has a
     *         child element other than an unnamespaced {@code <sql>} or non-XML-whitespace text under the root, has an element nested
     *         inside a {@code <sql>}, or declares a DOCTYPE
     */
    public static SqlMapper loadFrom(final String firstFilePath, final String... additionalFilePaths) {
        if (QueryUtil.isBlankOrControlOrSpaceOnly(firstFilePath)) {
            throw new IllegalArgumentException("'" + cs.firstFilePath + "' cannot be null or empty or blank");
        }
        N.checkArgNotNull(additionalFilePaths, cs.additionalFilePaths);

        final String[] paths = additionalFilePaths.clone();
        for (int i = 0; i < paths.length; i++) {
            if (QueryUtil.isBlankOrControlOrSpaceOnly(paths[i])) {
                throw new IllegalArgumentException("additionalFilePaths[" + i + "] must not be null, empty, or blank");
            }
        }

        final SqlMapper sqlMapper = new SqlMapper();
        final DocumentBuilder[] parserRef = new DocumentBuilder[1];
        loadPath(sqlMapper, firstFilePath, parserRef);

        for (final String filePath : paths) {
            loadPath(sqlMapper, filePath, parserRef);
        }

        return sqlMapper;
    }

    /**
     * Resolves {@code filePath} (literal location first, then the common configuration directories as a
     * fallback) and loads the SQL definitions of the resolved file into {@code sqlMapper}.
     *
     * @param sqlMapper the mapper to populate
     * @param filePath the XML mapper path to resolve and load
     * @param parserRef single-element cache for reusing a DOM parser across files in one {@code loadFrom} call
     * @throws IllegalArgumentException if no file can be found for {@code filePath}, or if a loaded
     *         {@code <sql>} has a missing, whitespace-containing, overlong, or duplicate id; a blank SQL body,
     *         mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --} line ended by a lone CR, or malformed parameter text; an invalid or namespace-qualified XML
     *         attribute name; or (in a non-1.0 XML document) a character that XML 1.0
     *         cannot represent
     * @throws SecurityException if access to {@code filePath} or a searched configuration directory is denied
     * @throws UncheckedIOException if the resolved mapper file cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws ParsingException if the XML content is invalid or does not have an unnamespaced attributeless {@code <sqlMapper>} as its root element
     */
    private static void loadPath(final SqlMapper sqlMapper, final String filePath, final DocumentBuilder[] parserRef) {
        final File foundFile = PropertiesUtil.findFile(filePath);

        // findFile returns null when the path exists neither literally nor in the common
        // configuration directories; without this check formatPath would throw a bare NPE.
        // It can also resolve to a directory, which is not a loadable file.
        N.checkArgument(foundFile != null && foundFile.isFile(), "No file found for path: %s", filePath);

        loadFile(sqlMapper, PropertiesUtil.formatPath(foundFile), parserRef);
    }

    /**
     * Creates a SqlMapper instance by loading SQL definitions from one or more XML files.
     * Each file must contain a {@code <sqlMapper>} root element; definitions from all files are merged
     * into a single mapper. The array is snapshotted before validation, so changing it while a file
     * is being read cannot replace later files. Duplicate ids across files are rejected.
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
     *         exceeding {@link #MAX_ID_LENGTH} UTF-16 code units, or duplicated), a SQL body that
     *         {@link ParsedSql#parse(String)} rejects (blank, mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --} line ended by a lone CR,
     *         invisible identifier-ignorable characters in a parameter name, or a malformed {@code #{...}} marker), an attribute whose name is not a valid non-namespace XML name,
     *         or (in a document whose XML version is not 1.0) an id, SQL body, or
     *         attribute value containing a character that XML 1.0 cannot represent; the message names the offending
     *         definition and file
     * @throws SecurityException if access to a supplied mapper file is denied
     * @throws UncheckedIOException if a file does not exist, is not a regular file, or cannot be opened, read, or
     *         closed (unlike {@link #loadFrom(String)}, a missing file is not an
     *         {@code IllegalArgumentException} here)
     * @throws UncheckedException if the XML parser cannot be configured to load or validate a mapper document
     * @throws ParsingException if the XML content is invalid, or if any loaded document does not have an unnamespaced attributeless {@code <sqlMapper>} as its root element,
     *         has a child element other than an unnamespaced {@code <sql>} or non-XML-whitespace text under the root, has an element nested inside a {@code <sql>}, or declares a DOCTYPE
     */
    public static SqlMapper loadFrom(final File... files) {
        N.checkArgNotEmpty(files, cs.files);

        final File[] sources = files.clone();
        for (int i = 0; i < sources.length; i++) {
            if (sources[i] == null) {
                throw new IllegalArgumentException("files[" + i + "] must not be null");
            }
        }

        final SqlMapper sqlMapper = new SqlMapper();
        final DocumentBuilder[] parserRef = new DocumentBuilder[1];

        for (final File file : sources) {
            loadFile(sqlMapper, file, parserRef);
        }

        return sqlMapper;
    }

    /**
     * Creates a SqlMapper instance by loading SQL definitions from the supplied input stream.
     * The stream content must contain a {@code <sqlMapper>} root element.
     *
     * <p>The caller owns the stream. This method reads the XML at its current position and leaves
     * the stream open on both success and failure. It does not reset the stream after parsing.</p>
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
     *         id (missing, empty, containing whitespace, exceeding {@link #MAX_ID_LENGTH} UTF-16 code units, or duplicated), a SQL body that
     *         {@link ParsedSql#parse(String)} rejects (blank, mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --} line ended by a lone CR,
     *         invisible identifier-ignorable characters in a parameter name, or a malformed {@code #{...}} marker),
     *         an attribute whose name is not a valid non-namespace XML name, or (in a
     *         document whose XML version is not 1.0) an id, SQL body, or attribute value containing a character that
     *         XML 1.0 cannot represent; the message names the offending definition
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws UncheckedIOException if the XML parser cannot read {@code inputStream}
     * @throws ParsingException if the XML content is invalid, does not have an unnamespaced attributeless {@code <sqlMapper>} as its root element, has a
     *         child element other than an unnamespaced {@code <sql>} or non-XML-whitespace text under the root, has an element nested
     *         inside a {@code <sql>}, or declares a DOCTYPE
     */
    public static SqlMapper loadFrom(final InputStream inputStream) {
        N.checkArgNotNull(inputStream, cs.inputStream);

        final SqlMapper sqlMapper = new SqlMapper();
        // A JAXP parser may close its input even on malformed XML. Shield caller-owned streams
        // so parsing one document cannot close an enclosing archive or another shared source.
        loadStream(sqlMapper, new FilterInputStream(inputStream) {
            @Override
            public void close() {
                // The caller owns the underlying stream.
            }
        }, "input stream", null);

        return sqlMapper;
    }

    /**
     * Loads the SQL definitions from {@code file} into {@code sqlMapper}, opening and closing the file stream.
     *
     * @param sqlMapper the mapper to populate
     * @param file the XML file to read
     * @param parserRef single-element cache for reusing a DOM parser across files in one {@code loadFrom} call
     * @throws SecurityException if access to {@code file} is denied
     * @throws UncheckedIOException if {@code file} cannot be opened, read, or closed
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws ParsingException if the XML content is invalid or does not have an unnamespaced attributeless {@code <sqlMapper>} as its root element
     * @throws IllegalArgumentException if a loaded {@code <sql>} has a missing, whitespace-containing, overlong,
     *         or duplicate id; a blank SQL body, mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --} line ended by a lone CR, or malformed parameter text; an
     *         invalid or namespace-qualified XML attribute name; or (in a non-1.0 XML
     *         document) a character that XML 1.0 cannot represent
     */
    private static void loadFile(final SqlMapper sqlMapper, final File file, final DocumentBuilder[] parserRef) {
        if (logger.isInfoEnabled()) {
            logger.info("Loading SQL mapper from file: {}", file.getAbsolutePath());
        }

        try (InputStream inputStream = new FileInputStream(file)) {
            loadStream(sqlMapper, inputStream, file.getAbsolutePath(), parserRef);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to read SQL mapper file: " + file.getAbsolutePath(), e);
        }
    }

    /**
     * Parses the XML from {@code inputStream} and merges its {@code <sql>} definitions into {@code sqlMapper}.
     * The parser may close the supplied stream. Public stream loads shield the caller's stream,
     * and file loads close their own streams in a try-with-resources block.
     *
     * @param sqlMapper the mapper to populate
     * @param inputStream the input stream to read
     * @param sourceLabel a human-readable label identifying the source, used in log and error messages
     *        (an {@code IllegalArgumentException} raised by an invalid {@code <sql>} definition is
     *        rethrown with the definition's id, or its 1-based position when the id is missing or empty,
     *        and this label prepended to its message)
     * @param parserRef optional single-element cache for reusing a DOM parser across sequential file loads
     * @throws UncheckedException if the XML parser cannot be configured to load or validate the mapper document
     * @throws UncheckedIOException if the XML parser cannot read {@code inputStream}
     * @throws ParsingException if the XML content is invalid, does not have an unnamespaced attributeless {@code <sqlMapper>} as its root element,
     *         has a child element other than an unnamespaced {@code <sql>} or non-XML-whitespace text under the root, has an element
     *         nested inside a {@code <sql>}, or declares a DOCTYPE
     * @throws IllegalArgumentException if a loaded {@code <sql>} has a missing, whitespace-containing, overlong,
     *         or duplicate id; a blank SQL body, mixed parameter styles, an ambiguous {@code #} line, an ambiguous {@code --} line ended by a lone CR, or malformed parameter text; an
     *         invalid or namespace-qualified XML attribute name; or (in a non-1.0 XML
     *         document) a character that XML 1.0 cannot represent
     */
    private static void loadStream(final SqlMapper sqlMapper, final InputStream inputStream, final String sourceLabel, final DocumentBuilder[] parserRef) {
        try {
            final DocumentBuilder parser;
            if (parserRef != null && parserRef[0] != null) {
                parser = parserRef[0];
                parser.reset();
            } else {
                parser = XmlUtil.createDOMParser(true, true);
                if (parserRef != null) {
                    parserRef[0] = parser;
                }
            }
            // The JDK's default ErrorHandler prints every problem to System.err ("[Fatal Error] :1:37: ..."), outside the
            // logger; a fatal error is reported through the ParsingException below instead.
            parser.setErrorHandler(LOGGING_ERROR_HANDLER);
            final Document doc = parser.parse(inputStream);

            // Defense in depth: XmlUtil.createDOMParser already disables DOCTYPE declarations,
            // but guard explicitly so a parser-configuration change can never silently permit DTD/XXE input.
            if (doc.getDoctype() != null) {
                throw new ParsingException("DOCTYPE declaration is not allowed in: " + sourceLabel);
            }

            final Element sqlMapperElement = doc.getDocumentElement();

            if (sqlMapperElement == null || !SqlMapper.SQL_MAPPER.equals(sqlMapperElement.getTagName())) {
                throw new ParsingException("Root element must be '" + SqlMapper.SQL_MAPPER + "' in: " + sourceLabel);
            }

            if (sqlMapperElement.getNamespaceURI() != null) {
                throw new ParsingException("Root element '<" + SqlMapper.SQL_MAPPER + ">' must not declare an XML namespace in: " + sourceLabel);
            }

            if (sqlMapperElement.hasAttributes()) {
                final String attrName = sqlMapperElement.getAttributes().item(0).getNodeName();
                throw new ParsingException("Unexpected attribute '" + attrName + "' on root element '<" + SQL_MAPPER + ">' in: " + sourceLabel);
            }

            // Names and text read out of an XML 1.0 document are already valid XML 1.0, so only the cheap checks apply. XML 1.1
            // Names and characters (such as &#1;) are wider than what saveTo(...), an XML 1.0 serializer, accepts, so any
            // other version is still validated: names by store(...), characters by describeInvalidXmlDefinition(...).
            final boolean validateNames = !"1.0".equals(doc.getXmlVersion());
            int loadedCount = 0;

            for (Node child = sqlMapperElement.getFirstChild(); child != null; child = child.getNextSibling()) {
                final short nodeType = child.getNodeType();

                if (nodeType != Node.ELEMENT_NODE) {
                    // Only XML whitespace (S ::= #x20 | #x9 | #xD | #xA), comments, and processing instructions between
                    // <sql> elements are layout; any other character (including non-XML Unicode whitespace or XML 1.1 C0 controls)
                    // directly under the root is rejected rather than dropped silently.
                    if ((nodeType == Node.TEXT_NODE || nodeType == Node.CDATA_SECTION_NODE) && containsNonXmlWhitespace(child.getNodeValue())) {
                        throw new ParsingException("Unexpected text under '<" + SQL_MAPPER + ">' in: " + sourceLabel);
                    }

                    continue;
                }

                final Element sqlElement = (Element) child;

                if (!SQL.equals(sqlElement.getTagName())) {
                    throw new ParsingException("Unexpected child element '<" + sqlElement.getTagName() + ">' under '<" + SQL_MAPPER + ">' in: " + sourceLabel);
                }

                if (sqlElement.getNamespaceURI() != null) {
                    throw new ParsingException("Child element '<" + SQL + ">' must not declare an XML namespace in: " + sourceLabel);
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
                    } else if (attrCount == 2) {
                        // A valid definition with two attributes has exactly one besides id.
                        // Missing ids are rejected below before any attributes are published.
                        attrMap = Collections.singletonMap(attrName, attrValue);
                    } else {
                        if (attrMap == null) {
                            attrMap = LinkedHashMap.newLinkedHashMap(attrCount - 1); // "id" is stored separately
                        }

                        attrMap.put(attrName, attrValue);
                    }
                }

                try {
                    sqlMapper.checkId(id);
                    final String body = XmlUtil.getTextContent(sqlElement);

                    if (validateNames) {
                        final String error = describeInvalidXmlDefinition(id, body, attrMap);
                        if (error != null) {
                            throw new IllegalArgumentException(error);
                        }
                    }

                    // This map belongs exclusively to the loader. Public add methods must snapshot caller-owned maps.
                    sqlMapper.store(id, ParsedSql.parse(body), attrMap == null ? ImmutableMap.empty() : ImmutableMap.wrap(attrMap), validateNames);
                    loadedCount++;
                } catch (final IllegalArgumentException e) {
                    // Name the offending definition and source so a failure while loading multiple files/streams is
                    // diagnosable (the id/body validators know nothing about either). A failure ends the
                    // load, so every earlier <sql> loaded and loadedCount + 1 is this element's 1-based position.
                    final String definition = Strings.isEmpty(id) ? "#" + (loadedCount + 1) : "'" + id + "'";
                    throw new IllegalArgumentException("Invalid <sql> definition " + definition + " in " + sourceLabel + ": " + e.getMessage(), e);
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

    private static boolean containsNonXmlWhitespace(final String text) {
        if (text == null) {
            return false;
        }

        for (int i = 0, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);
            if (ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r') {
                return true;
            }
        }

        return false;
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
        if (sqlMap.size() == 1) {
            return ImmutableSet.wrap(Collections.singleton(sqlMap.keySet().iterator().next()));
        }

        // Only this snapshot owns the copy, so wrapping it preserves insertion order without a second copy.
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
     *     try (PreparedStatement stmt = connection.prepareStatement(parameterizedSql)) {
     *         stmt.setLong(1, 42L);   // binds the account id
     *         try (ResultSet rows = stmt.executeQuery()) {
     *             // Read the matching account here.
     *         }
     *     }
     * }
     *
     * // Returns null for unknown ids
     * ParsedSql unknown = mapper.get("nonExistentId");
     * // unknown is null
     * }</pre>
     *
     * @param id the SQL identifier to look up
     * @return the {@link ParsedSql} object, or {@code null} if the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} UTF-16 code units, or is not found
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
     * empty, or exceeds {@link #MAX_ID_LENGTH} UTF-16 code units can never be present and therefore yields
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
     * @return {@code true} if a matching SQL is registered; {@code false} if the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} UTF-16 code units, or is not found
     * @see #get(String)
     */
    public boolean containsId(final String id) {
        return isValidLookupId(id) && sqlMap.containsKey(id);
    }

    /**
     * Retrieves the attributes associated with the specified SQL identifier.
     * Attributes may include batchSize, fetchSize, resultSetType, timeout, etc.
     * For a definition added programmatically, the map iterates in the iteration order of the supplied map; for one
     * loaded from XML, it iterates in the order the XML parser reports the attributes (the JDK's built-in parser sorts
     * them by name), which is not necessarily their document order. The map never contains an {@code "id"} entry:
     * the identifier is the lookup key, not an attribute.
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
     * @return an immutable map of attribute names to values (an empty immutable map if the id is registered without
     *         attributes), or {@code null} if the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} UTF-16 code units, or is not found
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
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} UTF-16 code units)
     * @param sql the parsed SQL to associate with the identifier (must not be {@code null})
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} UTF-16 code units, or already exists, or if {@code sql} is {@code null}
     */
    public void add(final String id, final ParsedSql sql) {
        add(id, sql, null);
    }

    /**
     * Registers parsed SQL under a unique identifier with a snapshot of the supplied attributes.
     * Attribute names are checked here. XML 1.0 character checks on the identifier, SQL text and
     * attribute values take place when saving the mapper.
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
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} UTF-16 code units)
     * @param sql the parsed SQL to associate with the identifier (must not be {@code null})
     * @param attributes additional XML attributes for the SQL (e.g., batchSize, fetchSize, resultSetType, timeout);
     *              may be null or empty. Keys must be distinct by string value and valid non-namespace XML attribute names. Values must be non-null strings.
     *              The key {@code "id"} ({@link #ID}) is reserved for the identifier and must not be supplied
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} UTF-16 code units, or already exists; if {@code sql} is {@code null};
     *                                  or if {@code attributes} contains a {@code null} entry, a {@code null}/empty/non-string/invalid
     *                                  or namespace-qualified XML attribute name, a duplicate name, the reserved name {@code "id"},
     *                                  or a {@code null} or non-string value
     * @throws UncheckedException if {@code attributes} contains a name requiring DOM fallback validation and the XML
     *         parser cannot be configured
     */
    public void add(final String id, final ParsedSql sql, final Map<String, String> attributes) {
        checkId(id);
        N.checkArgNotNull(sql, cs.sql);

        store(id, sql, snapshotAttributes(attributes), true);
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
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} UTF-16 code units)
     * @param sql the SQL string to parse and store (must not be {@code null} or blank)
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} UTF-16 code units, or already exists, or if {@code sql} is {@code null}
     *                                  or is rejected by {@link ParsedSql#parse(String)} (blank SQL, mixed parameter styles, an ambiguous {@code #} line,
     *                                  or malformed parameters)
     */
    public void add(final String id, final String sql) {
        add(id, sql, null);
    }

    /**
     * Parses the SQL using {@link ParsedSql#parse(String)} and registers it under a unique identifier
     * with a snapshot of the supplied attributes. Attribute names are checked here. XML 1.0 character
     * checks on the identifier, SQL text and attribute values take place when saving the mapper.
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
     * @param id the SQL identifier (must not be {@code null} or empty, must not contain whitespace, and must not exceed {@link #MAX_ID_LENGTH} UTF-16 code units)
     * @param sql the SQL string to parse and store (must not be {@code null} or blank)
     * @param attributes additional XML attributes for the SQL (e.g., batchSize, fetchSize, resultSetType, timeout);
     *              may be null or empty. Keys must be distinct by string value and valid non-namespace XML attribute names. Values must be non-null strings.
     *              The key {@code "id"} ({@link #ID}) is reserved for the identifier and must not be supplied
     * @throws IllegalArgumentException if {@code id} is {@code null}/empty, contains whitespace, exceeds
     *                                  {@link #MAX_ID_LENGTH} UTF-16 code units, or already exists; if {@code sql} is {@code null}
     *                                  or is rejected by {@link ParsedSql#parse(String)} (blank SQL, mixed parameter styles, an ambiguous {@code #} line,
     *                                  or malformed parameters); or if {@code attributes} contains a {@code null} entry, a {@code null}/empty/non-string/invalid
     *                                  or namespace-qualified XML attribute name, a duplicate name, the reserved name {@code "id"}, or a
     *                                  {@code null} or non-string value
     * @throws UncheckedException if {@code attributes} contains a name requiring DOM fallback validation and the XML
     *         parser cannot be configured
     */
    public void add(final String id, final String sql, final Map<String, String> attributes) {
        checkId(id);
        N.checkArgNotNull(sql, cs.sql);

        store(id, ParsedSql.parse(sql), snapshotAttributes(attributes), true);
    }

    private static ImmutableMap<String, String> snapshotAttributes(final Map<String, String> attributes) {
        if (attributes == null) {
            return ImmutableMap.empty();
        }

        final Map<String, String> copy = QueryUtil.copyDistinctKeys(attributes, cs.attributes);
        if (copy.isEmpty()) {
            return ImmutableMap.empty();
        }
        if (copy.size() == 1) {
            // Inspect via wildcard Entry<?, ?> so raw Maps containing non-String keys/values reach validateAttributes
            // (which throws IllegalArgumentException) instead of failing with a synthetic ClassCastException here.
            final Map.Entry<?, ?> entry = copy.entrySet().iterator().next();
            if (entry.getKey() instanceof final String key && entry.getValue() instanceof final String value) {
                return ImmutableMap.wrap(Collections.singletonMap(key, value));
            }
        }

        return ImmutableMap.wrap(copy);
    }

    /** Validates the immutable snapshot before publishing either entry. The caller has already checked the id. */
    private void store(final String id, final ParsedSql sql, final ImmutableMap<String, String> attributes, final boolean validateNames) {
        if (!attributes.isEmpty()) {
            validateAttributes(attributes, validateNames);
        }

        // Copying a caller-supplied attribute map can run user code that registers this id
        // after checkId(). Preserve that mapping and its attributes as a single definition.
        if (sqlMap.putIfAbsent(id, sql) != null) {
            throw new IllegalArgumentException("SQL id '" + id + "' already exists. Use a unique identifier");
        }

        if (!attributes.isEmpty()) {
            attrsMap.put(id, attributes);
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
     *   <li>Must not exceed {@value #MAX_ID_LENGTH} UTF-16 code units</li>
     *   <li>Must not already exist in the mapper</li>
     * </ul>
     *
     * @param id the identifier to validate
     * @throws IllegalArgumentException if {@code id} is {@code null} or empty, contains whitespace, exceeds
     *         {@value #MAX_ID_LENGTH} UTF-16 code units, or is already registered in this mapper
     */
    private void checkId(final String id) {
        N.checkArgNotEmpty(id, cs.id);

        N.checkArgument(id.length() <= MAX_ID_LENGTH, "SQL id '%s' exceeds maximum length of %s UTF-16 code units", id, MAX_ID_LENGTH);

        for (int i = 0; i < id.length(); i++) {
            final char ch = id.charAt(i);

            // NEXT LINE has the Unicode White_Space property but neither Java predicate includes it.
            if (ch == '\u0085' || Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
                throw new IllegalArgumentException("SQL id '" + id + "' contains whitespace characters");
            }
        }

        N.checkArgument(!sqlMap.containsKey(id), "SQL id '%s' already exists. Use a unique identifier", id);
    }

    /**
     * Validates the supplied XML attribute map. Each attribute name
     * must be non-empty, must not be the reserved {@code "id"} ({@link #ID}), and must be a valid non-namespace
     * XML attribute name ({@code xmlns} and names containing {@code ':'} are rejected), and each value must be
     * non-{@code null}.
     *
     * @param attrs the attributes to validate
     * @param validateNames whether to check each name against the XML Name grammar; {@code false} only for
     *        attributes read out of a parsed XML 1.0 document, which are valid by construction
     * @throws UncheckedException if {@code validateNames} is {@code true}, an attribute name is not a plain ASCII XML Name
     *         (so it needs the DOM fallback validation), and the XML parser cannot be configured
     * @throws IllegalArgumentException if an attribute name is {@code null}, empty, {@code "id"}, namespace-qualified,
     *         or (when {@code validateNames}) not a valid XML attribute name, or if a value is {@code null} or is not a string
     */
    private static void validateAttributes(final ImmutableMap<String, String> attrs, final boolean validateNames) {
        for (final Map.Entry<String, ?> entry : attrs.entrySet()) {
            final String name = entry.getKey();

            N.checkArgNotEmpty(name, "XML attribute name must not be null or empty");

            // saveTo(...) writes the identifier as the "id" attribute, so a second "id" could not be saved: accepting it
            // would make attributes(...) report a value that a save/load round trip silently loses.
            if (ID.equals(name)) {
                throw new IllegalArgumentException("'" + ID + "' is reserved and cannot be supplied as an attribute");
            }

            final Object value = entry.getValue();
            if (value == null) {
                throw new IllegalArgumentException("XML attribute value for '" + name + "' must not be null");
            }

            if (!(value instanceof String)) {
                throw new IllegalArgumentException("XML attribute value for '" + name + "' must be a string");
            }

            N.checkArgument(name.indexOf(':') < 0 && !"xmlns".equals(name), "Namespace-qualified XML attributes are not supported: %s", name);

            if (validateNames) {
                checkXmlAttributeName(name);
            }
        }
    }

    /**
     * Validates {@code name} against the XML Name grammar.
     *
     * @param name the attribute name to validate
     * @throws UncheckedException if {@code name} requires DOM fallback validation and the XML parser cannot be configured
     * @throws IllegalArgumentException if {@code name} is not a valid XML attribute name
     */
    private static void checkXmlAttributeName(final String name) {
        // Lock-free fast path for ordinary ASCII XML 1.0 Names (":" and "xmlns" are already rejected by validateAttributes).
        if (isAsciiXmlAttributeName(name)) {
            return;
        }

        // Delegate full XML Name validation (including non-ASCII Unicode NameStartChar/NameChar ranges and
        // invalid-name rejection) to the DOM implementation used by loadFrom(...). One document is created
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
     * @return {@code true} if the id is non-null, non-empty, and does not exceed {@link #MAX_ID_LENGTH} UTF-16 code units
     */
    private static boolean isValidLookupId(final String id) {
        return Strings.isNotEmpty(id) && id.length() <= MAX_ID_LENGTH;
    }

    /**
     * Removes the SQL and its attributes associated with the specified identifier.
     * If the id is {@code null}, empty, exceeds {@link #MAX_ID_LENGTH} UTF-16 code units, or is not found, this method does nothing.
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

        if (sqlMap.remove(id) != null) {
            attrsMap.remove(id);

            if (logger.isDebugEnabled()) {
                logger.debug("Removed SQL mapping: id='{}'", id);
            }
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
        final SqlMapper copy = new SqlMapper(sqlMap.size(), attrsMap.size());

        copy.sqlMap.putAll(sqlMap);
        copy.attrsMap.putAll(attrsMap);

        return copy;
    }

    /**
     * Saves all SQL definitions in this mapper to an XML file.
     * The output format matches the expected input format for {@link #loadFrom(String)}.
     * If the file already exists, it will be overwritten.
     *
     * <p>Each SQL identifier is written as the {@code id} attribute of its {@code <sql>} element,
     * together with the attributes returned by {@link #attributes(String)}.</p>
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
     * mapper.add("findUser", "select * from users where id = ?", Map.of("fetchSize", "100"));
     * mapper.add("updateUser", "update users set name = ? where id = ?");
     * mapper.saveTo(new File("sql/queries.xml"));
     * }</pre>
     *
     * @param file the file to write to (will be created if it doesn't exist; parent directories will be created if needed)
     * @throws IllegalArgumentException if {@code file} is {@code null}
     * @throws IllegalStateException if a stored identifier, SQL body, or emitted attribute value contains an
     *         unpaired surrogate or an XML 1.0-invalid character; checked before creating directories or opening the file
     * @throws SecurityException if creating parent directories or opening {@code file} for writing is denied
     * @throws UncheckedIOException if creating, opening, writing, flushing, or closing the file fails
     */
    public void saveTo(final File file) {
        N.checkArgNotNull(file, cs.file);
        final XmlDefinition[] definitions = snapshotForSave();

        final File parent = file.getParentFile();

        // mkdirs-then-isDirectory is the race-free idiom: mkdirs() returns false when another thread or
        // process created the directory between any exists() check and the call.
        if (parent != null && !(parent.mkdirs() || parent.isDirectory())) {
            throw new UncheckedIOException(new IOException("Failed to create parent directories for file: " + file.getAbsolutePath()));
        }

        try (OutputStream os = new FileOutputStream(file)) {
            saveValidatedTo(os, definitions);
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
     * @param filePath the target file path
     * @throws IllegalArgumentException if {@code filePath} is null, empty or consists only of whitespace,
     *         Unicode space characters or ASCII control characters (including DEL)
     * @throws IllegalStateException if a stored identifier, SQL body, or emitted attribute value contains an
     *         unpaired surrogate or an XML 1.0-invalid character; checked before creating directories or opening the file
     * @throws SecurityException if creating parent directories or opening {@code filePath} for writing is denied
     * @throws UncheckedIOException if creating, opening, writing, flushing, or closing the file fails
     */
    public void saveTo(final String filePath) {
        if (QueryUtil.isBlankOrControlOrSpaceOnly(filePath)) {
            throw new IllegalArgumentException("'" + cs.filePath + "' cannot be null or empty or blank");
        }
        saveTo(new File(filePath));
    }

    /**
     * Writes all SQL definitions in this mapper to the supplied output stream as XML.
     * The output format matches the expected input format for {@link #loadFrom(InputStream)}.
     * The stream is flushed but <i>not</i> closed by this method; the caller retains ownership
     * and is responsible for closing it.
     *
     * <p>Each SQL identifier is written as the {@code id} attribute of its {@code <sql>} element,
     * together with the attributes returned by {@link #attributes(String)}.</p>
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
     * @throws UncheckedException if the destination fails with a runtime exception while serializing the XML
     * @throws UncheckedIOException if an I/O error occurs while writing to or flushing the stream
     */
    public void saveTo(final OutputStream outputStream) {
        N.checkArgNotNull(outputStream, cs.outputStream);
        saveValidatedTo(outputStream, snapshotForSave());
    }

    /** Writes the fixed, namespace-free mapper format without constructing a DOM for the entire document. */
    private static void saveValidatedTo(final OutputStream outputStream, final XmlDefinition[] definitions) {
        // Flush but do not close the writer, as the caller owns the underlying stream.
        final Writer writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8));

        try {
            writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>");
            writer.write(definitions.length == 0 ? "<sqlMapper/>" : "<sqlMapper>");

            for (final XmlDefinition definition : definitions) {
                writer.write("<sql");
                final Map<String, String> attributes = definition.attributes();

                if (attributes == null) {
                    writeAttribute(writer, ID, definition.id());
                } else if (attributes.size() == 1) {
                    final Map.Entry<String, String> entry = attributes.entrySet().iterator().next();
                    if (entry.getKey().compareTo(ID) < 0) {
                        writeAttribute(writer, entry.getKey(), entry.getValue());
                        writeAttribute(writer, ID, definition.id());
                    } else {
                        writeAttribute(writer, ID, definition.id());
                        writeAttribute(writer, entry.getKey(), entry.getValue());
                    }
                } else {
                    // Keep the output deterministic, including the position of id among the other attributes.
                    final String[] names = attributes.keySet().toArray(new String[attributes.size() + 1]);
                    names[names.length - 1] = ID;
                    Arrays.sort(names);

                    for (final String name : names) {
                        writeAttribute(writer, name, ID.equals(name) ? definition.id() : attributes.get(name));
                    }
                }

                writer.write('>');
                writeEscaped(writer, definition.sql(), false);
                writer.write("</sql>");
            }

            if (definitions.length > 0) {
                writer.write("</sqlMapper>");
            }

            writer.flush();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final UncheckedException e) {
            throw e; // Preserve an already wrapped I/O failure and its original message.
        } catch (final RuntimeException e) {
            throw new UncheckedException("Failed to write SQL mapper XML", e);
        }
    }

    private static void writeAttribute(final Writer writer, final String name, final String value) throws IOException {
        writer.write(' ');
        writer.write(name); // Attribute names are XML Names validated at registration.
        writer.write("=\"");
        writeEscaped(writer, value, true);
        writer.write('"');
    }

    private static void writeEscaped(final Writer writer, final String value, final boolean attribute) throws IOException {
        // XML normalizes literal CR in text and all literal tabs and line breaks in attributes on input.
        // Character references preserve those values. Escaping '>' also keeps "]]>" legal in SQL text.
        int start = 0;

        for (int i = 0; i < value.length(); i++) {
            final String entity = switch (value.charAt(i)) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> attribute ? "&quot;" : null;
                case '\r' -> "&#13;";
                case '\n' -> attribute ? "&#10;" : null;
                case '\t' -> attribute ? "&#9;" : null;
                default -> null;
            };

            if (entity != null) {
                if (i > start) {
                    writer.write(value, start, i - start);
                }
                writer.write(entity);
                start = i + 1;
            }
        }

        if (start < value.length()) {
            writer.write(value, start, value.length() - start);
        }
    }

    private record XmlDefinition(String id, String sql, ImmutableMap<String, String> attributes) {
    }

    /**
     * Captures the exact strings checked before any file or stream operation. A custom File or OutputStream
     * can call back into this mapper while saving, so iterating the live maps again could emit unchecked values.
     */
    private XmlDefinition[] snapshotForSave() {
        final XmlDefinition[] definitions = new XmlDefinition[sqlMap.size()];
        int index = 0;

        for (final Map.Entry<String, ParsedSql> entry : sqlMap.entrySet()) {
            final String id = entry.getKey();
            final String sql = entry.getValue().originalSql();
            final ImmutableMap<String, String> attrs = attrsMap.get(id);
            final String error = describeInvalidXmlDefinition(id, sql, attrs);
            if (error != null) {
                throw new IllegalStateException(error);
            }

            definitions[index++] = new XmlDefinition(id, sql, attrs);
        }

        return definitions;
    }

    /**
     * Apply the same XML 1.0 character checks before writing and when reading another XML version.
     * XML 1.1 can represent characters that cannot be saved again in the mapper's output format.
     */
    private static String describeInvalidXmlDefinition(final String id, final String body, final Map<String, String> attrs) {
        String error = describeInvalidXmlCharacter(id, null, null);

        if (error == null && body != null) {
            error = describeInvalidXmlCharacter(body, id, null);
        }

        if (error == null && attrs != null) {
            for (final Map.Entry<String, String> attribute : attrs.entrySet()) {
                error = describeInvalidXmlCharacter(attribute.getValue(), id, attribute.getKey());

                if (error != null) {
                    break;
                }
            }
        }

        return error;
    }

    /**
     * Describes the first character of {@code value} that the XML 1.0 {@code Char} production excludes (including an
     * unpaired surrogate). The description is built lazily, only when such a character is found.
     *
     * @param value the non-null value to inspect
     * @param sqlId the owning SQL identifier, or {@code null} when checking the identifier itself
     * @param attrName the attribute name, or {@code null} when checking the identifier or SQL body
     * @return a description of the first invalid character, or {@code null} if {@code value} is valid XML 1.0 text
     */
    private static String describeInvalidXmlCharacter(final String value, final String sqlId, final String attrName) {
        for (int index = 0; index < value.length();) {
            final int codePoint = value.codePointAt(index);

            if (!(codePoint == '\t' || codePoint == '\n' || codePoint == '\r' || codePoint >= 0x20 && codePoint <= 0xD7FF
                    || codePoint >= 0xE000 && codePoint <= 0xFFFD || codePoint >= 0x10000)) {
                final String description = attrName != null ? "Attribute '" + attrName + "' for '" + sqlId + "'"
                        : sqlId != null ? "SQL body for '" + sqlId + "'" : "SQL identifier";
                return description + " contains an invalid XML 1.0 character at index " + index + ": U+"
                        + Integer.toHexString(codePoint).toUpperCase(Locale.ROOT);
            }

            index += Character.charCount(codePoint);
        }

        return null;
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
        return 31 * (31 + sqlMap.hashCode()) + attrsMap.hashCode();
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
        return this == obj || (obj instanceof final SqlMapper other && sqlMap.equals(other.sqlMap) && attrsMap.equals(other.attrsMap));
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
