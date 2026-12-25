package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableSet;

public class SqlMapperTest extends TestBase {

    @TempDir
    File tempDir;

    @Nested
    class ConstantsAndConstruction {

        @Test
        void testConstants() {
            // Test all public constants
            assertEquals("sqlMapper", SqlMapper.SQL_MAPPER);
            assertEquals("sql", SqlMapper.SQL);
            assertEquals("id", SqlMapper.ID);
            assertEquals("batchSize", SqlMapper.BATCH_SIZE);
            assertEquals("fetchSize", SqlMapper.FETCH_SIZE);
            assertEquals("resultSetType", SqlMapper.RESULT_SET_TYPE);
            assertEquals("timeout", SqlMapper.TIMEOUT);
            assertEquals(128, SqlMapper.MAX_ID_LENGTH);
        }

        @Test
        void testMaxIdLength() {
            SqlMapper mapper = new SqlMapper();
            String maxLengthId = "a".repeat(SqlMapper.MAX_ID_LENGTH);
            mapper.add(maxLengthId, ParsedSql.parse("SELECT * FROM users"));

            assertNotNull(mapper.get(maxLengthId));
        }

        @Test
        void testResultSetTypeMap() {
            assertNotNull(SqlMapper.RESULT_SET_TYPE_MAP);
            assertTrue(SqlMapper.RESULT_SET_TYPE_MAP.containsKey("FORWARD_ONLY"));
            assertTrue(SqlMapper.RESULT_SET_TYPE_MAP.containsKey("SCROLL_INSENSITIVE"));
            assertTrue(SqlMapper.RESULT_SET_TYPE_MAP.containsKey("SCROLL_SENSITIVE"));
        }

        @Test
        void testResultSetTypeMapValues() {
            assertEquals(java.sql.ResultSet.TYPE_FORWARD_ONLY, SqlMapper.RESULT_SET_TYPE_MAP.get("FORWARD_ONLY").intValue());
            assertEquals(java.sql.ResultSet.TYPE_SCROLL_INSENSITIVE, SqlMapper.RESULT_SET_TYPE_MAP.get("SCROLL_INSENSITIVE").intValue());
            assertEquals(java.sql.ResultSet.TYPE_SCROLL_SENSITIVE, SqlMapper.RESULT_SET_TYPE_MAP.get("SCROLL_SENSITIVE").intValue());
        }

        @Test
        void testEmptyConstructor() {
            SqlMapper mapper = new SqlMapper();
            assertNotNull(mapper);
            assertTrue(mapper.isEmpty());
            assertTrue(mapper.ids().isEmpty());
        }
    }

    @Nested
    class Loading {

        @Test
        void testFromFile() throws IOException {
            // Create test XML file
            File xmlFile = new File(tempDir, "test-sql-mapper.xml");
            try (FileWriter writer = new FileWriter(xmlFile)) {
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
                writer.write("<sqlMapper>\n");
                writer.write("  <sql id=\"findById\">SELECT * FROM users WHERE id = ?</sql>\n");
                writer.write("  <sql id=\"updateName\" batchSize=\"100\" fetchSize=\"50\" timeout=\"30\">UPDATE users SET name = ? WHERE id = ?</sql>\n");
                writer.write("  <sql id=\"deleteById\">DELETE FROM users WHERE id = ?</sql>\n");
                writer.write("</sqlMapper>\n");
            }

            // Test loading from file
            SqlMapper mapper = SqlMapper.loadFrom(xmlFile.getAbsolutePath());
            assertNotNull(mapper);
            assertFalse(mapper.isEmpty());

            // Verify loaded SQLs
            assertEquals(3, mapper.ids().size());
            assertTrue(mapper.ids().contains("findById"));
            assertTrue(mapper.ids().contains("updateName"));
            assertTrue(mapper.ids().contains("deleteById"));

            // Check SQL content
            ParsedSql findById = mapper.get("findById");
            assertNotNull(findById);
            assertEquals("SELECT * FROM users WHERE id = ?", findById.originalSql());

            // Check attributes
            ImmutableMap<String, String> attrs = mapper.attributes("updateName");
            assertNotNull(attrs);
            assertEquals("100", attrs.get("batchSize"));
            assertEquals("50", attrs.get("fetchSize"));
            assertEquals("30", attrs.get("timeout"));
        }

        @Test
        void testFromFileMultiple() throws IOException {
            // Create first XML file
            File xmlFile1 = new File(tempDir, "users.xml");
            try (FileWriter writer = new FileWriter(xmlFile1)) {
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
                writer.write("<sqlMapper>\n");
                writer.write("  <sql id=\"findUser\">SELECT * FROM users WHERE id = ?</sql>\n");
                writer.write("</sqlMapper>\n");
            }

            // Create second XML file
            File xmlFile2 = new File(tempDir, "orders.xml");
            try (FileWriter writer = new FileWriter(xmlFile2)) {
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
                writer.write("<sqlMapper>\n");
                writer.write("  <sql id=\"findOrder\">SELECT * FROM orders WHERE id = ?</sql>\n");
                writer.write("</sqlMapper>\n");
            }

            // Test loading multiple files with comma separator
            String paths = xmlFile1.getAbsolutePath() + "," + xmlFile2.getAbsolutePath();
            SqlMapper mapper = SqlMapper.loadFrom(paths);

            assertEquals(2, mapper.ids().size());
            assertNotNull(mapper.get("findUser"));
            assertNotNull(mapper.get("findOrder"));

            // Test loading multiple files with semicolon separator
            paths = xmlFile1.getAbsolutePath() + ";" + xmlFile2.getAbsolutePath();
            mapper = SqlMapper.loadFrom(paths);

            assertEquals(2, mapper.ids().size());
            assertNotNull(mapper.get("findUser"));
            assertNotNull(mapper.get("findOrder"));
        }

        @Test
        void testFromFileNoSqlMapperElement() throws IOException {
            File xmlFile = new File(tempDir, "invalid.xml");
            try (FileWriter writer = new FileWriter(xmlFile)) {
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
                writer.write("<root></root>\n");
            }

            assertThrows(RuntimeException.class, () -> SqlMapper.loadFrom(xmlFile.getAbsolutePath()));
        }

        @Test
        void testLoad_EmptySegmentsAfterSplit() {
            assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(" , ; , "));
        }

        @Test
        void testLoad_MissingFileWrapsIOException() {
            File directoryPath = tempDir;

            assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(directoryPath.getAbsolutePath()));
        }

        @Test
        void testLoadMissingFilePathThrowsPointedIae() {
            // Regression (2026-07-03): a path that resolves to no file used to surface as a bare NPE
            // from PropertiesUtil.formatPath(null) instead of the documented IllegalArgumentException.
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom("no/such/sql-mapper-file-xyz.xml"));
            assertTrue(e.getMessage().contains("no/such/sql-mapper-file-xyz.xml"));
        }

        // A blank path used to reach PropertiesUtil.findFile (a recursive directory walk) before failing
        // with "No file found"; it is now rejected up front, and a bad array element is reported by its index.
        @Test
        void testBlankOrNullPathElementsAreRejectedUpFront() throws IOException {
            File f1 = new File(tempDir, "valid-for-path-checks.xml");
            try (FileWriter w = new FileWriter(f1)) {
                w.write("<sqlMapper><sql id=\"q\">SELECT 1</sql></sqlMapper>");
            }

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom("   ", new String[0]));
            assertTrue(e.getMessage().contains("firstFilePath"), e.getMessage());

            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(f1.getAbsolutePath(), f1.getAbsolutePath(), " \t"));
            assertEquals("additionalFilePaths[1] must not be null, empty, or blank", e.getMessage());
            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(f1.getAbsolutePath(), (String) null));
            assertEquals("additionalFilePaths[0] must not be null, empty, or blank", e.getMessage());

            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(f1, f1, null));
            assertEquals("files[2] must not be null", e.getMessage());

            assertEquals(1, SqlMapper.loadFrom(f1.getAbsolutePath(), new String[0]).size());
        }

        @Test
        void testLoadFromVarargs_DirectoryPathThrowsIae() {
            // A path that resolves to a directory is not a loadable file; the varargs overload must
            // reject it with IllegalArgumentException just like loadFrom(String) does.
            File directoryPath = tempDir;

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(directoryPath.getAbsolutePath(), new String[0]));
            assertTrue(e.getMessage().contains(directoryPath.getAbsolutePath()));
        }

        @Test
        void testLoadFromSingleFile() throws IOException {
            File f1 = new File(tempDir, "single.xml");
            try (FileWriter w = new FileWriter(f1)) {
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sqlMapper>\n  <sql id=\"findUser\" fetchSize=\"10\">SELECT * FROM users</sql>\n</sqlMapper>\n");
            }

            SqlMapper mapper = SqlMapper.loadFrom(f1);
            assertEquals(1, mapper.size());
            assertEquals("10", mapper.attributes("findUser").get("fetchSize"));
        }

        @Test
        void testLoadFromFiles() throws IOException {
            File f1 = new File(tempDir, "users.xml");
            try (FileWriter w = new FileWriter(f1)) {
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sqlMapper>\n  <sql id=\"findUser\">SELECT * FROM users</sql>\n</sqlMapper>\n");
            }
            File f2 = new File(tempDir, "orders.xml");
            try (FileWriter w = new FileWriter(f2)) {
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sqlMapper>\n  <sql id=\"findOrder\">SELECT * FROM orders</sql>\n</sqlMapper>\n");
            }

            SqlMapper mapper = SqlMapper.loadFrom(f1, f2);
            assertEquals(2, mapper.size());
            assertTrue(mapper.containsId("findUser"));
            assertTrue(mapper.containsId("findOrder"));
        }

        @Test
        void testLoadFromFiles_duplicateIdAcrossFilesThrows() throws IOException {
            File f1 = new File(tempDir, "a.xml");
            try (FileWriter w = new FileWriter(f1)) {
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sqlMapper>\n  <sql id=\"dup\">SELECT 1</sql>\n</sqlMapper>\n");
            }
            File f2 = new File(tempDir, "b.xml");
            try (FileWriter w = new FileWriter(f2)) {
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sqlMapper>\n  <sql id=\"dup\">SELECT 2</sql>\n</sqlMapper>\n");
            }
            assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(f1, f2));
        }

        @Test
        void testLoadFromFiles_emptyArrayThrows() {
            assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new File[0]));
        }

        @Test
        void testLoadFromFiles_nullElementThrows() throws IOException {
            File f1 = new File(tempDir, "users2.xml");
            try (FileWriter w = new FileWriter(f1)) {
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sqlMapper>\n  <sql id=\"findUser\">SELECT 1</sql>\n</sqlMapper>\n");
            }
            assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(f1, (File) null));
        }

        @Test
        void testLoadUsesValidatedFilesEvenWhenReadingAnEarlierFileChangesTheArray() throws IOException {
            final File[] files = new File[2];
            final File first = new File(tempDir, "first.xml");
            final File second = new File(tempDir, "second.xml");
            java.nio.file.Files.writeString(first.toPath(), "<sqlMapper><sql id=\"one\">SELECT 1</sql></sqlMapper>");
            java.nio.file.Files.writeString(second.toPath(), "<sqlMapper><sql id=\"two\">SELECT 2</sql></sqlMapper>");
            files[0] = new File(first.getPath()) {
                @Override
                public String getPath() {
                    files[1] = null;
                    return super.getPath();
                }
            };
            files[1] = second;

            final SqlMapper mapper = SqlMapper.loadFrom(files);
            assertNull(files[1]);
            assertEquals(Set.of("one", "two"), mapper.ids());
        }

        @Test
        void testFileOpenFailureRetainsPathAndIOException() throws Exception {
            final File missing = new File(tempDir, "missing.xml");
            final var load = SqlMapper.class.getDeclaredMethod("loadFile", SqlMapper.class, File.class, javax.xml.parsers.DocumentBuilder[].class);
            load.setAccessible(true);
            final var invocation = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> load.invoke(null, new SqlMapper(), missing, new javax.xml.parsers.DocumentBuilder[1]));
            final Throwable failure = invocation.getCause();
            assertTrue(failure instanceof com.landawn.abacus.exception.UncheckedIOException);
            assertTrue(failure.getCause() instanceof java.io.FileNotFoundException);
            assertTrue(failure.getMessage().contains(missing.getAbsolutePath()));
        }

        @Test
        void testLoadFromInputStream() {
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><sqlMapper><sql id=\"findUser\" timeout=\"5\">SELECT * FROM users</sql></sqlMapper>";
            InputStream is = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));

            SqlMapper mapper = SqlMapper.loadFrom(is);
            assertEquals(1, mapper.size());
            assertEquals("SELECT * FROM users", mapper.get("findUser").originalSql());
            assertEquals("5", mapper.attributes("findUser").get("timeout"));
        }

        @Test
        void testLoadFromInputStream_callerCanCloseInTryWithResources() throws IOException {
            // The caller opens the stream and closes it via try-with-resources; loadFrom() must not
            // throw or interfere with that (the underlying parser may consume/close the stream).
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><sqlMapper><sql id=\"q\">SELECT 1</sql></sqlMapper>";
            try (InputStream is = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))) {
                SqlMapper mapper = SqlMapper.loadFrom(is);
                assertEquals(1, mapper.size());
                assertEquals("SELECT 1", mapper.get("q").originalSql());
            }
        }

        @Test
        void testLoadFromInputStream_nullThrows() {
            assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom((InputStream) null));
        }

        @ParameterizedTest
        @ValueSource(strings = { "<?xml version=\"1.0\" encoding=\"UTF-8\"?><root><sqlMapper><sql id=\"q\">SELECT 1</sql></sqlMapper></root>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><root></root>" })
        void testLoadRequiresSqlMapperAsDocumentRoot(final String xml) {
            final InputStream input = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
            assertThrows(com.landawn.abacus.exception.ParsingException.class, () -> SqlMapper.loadFrom(input));
        }

        @Test
        void testLoadFromInputStream_malformedXmlIsReportedInTheExceptionNotOnStderr() {
            final String xml = "<sqlMapper><sql id=\"a\">select 1</sqlMapper>";
            final java.io.PrintStream originalErr = System.err;
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            com.landawn.abacus.exception.ParsingException e;

            System.setErr(new java.io.PrintStream(err, true, StandardCharsets.UTF_8));
            try {
                e = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                        () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
            } finally {
                System.setErr(originalErr);
            }

            assertFalse(err.toString(StandardCharsets.UTF_8).contains("[Fatal Error]"), err.toString(StandardCharsets.UTF_8));
            assertTrue(e.getMessage().startsWith("Failed to parse SQL mapper XML from: input stream: line 1, column "), e.getMessage());
        }

        @Test
        void testLoadKeepsCallerOwnedInputOpenEvenOnMalformedXml() throws IOException {
            for (final String xml : Arrays.asList("<sqlMapper/>", "<sqlMapper>")) {
                final boolean[] closed = { false };
                try (InputStream input = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)) {
                    @Override
                    public void close() throws IOException {
                        closed[0] = true;
                        super.close();
                    }
                }) {
                    if (xml.endsWith("/>")) {
                        assertTrue(SqlMapper.loadFrom(input).isEmpty());
                    } else {
                        assertThrows(com.landawn.abacus.exception.ParsingException.class, () -> SqlMapper.loadFrom(input));
                    }
                    assertFalse(closed[0]);
                }
                assertTrue(closed[0]);
            }
        }

        @Test
        void testLoadFromInputStreamPreservesReadFailureCause() {
            final IOException failure = new IOException("source disconnected");
            final InputStream input = new InputStream() {
                @Override
                public int read() throws IOException {
                    throw failure;
                }
            };
            final var error = assertThrows(com.landawn.abacus.exception.UncheckedIOException.class, () -> SqlMapper.loadFrom(input));
            assertSame(failure, error.getCause());
            assertTrue(error.getMessage().contains("input stream"));
        }

        @Test
        void testLoad_MalformedXmlWrapsParsingException() throws IOException {
            File malformed = new File(tempDir, "malformed-sql-mapper.xml");

            try (FileWriter writer = new FileWriter(malformed)) {
                writer.write("<sqlMapper><sql id=\"findUser\">SELECT 1</sqlMapper>");
            }

            assertThrows(com.landawn.abacus.exception.ParsingException.class, () -> SqlMapper.loadFrom(malformed.getAbsolutePath()));
        }

        @Test
        void testLoad_DoctypeRejectedEvenWhenCachedParserAcceptsIt() throws Exception {
            // The normal parser rejects this before returning a DOM. Exercise the independent document check
            // with a parser that accepts an empty internal declaration.
            final DocumentBuilder parser = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder();
            final var load = SqlMapper.class.getDeclaredMethod("loadStream", SqlMapper.class, InputStream.class, String.class, DocumentBuilder[].class);
            load.setAccessible(true);
            final byte[] xml = "<!DOCTYPE sqlMapper><sqlMapper/>".getBytes(StandardCharsets.UTF_8);
            final SqlMapper mapper = new SqlMapper();
            final var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> load.invoke(null, mapper, new ByteArrayInputStream(xml), "cached.xml", new DocumentBuilder[] { parser }));
            assertTrue(failure.getCause() instanceof ParsingException);
            assertEquals("DOCTYPE declaration is not allowed in: cached.xml", failure.getCause().getMessage());
            assertTrue(mapper.isEmpty());
        }

        @Test
        void testLoadSingleAttributeBeforeOrAfterId() {
            final String xml = "<sqlMapper><sql batchSize=\"20\" id=\"a\">SELECT 1</sql><sql id=\"b\" timeout=\"5\">SELECT 2</sql></sqlMapper>";
            final SqlMapper mapper = SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            assertEquals(Map.of("batchSize", "20"), mapper.attributes("a"));
            assertEquals(Map.of("timeout", "5"), mapper.attributes("b"));
            assertNull(mapper.attributes("a").get(null));
            assertThrows(UnsupportedOperationException.class, () -> mapper.attributes("b").put("timeout", "10"));
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            mapper.saveTo(output);
            assertEquals(mapper, SqlMapper.loadFrom(new ByteArrayInputStream(output.toByteArray())));

            final String missingId = "<sqlMapper><sql batchSize=\"20\" timeout=\"5\">SELECT 1</sql></sqlMapper>";
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(missingId.getBytes(StandardCharsets.UTF_8))));
            assertTrue(error.getMessage().startsWith("Invalid <sql> definition #1 in input stream"));
        }

        @Test
        void testLoadFromInterleavedLayoutAndSqlNodesRetainsDefinitionOrder() {
            final String xml = "<sqlMapper>\n<!-- first --><sql id=\"z\">SELECT 1</sql>\n"
                    + "<?pi note?><sql id=\"a\" timeout=\"10\"><![CDATA[SELECT 2]]></sql><![CDATA[ \t ]]>"
                    + "<sql id=\"b\">SELECT 3</sql><!-- end --></sqlMapper>";
            final SqlMapper mapper = SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            assertEquals(Arrays.asList("z", "a", "b"), new ArrayList<>(mapper.ids()));
            assertEquals("SELECT 2", mapper.get("a").originalSql());
            assertEquals("10", mapper.attributes("a").get("timeout"));
        }

        // XML 1.1 Names are wider than what saveTo (an XML 1.0 serializer) can write, so a 1.1-only name is rejected at load
        // time instead of breaking saveTo later.
        @Test
        void testXml11DocumentAttributeNamesAreStillValidatedOnLoad() {
            for (String name : Arrays.asList("a\u2070", "\u2C00x", "\uD840\uDC00x")) {
                String xml11 = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"q\" " + name + "=\"1\">select 1</sql></sqlMapper>";
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml11.getBytes(StandardCharsets.UTF_8))));
                assertEquals("Invalid <sql> definition 'q' in input stream: Invalid XML attribute name: " + name, e.getMessage());

                e = assertThrows(IllegalArgumentException.class, () -> new SqlMapper().add("q", "select 1", Map.of(name, "1")));
                assertEquals("Invalid XML attribute name: " + name, e.getMessage());
            }

            // XML 1.1 and XML 1.0 documents with ordinary names still load and round-trip through saveTo.
            for (String version : Arrays.asList("1.1", "1.0")) {
                String xml = "<?xml version=\"" + version + "\"?><sqlMapper><sql id=\"q\" fetchSize=\"1\">select 1</sql></sqlMapper>";
                SqlMapper loaded = SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
                assertEquals("1", loaded.attributes("q").get(SqlMapper.FETCH_SIZE), version);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                loaded.saveTo(out);
                SqlMapper reloaded = SqlMapper.loadFrom(new ByteArrayInputStream(out.toByteArray()));
                assertEquals(loaded, reloaded, version);
                assertEquals(loaded.attributes("q"), reloaded.attributes("q"), version);
            }
        }

        // A non-1.0 document can carry characters XML 1.0 cannot represent (XML 1.1 allows &#1;); they used to load
        // and only a later saveTo failed with an IllegalStateException. The id, the body and every attribute value are
        // now checked on load, and the failure is reported like any other invalid definition.
        @Test
        void testXml11CharactersThatXml10CannotRepresentAreRejectedOnLoad() {
            String both = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"q\" t=\"&#1;\">select '&#2;'</sql></sqlMapper>";
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(both.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Invalid <sql> definition 'q' in input stream: SQL body for 'q' contains an invalid XML 1.0 character at index 8: U+2",
                    e.getMessage());

            String attr = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"q\" t=\"a&#1;\">select 1</sql></sqlMapper>";
            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new ByteArrayInputStream(attr.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Invalid <sql> definition 'q' in input stream: Attribute 't' for 'q' contains an invalid XML 1.0 character at index 1: U+1",
                    e.getMessage());

            String id = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"q&#1;\">select 1</sql></sqlMapper>";
            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new ByteArrayInputStream(id.getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.getMessage().endsWith("SQL identifier contains an invalid XML 1.0 character at index 1: U+1"), e.getMessage());

            // Characters that XML 1.0 can represent still load from an XML 1.1 document and round-trip through saveTo.
            String valid = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"q\" t=\"a&#xE9;b\">select '&#x7F;'</sql></sqlMapper>";
            SqlMapper loaded = SqlMapper.loadFrom(new ByteArrayInputStream(valid.getBytes(StandardCharsets.UTF_8)));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            loaded.saveTo(out);
            assertEquals(loaded, SqlMapper.loadFrom(new ByteArrayInputStream(out.toByteArray())));
        }

        // Non-blank text or CDATA directly under <sqlMapper> (most likely a misplaced SQL body) used to be dropped
        // silently; it is now rejected like an unexpected child element. Whitespace, comments and PIs are still layout.
        @Test
        void testTextDirectlyUnderRootIsRejected() {
            for (String xml : Arrays.asList("<sqlMapper>garbage<sql id=\"q\">select 1</sql></sqlMapper>",
                    "<sqlMapper><sql id=\"q\">select 1</sql>select 2</sqlMapper>", "<sqlMapper><![CDATA[select 2]]><sql id=\"q\">select 1</sql></sqlMapper>")) {
                com.landawn.abacus.exception.ParsingException e = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                        () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))), xml);
                assertEquals("Unexpected text under '<sqlMapper>' in: input stream", e.getMessage());
            }

            String layout = "<?xml version=\"1.0\"?>\n<sqlMapper>\n\t<!-- queries -->\n\t<?pi data?>\n\t<sql id=\"q\">select 1</sql>\r\n  <![CDATA[ \n ]]>\n</sqlMapper>\n";
            SqlMapper loaded = SqlMapper.loadFrom(new ByteArrayInputStream(layout.getBytes(StandardCharsets.UTF_8)));
            assertEquals(1, loaded.size());
            assertEquals("select 1", loaded.get("q").originalSql());
        }

        @Test
        void testRootAttributesNonXmlWhitespaceDoctypeAndMultiFileBuilderReuse() throws IOException {
            // Root <sqlMapper> attributes (including empty xmlns or arbitrary attributes) are rejected.
            for (final String xml : java.util.List.of("<sqlMapper timeout=\"30\"><sql id=\"q\">SELECT 1</sql></sqlMapper>",
                    "<sqlMapper xmlns=\"\"><sql id=\"q\">SELECT 1</sql></sqlMapper>")) {
                assertThrows(com.landawn.abacus.exception.ParsingException.class,
                        () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))), xml);
            }

            // Non-XML whitespace directly under <sqlMapper> is rejected (XML 1.0 whitespace is only SP, TAB, LF, CR).
            for (final String nonXmlWs : java.util.List.of("\u3000", "\u2028", "\u00A0")) {
                final String xml = "<sqlMapper>" + nonXmlWs + "<sql id=\"q\">SELECT 1</sql></sqlMapper>";
                assertThrows(com.landawn.abacus.exception.ParsingException.class,
                        () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))), nonXmlWs);
            }

            // DOCTYPE / XXE declarations are rejected.
            final String doctypeXml = "<!DOCTYPE sqlMapper [<!ENTITY xxe \"boom\">]><sqlMapper><sql id=\"q\">SELECT 1</sql></sqlMapper>";
            assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(doctypeXml.getBytes(StandardCharsets.UTF_8))));

            // Multi-file loadFrom reuses a DocumentBuilder cleanly and preserves single-attribute save/copy/hashCode fidelity.
            final SqlMapper m1 = new SqlMapper();
            m1.add("q1", "SELECT 1", java.util.Map.of("timeout", "5"));
            final File f1 = new File(tempDir, "reuse-1.xml");
            m1.saveTo(f1.getAbsolutePath());

            final SqlMapper m2 = new SqlMapper();
            m2.add("q2", "SELECT 2", java.util.Map.of("batchSize", "100", "timeout", "10"));
            final File f2 = new File(tempDir, "reuse-2.xml");
            m2.saveTo(f2.getAbsolutePath());

            final SqlMapper combined = SqlMapper.loadFrom(f1.getAbsolutePath() + "," + f2.getAbsolutePath());
            assertEquals(2, combined.size());
            assertEquals(java.util.Map.of("timeout", "5"), combined.attributes("q1"));
            assertEquals(java.util.Map.of("batchSize", "100", "timeout", "10"), combined.attributes("q2"));

            final SqlMapper copied = combined.copy();
            assertEquals(combined, copied);
            assertEquals(combined.hashCode(), copied.hashCode());
        }

        // A load error used to name only the source; it now also names the definition, by id or, when the id is
        // missing or empty, by its 1-based position among the <sql> elements.
        @Test
        void testLoadErrorNamesTheOffendingDefinition() {
            final String ambiguous = "<sqlMapper><sql id=\"flags\">SELECT flags # ? FROM t</sql></sqlMapper>";
            final IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(ambiguous.getBytes(StandardCharsets.UTF_8))));
            assertTrue(rejected.getMessage().contains("definition 'flags'"), rejected.getMessage());
            assertTrue(rejected.getMessage().contains("Ambiguous '#' line"), rejected.getMessage());
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.positionalParameterOffsets("SELECT flags # ? FROM t"));

            String blankBody = "<sqlMapper><sql id=\"ok\">select 1</sql><sql id=\"q\">   </sql></sqlMapper>";
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(blankBody.getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.getMessage().startsWith("Invalid <sql> definition 'q' in input stream: "), e.getMessage());

            String missingId = "<sqlMapper><sql id=\"ok\">select 1</sql><!-- c --><sql>select 2</sql></sqlMapper>";
            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new ByteArrayInputStream(missingId.getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.getMessage().startsWith("Invalid <sql> definition #2 in input stream: "), e.getMessage());

            String emptyId = "<sqlMapper><sql id=\"\">select 1</sql></sqlMapper>";
            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new ByteArrayInputStream(emptyId.getBytes(StandardCharsets.UTF_8))));
            assertTrue(e.getMessage().startsWith("Invalid <sql> definition #1 in input stream: "), e.getMessage());
        }

        @Test
        void testLoadFrom_invalidSqlIdNamesOffendingSourceInMessage() throws IOException {
            // A <sql> element with an invalid id must fail with an IAE whose message names the
            // offending source file, so multi-file loadFrom(...) failures are diagnosable.
            File badIdFile = new File(tempDir, "bad-id-mapper.xml");

            try (FileWriter writer = new FileWriter(badIdFile)) {
                writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
                writer.write("<sqlMapper>\n");
                writer.write("  <sql id=\"bad id\">SELECT 1</sql>\n");
                writer.write("</sqlMapper>\n");
            }

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(badIdFile.getAbsolutePath()));
            assertTrue(e.getMessage().contains("bad-id-mapper.xml"), "message should name the offending source file but was: " + e.getMessage());
            assertNotNull(e.getCause());
        }

        @Test
        void testLoadFrom_missingSqlIdNamesOffendingSourceInMessage() {
            // The same source-labeling applies to the stream path ("input stream" label) when the
            // id attribute is missing entirely.
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><sqlMapper><sql>SELECT 1</sql></sqlMapper>";
            InputStream is = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(is));
            assertTrue(e.getMessage().contains("input stream"), "message should name the offending source but was: " + e.getMessage());
        }

        @Test
        void testXmlProblemDescriptionNeverEndsInNull() throws Exception {
            final java.lang.reflect.Method describe = SqlMapper.class.getDeclaredMethod("describe", org.xml.sax.SAXException.class);
            describe.setAccessible(true);

            assertEquals("org.xml.sax.SAXException", describe.invoke(null, new org.xml.sax.SAXException()));
            assertEquals("bad root", describe.invoke(null, new org.xml.sax.SAXException("bad root")));
            assertEquals("line 3, column 7: org.xml.sax.SAXParseException", describe.invoke(null, new org.xml.sax.SAXParseException(null, null, null, 3, 7)));
            assertEquals("line 3, column 7: unclosed tag", describe.invoke(null, new org.xml.sax.SAXParseException("unclosed tag", null, null, 3, 7)));
        }

        @Test
        void testRecoverableXmlDiagnosticsRetainTheirSeverityAndLocation() throws Exception {
            final var handlerField = SqlMapper.class.getDeclaredField("LOGGING_ERROR_HANDLER");
            handlerField.setAccessible(true);
            final var handler = (org.xml.sax.ErrorHandler) handlerField.get(null);
            final var warning = new org.xml.sax.SAXParseException("ambiguous namespace", null, "mapper.xml", 2, 3);
            final var error = new org.xml.sax.SAXParseException("invalid attribute", null, "mapper.xml", 4, 5);

            final var records = QueryTestSupport.captureLogs(SqlMapper.class, () -> {
                try {
                    handler.warning(warning);
                    handler.error(error);
                } catch (final org.xml.sax.SAXException e) {
                    throw new AssertionError("Recoverable diagnostics should be logged", e);
                }
            });

            assertEquals(2, records.size());
            assertEquals(java.util.logging.Level.WARNING, records.get(0).getLevel());
            assertEquals(java.util.logging.Level.WARNING, records.get(1).getLevel());
            assertEquals("SQL mapper XML warning: line 2, column 3: ambiguous namespace", records.get(0).getMessage());
            assertEquals("SQL mapper XML error: line 4, column 5: invalid attribute", records.get(1).getMessage());
        }
    }

    @Nested
    class Lookup {

        @Test
        void testIds_isImmutableSnapshot() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT 1"));

            ImmutableSet<String> snapshot = mapper.ids();
            assertEquals(1, snapshot.size());
            assertTrue(snapshot.contains("query1"));
            assertFalse(snapshot.contains(null));

            // Mutating the mapper after taking the snapshot must NOT affect the snapshot.
            mapper.add("query2", ParsedSql.parse("SELECT 2"));
            assertEquals(1, snapshot.size());
            assertFalse(snapshot.contains("query2"));

            // But a freshly requested snapshot reflects the new state.
            assertEquals(2, mapper.ids().size());
        }

        @Test
        void testIds_isUnmodifiable() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT 1"));

            ImmutableSet<String> snapshot = mapper.ids();
            assertThrows(UnsupportedOperationException.class, () -> snapshot.add("query2"));
        }

        @Test
        void testKeySet() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));
            mapper.add("query2", ParsedSql.parse("SELECT * FROM orders"));

            assertEquals(2, mapper.ids().size());
            assertTrue(mapper.ids().contains("query1"));
            assertTrue(mapper.ids().contains("query2"));
        }

        @Test
        void testKeySetEmpty() {
            SqlMapper mapper = new SqlMapper();
            ImmutableSet<String> emptyIds = mapper.ids();
            assertNotNull(emptyIds);
            assertSame(ImmutableSet.empty(), emptyIds);
            assertTrue(emptyIds.isEmpty());

            mapper.add("query1", ParsedSql.parse("SELECT 1"));
            assertTrue(emptyIds.isEmpty());
            assertEquals(1, mapper.ids().size());
        }

        @Test
        void testKeySetOrder() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query3", ParsedSql.parse("SELECT * FROM users"));
            mapper.add("query1", ParsedSql.parse("SELECT * FROM orders"));
            mapper.add("query2", ParsedSql.parse("SELECT * FROM products"));

            // LinkedHashMap preserves insertion order
            assertEquals(Arrays.asList("query3", "query1", "query2"), new ArrayList<>(mapper.ids()));
        }

        @Test
        void testSqlMapper_ids() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findUser", "select * from users where id = ?", null);
            mapper.add("updateUser", "update users set name = ? where id = ?", null);
            Set<String> ids = mapper.ids();
            assertTrue(ids.contains("findUser"));
            assertTrue(ids.contains("updateUser"));
            assertEquals(2, ids.size());
        }

        @Test
        void testGet() {
            SqlMapper mapper = new SqlMapper();
            ParsedSql sql = ParsedSql.parse("SELECT * FROM users WHERE id = ?");
            mapper.add("findById", sql);

            ParsedSql retrieved = mapper.get("findById");
            assertNotNull(retrieved);
            assertEquals(sql.originalSql(), retrieved.originalSql());
        }

        @Test
        void testSqlMapper_getReturnsNull() {
            SqlMapper mapper = new SqlMapper();
            ParsedSql unknown = mapper.get("nonExistentId");
            assertNull(unknown);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "nonExistent")
        void testGetReturnsNullForMissingId(final String id) {
            final SqlMapper mapper = new SqlMapper();
            assertNull(mapper.get(id));
        }

        @Test
        void testGetTooLongId() {
            SqlMapper mapper = new SqlMapper();
            String longId = "a".repeat(SqlMapper.MAX_ID_LENGTH + 1);
            ParsedSql sql = mapper.get(longId);
            assertNull(sql);
        }

        @Test
        void testGetTooLongIdBoundary() {
            SqlMapper mapper = new SqlMapper();
            String exactMaxId = "a".repeat(SqlMapper.MAX_ID_LENGTH);
            mapper.add(exactMaxId, ParsedSql.parse("SELECT * FROM users"));

            assertNotNull(mapper.get(exactMaxId));

            String tooLongId = "a".repeat(SqlMapper.MAX_ID_LENGTH + 1);
            assertNull(mapper.get(tooLongId));
        }

        @Test
        void testContainsId() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findById", ParsedSql.parse("SELECT 1"));

            assertTrue(mapper.containsId("findById"));
            assertFalse(mapper.containsId("nonExistent"));
        }

        @Test
        void testContainsId_invalidIdsReturnFalseWithoutThrowing() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findById", ParsedSql.parse("SELECT 1"));

            assertFalse(mapper.containsId(null));
            assertFalse(mapper.containsId(""));

            String longId = "a".repeat(SqlMapper.MAX_ID_LENGTH + 1);
            assertFalse(mapper.containsId(longId));
        }

        @Test
        void testGetAttrs() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("fetchSize", "50");
            attrs.put("timeout", "30");

            mapper.add("query1", "SELECT * FROM users", attrs);

            ImmutableMap<String, String> retrieved = mapper.attributes("query1");
            assertNotNull(retrieved);
            assertEquals("50", retrieved.get("fetchSize"));
            assertEquals("30", retrieved.get("timeout"));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "nonExistent")
        void testAttributesReturnNullForMissingId(final String id) {
            final SqlMapper mapper = new SqlMapper();
            assertNull(mapper.attributes(id));
        }

        @Test
        void testGetAttrsTooLongId() {
            SqlMapper mapper = new SqlMapper();
            String longId = "a".repeat(SqlMapper.MAX_ID_LENGTH + 1);
            ImmutableMap<String, String> attrs = mapper.attributes(longId);
            assertNull(attrs);
        }
    }

    @Nested
    class AddingMappings {

        @Test
        void testAddParsedSql() {
            SqlMapper mapper = new SqlMapper();
            ParsedSql sql = ParsedSql.parse("SELECT * FROM users");
            mapper.add("findAll", sql);

            ParsedSql retrieved = mapper.get("findAll");
            assertNotNull(retrieved);
            assertEquals(sql.originalSql(), retrieved.originalSql());
        }

        @Test
        void testAddParsedSqlReturn() {
            SqlMapper mapper = new SqlMapper();
            ParsedSql sql1 = ParsedSql.parse("SELECT * FROM users");
            mapper.add("query1", sql1);

            ParsedSql sql2 = ParsedSql.parse("SELECT * FROM orders");
            assertEquals(sql1, mapper.get("query1"));
            assertThrows(IllegalArgumentException.class, () -> mapper.add("query1", sql2));
        }

        @Test
        void testAddParsedSqlWithAttrs() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");

            mapper.add("insertUser", ParsedSql.parse("INSERT INTO users VALUES (?)"), attrs);

            assertNotNull(mapper.get("insertUser"));
            assertEquals("100", mapper.attributes("insertUser").get("batchSize"));
        }

        @Test
        void testAddParsedSqlWithAttrs_validation() {
            SqlMapper mapper = new SqlMapper();
            assertThrows(IllegalArgumentException.class, () -> mapper.add("id", (ParsedSql) null, new HashMap<>()));
            assertThrows(IllegalArgumentException.class, () -> mapper.add(null, ParsedSql.parse("SELECT 1"), new HashMap<>()));

            mapper.add("dup", ParsedSql.parse("SELECT 1"), new HashMap<>());
            assertThrows(IllegalArgumentException.class, () -> mapper.add("dup", ParsedSql.parse("SELECT 2"), new HashMap<>()));
        }

        @Test
        void testAddParsedSqlWithNullAttrs() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT 1"), null);

            ImmutableMap<String, String> attrs = mapper.attributes("query1");
            assertNotNull(attrs);
            assertTrue(attrs.isEmpty());
        }

        @Test
        void testAddSqlString() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");

            mapper.add("insertUser", "INSERT INTO users (name, email) VALUES (?, ?)", attrs);

            ParsedSql sql = mapper.get("insertUser");
            assertNotNull(sql);

            ImmutableMap<String, String> retrievedAttrs = mapper.attributes("insertUser");
            assertNotNull(retrievedAttrs);
            assertEquals("100", retrievedAttrs.get("batchSize"));
        }

        @Test
        void testAddSqlStringNoAttrs() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findAll", "SELECT * FROM users");

            ParsedSql sql = mapper.get("findAll");
            assertNotNull(sql);
            assertEquals("SELECT * FROM users", sql.originalSql());

            ImmutableMap<String, String> attrs = mapper.attributes("findAll");
            assertNotNull(attrs);
            assertTrue(attrs.isEmpty());
        }

        @Test
        void testAddSqlStringNoAttrs_validation() {
            SqlMapper mapper = new SqlMapper();
            assertThrows(IllegalArgumentException.class, () -> mapper.add("id", (String) null));
            assertThrows(IllegalArgumentException.class, () -> mapper.add(null, "SELECT 1"));

            mapper.add("dup", "SELECT 1");
            assertThrows(IllegalArgumentException.class, () -> mapper.add("dup", "SELECT 2"));
        }

        @Test
        void testAddSqlStringWithEmptyAttributes() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", "SELECT * FROM users", new HashMap<>());
            ParsedSql sql = mapper.get("query1");
            assertNotNull(sql);
        }

        @Test
        void testAddStringWithAttrs() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "50");

            // Test normal add
            mapper.add("query1", "SELECT * FROM users", attrs);

            ParsedSql sql = mapper.get("query1");
            assertNotNull(sql);
            assertEquals("SELECT * FROM users", sql.originalSql());

            ImmutableMap<String, String> retrievedAttrs = mapper.attributes("query1");
            assertEquals("50", retrievedAttrs.get("batchSize"));

            // Test duplicate id
            assertThrows(IllegalArgumentException.class, () -> mapper.add("query1", "SELECT * FROM orders", new HashMap<>()));
        }

        @Test
        void testSqlMapper_addAndGet() {
            SqlMapper mapper = new SqlMapper();
            ParsedSql parsedSql = ParsedSql.parse("select * from users where id = ?");
            mapper.add("findUserById", parsedSql);

            ParsedSql retrieved = mapper.get("findUserById");
            assertNotNull(retrieved);
            assertEquals("select * from users where id = ?", retrieved.parameterizedSql());
        }

        @Test
        void testSqlMapper_addWithAttrs() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");
            attrs.put("timeout", "30");
            mapper.add("insertUser", "insert into users (id, name) values (?, ?)", attrs);

            ParsedSql sql = mapper.get("insertUser");
            assertNotNull(sql);

            ImmutableMap<String, String> retrievedAttrs = mapper.attributes("insertUser");
            assertNotNull(retrievedAttrs);
            assertEquals("100", retrievedAttrs.get("batchSize"));
            assertEquals("30", retrievedAttrs.get("timeout"));
        }

        @Test
        void testAddDuplicateId() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findAll", ParsedSql.parse("SELECT * FROM users"));
            assertThrows(IllegalArgumentException.class, () -> {
                mapper.add("findAll", ParsedSql.parse("SELECT * FROM accounts"));
            });
        }

        @Test
        void testAddEmptyAttributes() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();

            mapper.add("query1", "SELECT * FROM users", attrs);

            ImmutableMap<String, String> retrieved = mapper.attributes("query1");
            assertNotNull(retrieved);
            assertTrue(retrieved.isEmpty());
        }

        @Test
        void testMultipleAttributes() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put(SqlMapper.BATCH_SIZE, "200");
            attrs.put(SqlMapper.FETCH_SIZE, "100");
            attrs.put(SqlMapper.TIMEOUT, "60");
            attrs.put(SqlMapper.RESULT_SET_TYPE, "SCROLL_INSENSITIVE");

            mapper.add("complexQuery", "SELECT * FROM large_table", attrs);

            ImmutableMap<String, String> retrieved = mapper.attributes("complexQuery");
            assertEquals("200", retrieved.get(SqlMapper.BATCH_SIZE));
            assertEquals("100", retrieved.get(SqlMapper.FETCH_SIZE));
            assertEquals("60", retrieved.get(SqlMapper.TIMEOUT));
            assertEquals("SCROLL_INSENSITIVE", retrieved.get(SqlMapper.RESULT_SET_TYPE));
        }

        @Test
        void testAttributeSnapshotUsesActualEntriesAndKeepsNullLookup() {
            final SqlMapper mapper = new SqlMapper();
            final Map<String, String> attributes = new LinkedHashMap<>() {
                @Override
                public int size() {
                    return 1;
                }
            };
            attributes.put("timeout", "4");
            mapper.add("one", "SELECT 1", attributes);
            attributes.put("batchSize", "2");
            mapper.add("two", "SELECT 2", attributes);
            attributes.clear();
            assertEquals(Map.of("timeout", "4"), mapper.attributes("one"));
            assertNull(mapper.attributes("one").get(null));
            assertEquals(Map.of("timeout", "4", "batchSize", "2"), mapper.attributes("two"));
        }

        @Test
        void testPublicAddsSnapshotEvenWrappedMaps() {
            final SqlMapper mapper = new SqlMapper();
            final Map<String, String> mutable = new LinkedHashMap<>();
            mutable.put("timeout", "10");
            final ImmutableMap<String, String> view = ImmutableMap.wrap(mutable);
            mapper.add("text", "SELECT 1", view);
            mapper.add("parsed", ParsedSql.parse("SELECT 2"), view);
            mutable.put("timeout", "20");
            mutable.put("id", "reserved");

            assertEquals(Map.of("timeout", "10"), mapper.attributes("text"));
            assertEquals(Map.of("timeout", "10"), mapper.attributes("parsed"));
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            mapper.saveTo(output);
            assertEquals(mapper, SqlMapper.loadFrom(new ByteArrayInputStream(output.toByteArray())));
        }

        @Test
        @SuppressWarnings({ "rawtypes", "unchecked" })
        void testMalformedAttributeEntriesAreRejectedBeforePublication() {
            final SqlMapper mapper = new SqlMapper();
            final Map raw = Map.of(42, "value");
            assertThrows(IllegalArgumentException.class, () -> mapper.add("id", "SELECT 1", raw));
            final Map<String, String> bad = new java.util.AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    return java.util.Collections.singleton(null);
                }
            };
            assertThrows(IllegalArgumentException.class, () -> mapper.add("id", ParsedSql.parse("SELECT 1"), bad));
            assertEquals(0, mapper.size());
        }

        @Test
        void testAttributeSnapshotCannotOverwriteAReentrantRegistration() {
            final SqlMapper mapper = new SqlMapper();
            final Map<String, String> attributes = new java.util.AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    if (!mapper.containsId("q")) {
                        mapper.add("q", "SELECT 1", Map.of("timeout", "10"));
                    }
                    return Set.of(Map.entry("timeout", "20"));
                }
            };

            assertThrows(IllegalArgumentException.class, () -> mapper.add("q", "SELECT 2", attributes));
            assertEquals("SELECT 1", mapper.get("q").originalSql());
            assertEquals(Map.of("timeout", "10"), mapper.attributes("q"));
        }

        @Test
        void testAdd_InvalidAttributesDoNotPartiallyMutateMapper() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("timeout", null);

            assertThrows(IllegalArgumentException.class, () -> mapper.add("queryWithInvalidAttrs", "SELECT 1", attrs));
            assertTrue(mapper.isEmpty());
            assertFalse(mapper.containsId("queryWithInvalidAttrs"));

            attrs.clear();
            attrs.put("", "10");
            assertThrows(IllegalArgumentException.class, () -> mapper.add("queryWithEmptyAttrName", ParsedSql.parse("SELECT 2"), attrs));
            assertTrue(mapper.isEmpty());
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "find all")
        void testAddRejectsInvalidIds(final String id) {
            final SqlMapper mapper = new SqlMapper();
            assertThrows(IllegalArgumentException.class, () -> mapper.add(id, ParsedSql.parse("SELECT * FROM users")));
        }

        @Test
        void testAddTooLongId() {
            SqlMapper mapper = new SqlMapper();
            String longId = "a".repeat(SqlMapper.MAX_ID_LENGTH + 1);
            assertThrows(IllegalArgumentException.class, () -> {
                mapper.add(longId, ParsedSql.parse("SELECT * FROM users"));
            });
        }

        @Test
        void testSupplementaryIdLengthUsesUtf16Units() {
            final SqlMapper mapper = new SqlMapper();
            final String id = "\uD83D\uDE00".repeat(SqlMapper.MAX_ID_LENGTH / 2);
            mapper.add(id, "SELECT 1");
            assertTrue(mapper.containsId(id));
            assertThrows(IllegalArgumentException.class, () -> mapper.add(id + "a", "SELECT 2"));
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            mapper.saveTo(output);
            assertEquals(mapper, SqlMapper.loadFrom(new ByteArrayInputStream(output.toByteArray())));
        }

        @Test
        void testUnicodeWhitespaceInIdRejectedConsistently() {
            final SqlMapper mapper = new SqlMapper();
            for (final char space : new char[] { '\u0085', '\u00A0', '\u2007', '\u202F' }) {
                final String id = "find" + space + "all";
                assertThrows(IllegalArgumentException.class, () -> mapper.add(id, "SELECT 1"));
                assertThrows(IllegalArgumentException.class, () -> mapper.add(id, ParsedSql.parse("SELECT 1")));
                final String xml = "<sqlMapper><sql id=\"" + id + "\">SELECT 1</sql></sqlMapper>";
                assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
            }
            assertTrue(mapper.isEmpty());
        }

        // Attribute names are validated through one shared DOM document instead of a parser per call, and the
        // loader skips that validation for names the XML parser already accepted; every rejection and the stored
        // content/order must be unchanged.
        @Test
        void testAttributeValidationAndOrderSurviveSharedValidatorAndLoader() {
            SqlMapper mapper = new SqlMapper();

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> mapper.add("query", ParsedSql.parse("SELECT 1"), Map.of("not an xml name", "10")));
            assertEquals("Invalid XML attribute name: not an xml name", e.getMessage());
            e = assertThrows(IllegalArgumentException.class, () -> mapper.add("query", "SELECT 1", Map.of("1abc", "10")));
            assertEquals("Invalid XML attribute name: 1abc", e.getMessage());
            e = assertThrows(IllegalArgumentException.class, () -> mapper.add("query", "SELECT 1", Map.of("p:timeout", "10")));
            assertEquals("Namespace-qualified XML attributes are not supported: p:timeout", e.getMessage());
            assertTrue(mapper.isEmpty());

            // Repeated valid adds reuse the shared validator; insertion order of the supplied map is kept.
            Map<String, String> attrs = new LinkedHashMap<>();
            attrs.put(SqlMapper.TIMEOUT, "5");
            attrs.put(SqlMapper.BATCH_SIZE, "100");
            attrs.put(SqlMapper.FETCH_SIZE, "10");
            attrs.put(SqlMapper.RESULT_SET_TYPE, "FORWARD_ONLY");

            mapper.add("parsed", ParsedSql.parse("SELECT 1"), attrs);
            mapper.add("text", "SELECT 2", attrs);
            attrs.put("later", "ignored"); // the stored map is a snapshot

            for (String id : Arrays.asList("parsed", "text")) {
                assertEquals(Arrays.asList(SqlMapper.TIMEOUT, SqlMapper.BATCH_SIZE, SqlMapper.FETCH_SIZE, SqlMapper.RESULT_SET_TYPE),
                        new ArrayList<>(mapper.attributes(id).keySet()), id);
                assertEquals("5", mapper.attributes(id).get(SqlMapper.TIMEOUT));
                assertEquals("FORWARD_ONLY", mapper.attributes(id).get(SqlMapper.RESULT_SET_TYPE));
                assertThrows(UnsupportedOperationException.class, () -> mapper.attributes(id).put("x", "y"));
            }

            // Loaded attributes keep the parsed document's content and order; a prefixed attribute is still rejected.
            String xml = "<sqlMapper><sql id=\"q\" batchSize=\"100\" fetchSize=\"10\" resultSetType=\"FORWARD_ONLY\" timeout=\"5\">select 1</sql></sqlMapper>";
            SqlMapper loaded = SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            assertEquals(Arrays.asList(SqlMapper.BATCH_SIZE, SqlMapper.FETCH_SIZE, SqlMapper.RESULT_SET_TYPE, SqlMapper.TIMEOUT),
                    new ArrayList<>(loaded.attributes("q").keySet()));
            assertEquals(mapper.attributes("text"), loaded.attributes("q"));

            String prefixed = "<sqlMapper><sql id=\"q\" p:timeout=\"5\" xmlns:p=\"urn:p\">select 1</sql></sqlMapper>";
            e = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom(new ByteArrayInputStream(prefixed.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Invalid <sql> definition 'q' in input stream: Namespace-qualified XML attributes are not supported: p:timeout", e.getMessage());

            // saveTo -> loadFrom round trip of programmatic attributes.
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            mapper.saveTo(out);
            SqlMapper reloaded = SqlMapper.loadFrom(new ByteArrayInputStream(out.toByteArray()));
            assertEquals(mapper, reloaded);
            assertEquals(mapper.attributes("parsed"), reloaded.attributes("parsed"));
        }

        @Test
        void testDuplicateXmlAttributeNamesCannotBeCollapsedByTheSnapshot() {
            final Map<String, String> attributes = new IdentityHashMap<>();
            attributes.put(new String("timeout"), "10");
            attributes.put(new String("timeout"), "20");
            final SqlMapper mapper = new SqlMapper();

            assertThrows(IllegalArgumentException.class, () -> mapper.add("text", "SELECT 1", attributes));
            assertThrows(IllegalArgumentException.class, () -> mapper.add("parsed", ParsedSql.parse("SELECT 2"), attributes));
            assertThrows(IllegalArgumentException.class, () -> mapper.add("wrapped", "SELECT 3", ImmutableMap.wrap(attributes)));
            assertTrue(mapper.isEmpty());
        }

        @Test
        void testInvalidXmlAttributeNameIsRejectedWithoutMutation() {
            SqlMapper mapper = new SqlMapper();

            assertThrows(IllegalArgumentException.class, () -> mapper.add("query", "SELECT 1", Map.of("not an xml name", "10")));
            assertThrows(IllegalArgumentException.class, () -> mapper.add("query", "SELECT 1", Map.of("p:timeout", "10")));
            assertThrows(IllegalArgumentException.class, () -> mapper.add("query", "SELECT 1", Map.of("xmlns", "urn:test")));
            assertTrue(mapper.isEmpty());
            assertFalse(mapper.containsId("query"));
        }

        @Test
        @SuppressWarnings({ "rawtypes", "unchecked" })
        void testRawAttributeValueRejectedBeforeRegistration() {
            final SqlMapper mapper = new SqlMapper();
            final Map attributes = Map.of("timeout", 10);
            assertThrows(IllegalArgumentException.class, () -> mapper.add("q", "SELECT 1", attributes));
            assertFalse(mapper.containsId("q"));
            assertNull(mapper.attributes("q"));
        }

        @Test
        void testAsciiAndNonAsciiXmlAttributeNames() {
            final SqlMapper mapper = new SqlMapper();
            final Map<String, String> attrs = new LinkedHashMap<>();
            attrs.put("_flag", "true");
            attrs.put("data-id", "42");
            attrs.put("v1.0_beta", "yes");
            attrs.put("résumé", "ok");
            attrs.put("名前", "太郎");

            mapper.add("q", "SELECT 1", attrs);

            final ImmutableMap<String, String> stored = mapper.attributes("q");
            assertEquals(attrs, stored);

            for (final String invalid : Arrays.asList("-bad", ".bad", "0bad", "a/b", "a@b", "a\u2070")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> mapper.add("invalid", "SELECT 1", Map.of(invalid, "1")),
                        invalid);
                assertEquals("Invalid XML attribute name: " + invalid, e.getMessage());
            }

            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            mapper.saveTo(out);
            final SqlMapper reloaded = SqlMapper.loadFrom(new ByteArrayInputStream(out.toByteArray()));
            assertEquals(mapper, reloaded);
            assertEquals(attrs, reloaded.attributes("q"));
        }
    }

    @Nested
    class RemovingMappings {

        @Test
        void testRemove() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findAll", ParsedSql.parse("SELECT * FROM users"));

            assertNotNull(mapper.get("findAll"));

            mapper.remove("findAll");

            assertNull(mapper.get("findAll"));
        }

        @Test
        void testSqlMapper_remove() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("deprecatedQuery", "select 1", null);
            assertNotNull(mapper.get("deprecatedQuery"));
            mapper.remove("deprecatedQuery");
            boolean removed = mapper.get("deprecatedQuery") == null;
            assertTrue(removed);
        }

        @Test
        void testMultipleRemove() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));
            mapper.add("query2", ParsedSql.parse("SELECT * FROM orders"));
            mapper.add("query3", ParsedSql.parse("SELECT * FROM products"));

            mapper.remove("query1");
            mapper.remove("query2");

            assertNull(mapper.get("query1"));
            assertNull(mapper.get("query2"));
            assertNotNull(mapper.get("query3"));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "nonExistent")
        void testRemovingAMissingIdLeavesExistingMappingsIntact(final String id) {
            final SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));
            mapper.remove(id);
            assertNotNull(mapper.get("query1"));
            assertEquals(1, mapper.ids().size());
        }

        @Test
        void testRemoveTooLongId() {
            SqlMapper mapper = new SqlMapper();
            String longId = "a".repeat(SqlMapper.MAX_ID_LENGTH + 1);
            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));
            mapper.remove(longId);
            assertNotNull(mapper.get("query1"));
            assertEquals(1, mapper.ids().size());
        }
    }

    @Nested
    class Copying {

        @Test
        void testCopy() {
            SqlMapper original = new SqlMapper();
            original.add("query1", ParsedSql.parse("SELECT * FROM users"));

            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");
            original.add("query2", "INSERT INTO users VALUES (?)", attrs);

            SqlMapper copy = original.copy();

            assertNotNull(copy.get("query1"));
            assertNotNull(copy.get("query2"));
            assertNotNull(copy.attributes("query2"));
            assertEquals("100", copy.attributes("query2").get("batchSize"));
        }

        @Test
        void testCopyIsIndependent() {
            SqlMapper original = new SqlMapper();
            original.add("query1", ParsedSql.parse("SELECT * FROM users"));

            SqlMapper copy = original.copy();
            copy.add("query2", ParsedSql.parse("SELECT * FROM orders"));

            assertNotNull(copy.get("query2"));
            assertNull(original.get("query2"));
        }

        @Test
        void testCopyPreservesAttributes() {
            SqlMapper original = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");
            attrs.put("timeout", "30");
            original.add("query1", "SELECT * FROM users", attrs);

            SqlMapper copy = original.copy();

            ImmutableMap<String, String> copiedAttrs = copy.attributes("query1");
            assertNotNull(copiedAttrs);
            assertEquals("100", copiedAttrs.get("batchSize"));
            assertEquals("30", copiedAttrs.get("timeout"));
        }

        @Test
        void testSqlMapper_copy() {
            SqlMapper original = new SqlMapper();
            original.add("query1", "select 1", null);
            SqlMapper copy = original.copy();
            copy.add("newQuery", ParsedSql.parse("SELECT 1"));
            boolean originalHasIt = original.get("newQuery") != null;
            boolean copyHasIt = copy.get("newQuery") != null;
            assertFalse(originalHasIt);
            assertTrue(copyHasIt);
        }

        @Test
        void testSparseAttributesEqualityCopyAndReAdd() throws IOException {
            final SqlMapper noAttrsParsed = new SqlMapper();
            noAttrsParsed.add("q", ParsedSql.parse("SELECT 1"));

            final SqlMapper nullAttrsParsed = new SqlMapper();
            nullAttrsParsed.add("q", ParsedSql.parse("SELECT 1"), null);

            final SqlMapper emptyAttrsParsed = new SqlMapper();
            emptyAttrsParsed.add("q", ParsedSql.parse("SELECT 1"), Map.of());

            final SqlMapper emptyAttrsText = new SqlMapper();
            emptyAttrsText.add("q", "SELECT 1", Map.of());

            final SqlMapper replacedWithEmpty = new SqlMapper();
            replacedWithEmpty.add("q", "SELECT 1", Map.of("timeout", "10"));
            assertEquals("10", replacedWithEmpty.attributes("q").get("timeout"));
            replacedWithEmpty.remove("q");
            assertNull(replacedWithEmpty.attributes("q"));
            replacedWithEmpty.add("q", "SELECT 1", Map.of());

            final File file = new File(tempDir, "sparse-attrs.xml");
            noAttrsParsed.saveTo(file);
            final SqlMapper reloaded = SqlMapper.loadFrom(file);

            for (final SqlMapper candidate : Arrays.asList(noAttrsParsed, nullAttrsParsed, emptyAttrsParsed, emptyAttrsText, replacedWithEmpty,
                    noAttrsParsed.copy(), reloaded)) {
                assertEquals(noAttrsParsed, candidate);
                assertEquals(noAttrsParsed.hashCode(), candidate.hashCode());
                assertNotNull(candidate.attributes("q"));
                assertTrue(candidate.attributes("q").isEmpty());
                assertNull(candidate.attributes("missing"));
            }

            final SqlMapper withAttr = new SqlMapper();
            withAttr.add("q", "SELECT 1", Map.of("timeout", "10"));
            assertNotEquals(noAttrsParsed, withAttr);
        }
    }

    @Nested
    class Saving {

        @Test
        void testSaveTo() throws IOException {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");
            attrs.put("fetchSize", "50");

            mapper.add("findUser", "SELECT * FROM users WHERE id = ?", attrs);
            mapper.add("updateUser", "UPDATE users SET name = ? WHERE id = ?", new HashMap<>());

            File outputFile = new File(tempDir, "output.xml");
            mapper.saveTo(outputFile);

            assertTrue(outputFile.exists());

            // Load saved file and verify
            SqlMapper loaded = SqlMapper.loadFrom(outputFile.getAbsolutePath());
            assertEquals(mapper.ids(), loaded.ids());
            assertEquals(mapper.get("findUser").originalSql(), loaded.get("findUser").originalSql());
            assertEquals(mapper.get("updateUser").originalSql(), loaded.get("updateUser").originalSql());

            ImmutableMap<String, String> loadedAttrs = loaded.attributes("findUser");
            assertEquals("100", loadedAttrs.get("batchSize"));
            assertEquals("50", loadedAttrs.get("fetchSize"));
        }

        @Test
        void testSaveToFileStillWorksViaDelegation() throws IOException {
            SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1");

            File out = new File(tempDir, "delegated.xml");
            mapper.saveTo(out);
            assertTrue(out.exists());

            try (InputStream is = new FileInputStream(out)) {
                SqlMapper loaded = SqlMapper.loadFrom(is);
                assertEquals("SELECT 1", loaded.get("q").originalSql());
            }
        }

        @Test
        void testSaveToFile_nullThrowsIllegalArgumentException() {
            SqlMapper mapper = new SqlMapper();

            assertThrows(IllegalArgumentException.class, () -> mapper.saveTo((File) null));
        }

        @Test
        void testSaveToCreatesParentDirectories() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("findUser", "SELECT 1", new HashMap<>());

            File nestedDir = new File(tempDir, "nested/dir");
            File outputFile = new File(nestedDir, "output.xml");
            assertFalse(nestedDir.exists());

            mapper.saveTo(outputFile);

            assertTrue(outputFile.exists());
            SqlMapper loaded = SqlMapper.loadFrom(outputFile.getAbsolutePath());
            assertNotNull(loaded.get("findUser"));
        }

        @Test
        void testSaveTo_ParentDirectoryCreationFails() throws IOException {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT 1"));

            File blocker = new File(tempDir, "blocker");
            assertTrue(blocker.createNewFile());

            File target = new File(blocker, "nested/output.xml");

            assertThrows(com.landawn.abacus.exception.UncheckedIOException.class, () -> mapper.saveTo(target));
        }

        @Test
        void testSaveToOverwritesInPlace() throws IOException {
            final File file = new File(tempDir, "in-place.xml");
            final SqlMapper before = new SqlMapper();
            before.add("q", "SELECT 1");
            before.saveTo(file);
            final SqlMapper after = new SqlMapper();
            after.add("q", "SELECT 2");

            // A second name of the same file still sees the new content: a rename over it would separate the two.
            final java.nio.file.Path link = new File(tempDir, "in-place-link.xml").toPath();
            java.nio.file.Files.createLink(link, file.toPath());
            after.saveTo(file);
            assertEquals(after, SqlMapper.loadFrom(file));
            assertEquals(after, SqlMapper.loadFrom(link.toFile()));
            assertEquals(2, tempDir.list((dir, name) -> name.startsWith("in-place")).length);

            // An invalid definition is found before the file is opened.
            after.add("bad", "SELECT '\u0001'");
            assertThrows(IllegalStateException.class, () -> after.saveTo(file));
            assertEquals("SELECT 2", SqlMapper.loadFrom(file).get("q").originalSql());
        }

        @Test
        void testSaveTo_RelativeFileWithoutParent() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT 1"));

            File output = new File("sql-mapper-relative-output.xml");

            try {
                mapper.saveTo(output);
                assertTrue(output.exists());
            } finally {
                output.delete();
            }
        }

        @Test
        void testSaveTo_TargetIsDirectory() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT 1"));

            assertThrows(com.landawn.abacus.exception.UncheckedIOException.class, () -> mapper.saveTo(tempDir));
        }

        @Test
        void testSaveToRejectsControlAndUnicodeSpaceOnlyPathsBeforeSerialization() {
            final SqlMapper mapper = new SqlMapper();
            // Invalid XML guarantees that even a missed path check cannot create a file in the working directory.
            mapper.add("q", "SELECT '\u0001'");
            for (final String path : new String[] { null, "", " ", "\u0001", "\u007f", "\u00a0\u2007\u202f" }) {
                assertThrows(IllegalArgumentException.class, () -> mapper.saveTo(path));
            }
            assertThrows(IllegalStateException.class, () -> mapper.saveTo(new File(tempDir, "query.xml").getAbsolutePath()));
        }

        @Test
        void testStringPathSaveAndStructuredPathLoad() {
            SqlMapper first = new SqlMapper();
            first.add("q1", "SELECT 1");
            File firstFile = new File(tempDir, "first.xml");
            first.saveTo(firstFile.getAbsolutePath());

            SqlMapper second = new SqlMapper();
            second.add("q2", "SELECT 2");
            File secondFile = new File(tempDir, "second.xml");
            second.saveTo(secondFile.getAbsolutePath());

            SqlMapper loaded = SqlMapper.loadFrom(firstFile.getAbsolutePath(), secondFile.getAbsolutePath());
            assertEquals(2, loaded.size());
            assertEquals("SELECT 1", loaded.get("q1").originalSql());
            assertEquals("SELECT 2", loaded.get("q2").originalSql());
        }

        @Test
        void testUnexpectedXmlElementsAndBlankSavePathAreRejected() {
            final String unknownChild = "<sqlMapper><select id=\"q\">SELECT 1</select></sqlMapper>";
            assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(unknownChild.getBytes(StandardCharsets.UTF_8))));

            final String nestedElement = "<sqlMapper><sql id=\"q\">SELECT * FROM t <include refid=\"w\"/></sql></sqlMapper>";
            assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(nestedElement.getBytes(StandardCharsets.UTF_8))));

            final SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1");
            assertThrows(IllegalArgumentException.class, () -> mapper.saveTo("   "));
        }

        @Test
        void testForeignXmlNamespaceEmptyIdAndUnicodeBlankPathSegmentAreRejected() throws IOException {
            final String namespacedRoot = "<sqlMapper xmlns=\"urn:other\"><sql id=\"q\">SELECT 1</sql></sqlMapper>";
            final com.landawn.abacus.exception.ParsingException rootNsErr = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(namespacedRoot.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Root element '<sqlMapper>' must not declare an XML namespace in: input stream", rootNsErr.getMessage());

            final String namespacedSql = "<sqlMapper><sql xmlns=\"urn:other\" id=\"q\">SELECT 1</sql></sqlMapper>";
            final com.landawn.abacus.exception.ParsingException childNsErr = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(namespacedSql.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Child element '<sql>' must not declare an XML namespace in: input stream", childNsErr.getMessage());

            final String prefixedRoot = "<x:sqlMapper xmlns:x=\"urn:other\"><sql id=\"q\">SELECT 1</sql></x:sqlMapper>";
            final com.landawn.abacus.exception.ParsingException prefixedRootErr = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(prefixedRoot.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Root element must be 'sqlMapper' in: input stream", prefixedRootErr.getMessage());

            final String prefixedChild = "<sqlMapper xmlns:x=\"urn:other\"><x:sql id=\"q\">SELECT 1</x:sql></sqlMapper>";
            final com.landawn.abacus.exception.ParsingException prefixedChildErr = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(prefixedChild.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Unexpected attribute 'xmlns:x' on root element '<sqlMapper>' in: input stream", prefixedChildErr.getMessage());

            final String localPrefixedChild = "<sqlMapper><x:sql xmlns:x=\"urn:other\" id=\"q\">SELECT 1</x:sql></sqlMapper>";
            final com.landawn.abacus.exception.ParsingException localPrefixedChildErr = assertThrows(com.landawn.abacus.exception.ParsingException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(localPrefixedChild.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Unexpected child element '<x:sql>' under '<sqlMapper>' in: input stream", localPrefixedChildErr.getMessage());

            // In XML 1.1 with a control character body (&#1;), empty or missing id must report the id error
            // BEFORE XML 1.0 character validation runs (cause must NOT be an XML 1.0 error).
            final String xml11EmptyId = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"\">SELECT '&#1;'</sql></sqlMapper>";
            final IllegalArgumentException idErr = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml11EmptyId.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Invalid <sql> definition #1 in input stream: 'id' cannot be null or empty", idErr.getMessage());
            assertNotNull(idErr.getCause());
            assertEquals("'id' cannot be null or empty", idErr.getCause().getMessage());
            assertFalse(idErr.getMessage().contains("XML 1.0"), idErr.getMessage());
            assertFalse(idErr.getCause().getMessage().contains("XML 1.0"), idErr.getCause().getMessage());

            final String xml11MissingId = "<?xml version=\"1.1\"?><sqlMapper><sql>SELECT '&#1;'</sql></sqlMapper>";
            final IllegalArgumentException missingIdErr = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml11MissingId.getBytes(StandardCharsets.UTF_8))));
            assertEquals("Invalid <sql> definition #1 in input stream: 'id' cannot be null or empty", missingIdErr.getMessage());
            assertNotNull(missingIdErr.getCause());
            assertEquals("'id' cannot be null or empty", missingIdErr.getCause().getMessage());
            assertFalse(missingIdErr.getCause().getMessage().contains("XML 1.0"), missingIdErr.getCause().getMessage());

            // Control check: with a valid id, the same XML 1.1 &#1; body DOES trigger XML 1.0 character validation.
            final String xml11ValidId = "<?xml version=\"1.1\"?><sqlMapper><sql id=\"q\">SELECT '&#1;'</sql></sqlMapper>";
            final IllegalArgumentException xml10Err = assertThrows(IllegalArgumentException.class,
                    () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml11ValidId.getBytes(StandardCharsets.UTF_8))));
            assertNotNull(xml10Err.getCause());
            assertTrue(xml10Err.getCause().getMessage().contains("XML 1.0"), xml10Err.getCause().getMessage());

            // Unicode whitespace-only path is rejected with the exact empty-after-splitting message.
            final IllegalArgumentException blankPathErr = assertThrows(IllegalArgumentException.class, () -> SqlMapper.loadFrom("\u00A0\u3000"));
            assertEquals("File path is empty after splitting: \u00A0\u3000", blankPathErr.getMessage());

            // Valid path accompanied by Unicode blank segments succeeds without touching working dir or NBSP file.
            final SqlMapper source = new SqlMapper();
            source.add("q1", "SELECT 1");
            final File validFile = new File(tempDir, "unicode-blank-segments.xml");
            source.saveTo(validFile.getAbsolutePath());

            final SqlMapper loadedComma = SqlMapper.loadFrom(validFile.getAbsolutePath() + ",\u00A0,\u2007,\u3000");
            assertEquals(1, loadedComma.size());
            assertEquals("SELECT 1", loadedComma.get("q1").originalSql());

            final SqlMapper loadedSemicolon = SqlMapper.loadFrom("\u00A0;" + validFile.getAbsolutePath() + ";\u2007;\u3000");
            assertEquals(1, loadedSemicolon.size());
            assertEquals("SELECT 1", loadedSemicolon.get("q1").originalSql());
        }

        @Test
        void testSaveToOutputStream_roundTrip() {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("batchSize", "100");
            mapper.add("findUser", "SELECT * FROM users WHERE id = ?", attrs);
            mapper.add("updateUser", "UPDATE users SET name = ? WHERE id = ?");

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            mapper.saveTo(baos);

            SqlMapper loaded = SqlMapper.loadFrom(new ByteArrayInputStream(baos.toByteArray()));
            assertEquals(mapper.ids(), loaded.ids());
            assertEquals("SELECT * FROM users WHERE id = ?", loaded.get("findUser").originalSql());
            assertEquals("100", loaded.attributes("findUser").get("batchSize"));
        }

        @Test
        void testSaveToOutputStream_doesNotCloseStream() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("q", ParsedSql.parse("SELECT 1"));

            final boolean[] closed = { false };
            ByteArrayOutputStream baos = new ByteArrayOutputStream() {
                @Override
                public void close() throws IOException {
                    closed[0] = true;
                    super.close();
                }
            };

            mapper.saveTo(baos);
            assertFalse(closed[0]);
        }

        @Test
        void testSaveToOutputStream_nullThrowsIllegalArgumentException() {
            SqlMapper mapper = new SqlMapper();

            assertThrows(IllegalArgumentException.class, () -> mapper.saveTo((OutputStream) null));
        }

        @Test
        void testSaveToOutputStream_writeFailureIsUncheckedIOException() {
            // Failures of the caller's output stream have a specific documented exception type.
            SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1");

            OutputStream failing = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("disk full");
                }
            };

            com.landawn.abacus.exception.UncheckedIOException e = assertThrows(com.landawn.abacus.exception.UncheckedIOException.class,
                    () -> mapper.saveTo(failing));
            assertEquals("disk full", e.getCause().getMessage());
        }

        @Test
        void testSaveToOutputStream_wrappedIOExceptionIsStillUncheckedIOException() {
            // The IOException may itself carry a cause: the FIRST IOException in the chain is what counts, not the root.
            SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1");

            OutputStream failing = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("write failed", new IllegalArgumentException("root"));
                }
            };

            com.landawn.abacus.exception.UncheckedIOException e = assertThrows(com.landawn.abacus.exception.UncheckedIOException.class,
                    () -> mapper.saveTo(failing));
            assertEquals("write failed", e.getCause().getMessage());
            assertTrue(e.getCause().getCause() instanceof IllegalArgumentException);
        }

        @Test
        void testSaveToOutputStream_preWrappedUncheckedIOExceptionKeepsItsOwnMessage() {
            // Regression (2026-09-20): UncheckedIOException extends UncheckedException, so an already-wrapped
            // UncheckedIOException was caught and rebuilt from its inner IOException, discarding its own message
            // ("custom wrapper message" surfaced as "java.io.IOException: inner io").
            SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1");

            final IOException inner = new IOException("inner io");

            // Preserve the caller's unchecked exception during both write and flush.
            OutputStream failingWrite = new OutputStream() {
                @Override
                public void write(int b) {
                    throw new com.landawn.abacus.exception.UncheckedIOException("custom wrapper message", inner);
                }
            };

            com.landawn.abacus.exception.UncheckedIOException e = assertThrows(com.landawn.abacus.exception.UncheckedIOException.class,
                    () -> mapper.saveTo(failingWrite));
            assertEquals("custom wrapper message", e.getMessage());
            assertSame(inner, e.getCause());

            OutputStream failingFlush = new OutputStream() {
                @Override
                public void write(int b) {
                    // accepts everything
                }

                @Override
                public void flush() {
                    throw new com.landawn.abacus.exception.UncheckedIOException("flush wrapper message", inner);
                }
            };

            com.landawn.abacus.exception.UncheckedIOException e2 = assertThrows(com.landawn.abacus.exception.UncheckedIOException.class,
                    () -> mapper.saveTo(failingFlush));
            assertEquals("flush wrapper message", e2.getMessage());
            assertSame(inner, e2.getCause());
        }

        @Test
        void testSaveToOutputStreamPreservesNonIoFailure() {
            final SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1");
            final IllegalStateException failure = new IllegalStateException("destination unavailable");
            final OutputStream output = new OutputStream() {
                @Override
                public void write(final int value) {
                    throw failure;
                }
            };
            final var error = assertThrows(com.landawn.abacus.exception.UncheckedException.class, () -> mapper.saveTo(output));
            assertFalse(error instanceof com.landawn.abacus.exception.UncheckedIOException);
            Throwable cause = error;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertSame(failure, cause);
        }

        @Test
        void testFinalFlushFailurePreservesCheckedAndUncheckedIoCauses() {
            final SqlMapper mapper = new SqlMapper();
            mapper.add("query", "SELECT 1");
            final IOException checked = new IOException("final flush failed");
            final var unchecked = new com.landawn.abacus.exception.UncheckedIOException("custom flush failure", checked);
            final int[] flushCount = { 0 };
            mapper.saveTo(new ByteArrayOutputStream() {
                @Override
                public void flush() {
                    flushCount[0]++;
                }
            });
            assertTrue(flushCount[0] > 0);
            for (final boolean alreadyWrapped : new boolean[] { false, true }) {
                final ByteArrayOutputStream output = new ByteArrayOutputStream() {
                    @Override
                    public void flush() throws IOException {
                        // Target the final flush even when a writer implementation flushes more than once.
                        if (++flushes == flushCount[0]) {
                            if (alreadyWrapped) {
                                throw unchecked;
                            }
                            throw checked;
                        }
                    }

                    private int flushes;
                };
                final var error = assertThrows(com.landawn.abacus.exception.UncheckedIOException.class, () -> mapper.saveTo(output));
                assertSame(checked, error.getCause());
                if (alreadyWrapped) {
                    assertSame(unchecked, error);
                }
            }
        }

        @Test
        void testSaveUsesTheSnapshotTakenBeforeTheFirstWrite() {
            final SqlMapper mapper = new SqlMapper();
            mapper.add("first", "SELECT 1");
            mapper.add("second", "SELECT 2");
            final ByteArrayOutputStream output = new ByteArrayOutputStream() {
                @Override
                public synchronized void write(final byte[] bytes, final int offset, final int length) {
                    if (size() == 0) {
                        mapper.remove("second");
                        mapper.add("later", "SELECT 3");
                    }
                    super.write(bytes, offset, length);
                }
            };
            mapper.saveTo(output);
            assertNotNull(mapper.get("later"));
            final String xml = output.toString(StandardCharsets.UTF_8);
            assertTrue(xml.contains("SELECT 1") && xml.contains("SELECT 2"));
            assertFalse(xml.contains("SELECT 3"));
        }

        @Test
        void testSaveToRetainsValidatedDefinitionsWhenOpeningFileChangesMapper() {
            final SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1", Map.of("timeout", "10"));
            final File file = new File(tempDir, "reentrant.xml") {
                @Override
                public File getParentFile() {
                    mapper.remove("q");
                    mapper.add("q", "SELECT '\u0001'");
                    return super.getParentFile();
                }
            };

            mapper.saveTo(file);
            final SqlMapper saved = SqlMapper.loadFrom(file);
            assertEquals("SELECT 1", saved.get("q").originalSql());
            assertEquals(Map.of("timeout", "10"), saved.attributes("q"));
            assertEquals("SELECT '\u0001'", mapper.get("q").originalSql());
        }

        @Test
        void testSaveTo_EmptyMapperRoundTrip() {
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            new SqlMapper().saveTo(output);

            assertTrue(SqlMapper.loadFrom(new ByteArrayInputStream(output.toByteArray())).isEmpty());
        }

        // An "id" attribute used to be stored and returned by attributes(...) but dropped by saveTo, so a save/load
        // round trip was not equal; the reserved name is now rejected up front, by both add overloads, without mutation.
        @Test
        void testSaveTo_AttrsIdEntryDoesNotOverrideCanonicalId() throws IOException {
            SqlMapper mapper = new SqlMapper();
            Map<String, String> attrs = new HashMap<>();
            attrs.put("id", "evil"); // pretend the user passed a conflicting id
            attrs.put("batchSize", "50");

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> mapper.add("realId", "SELECT 1", attrs));
            assertEquals("'id' is reserved and cannot be supplied as an attribute", e.getMessage());
            e = assertThrows(IllegalArgumentException.class, () -> mapper.add("realId", ParsedSql.parse("SELECT 1"), Map.of(SqlMapper.ID, "other")));
            assertEquals("'id' is reserved and cannot be supplied as an attribute", e.getMessage());
            assertTrue(mapper.isEmpty());

            attrs.remove("id");
            mapper.add("realId", "SELECT 1", attrs);

            File output = new File(tempDir, "attrs-id-roundtrip.xml");
            mapper.saveTo(output);

            SqlMapper reloaded = SqlMapper.loadFrom(output.getAbsolutePath());
            assertEquals(mapper, reloaded);
            assertNull(reloaded.get("evil"));
            assertEquals(Map.of("batchSize", "50"), reloaded.attributes("realId"));
        }

        @Test
        void testSaveTo_EscapesTextAndSortedAttributesAcrossBufferBoundaries() {
            final SqlMapper mapper = new SqlMapper();
            final String id = "q\"<&'一";
            final String text = "x".repeat(8191) + "\uD83D\uDE80]]><a>&amp;\r\n\t\"";
            final String sql = "SELECT '" + text.repeat(3) + "'";
            final Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put("zeta", text);
            attributes.put("alpha", "");
            attributes.put("beta", "\t\n\r");
            mapper.add(id, sql, attributes);
            mapper.add("last", "SELECT 2");

            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            mapper.saveTo(output);
            final String xml = output.toString(StandardCharsets.UTF_8);
            assertTrue(xml.contains("<sql alpha=\"\" beta=\"&#9;&#10;&#13;\" id=\"q&quot;&lt;&amp;'一\" zeta=\""));

            final SqlMapper loaded = SqlMapper.loadFrom(new ByteArrayInputStream(output.toByteArray()));
            assertEquals(Arrays.asList(id, "last"), new ArrayList<>(loaded.ids()));
            assertEquals(attributes, loaded.attributes(id));
            assertEquals(sql, loaded.get(id).originalSql());
        }

        @Test
        void testSaveTo_RoundTripSpecialXmlCharacters() throws IOException {
            // SQL containing <, >, & must round-trip correctly through XML escaping.
            SqlMapper mapper = new SqlMapper();
            mapper.add("findGreater", "SELECT * FROM t WHERE a < 10 AND b > 5 AND c = 'a&b'", null);

            File output = new File(tempDir, "special-chars-roundtrip.xml");
            mapper.saveTo(output);

            SqlMapper reloaded = SqlMapper.loadFrom(output.getAbsolutePath());
            assertEquals("SELECT * FROM t WHERE a < 10 AND b > 5 AND c = 'a&b'", reloaded.get("findGreater").originalSql());
        }

        @Test
        void testSaveTo_controlCharacterAndNoncharacterBoundaries() throws IOException {
            // XML 1.0 excludes C0 controls other than tab/LF/CR, unpaired surrogates, and U+FFFE/U+FFFF.
            // DEL, C1 controls, and other noncharacters remain legal XML text.
            for (char rejected : new char[] { '\u0000', '\u0001', '\u000B', '\u000C', '\u001F', '\uFFFE', '\uFFFF' }) {
                SqlMapper mapper = new SqlMapper();
                mapper.add("q", "SELECT '" + rejected + "'");
                assertThrows(IllegalStateException.class, () -> mapper.saveTo(new ByteArrayOutputStream()));
            }

            for (char accepted : new char[] { '\t', '\n', '\r', '\u007F', '\u0080', '\u0085', '\u009F', '\uFDD0' }) {
                SqlMapper mapper = new SqlMapper();
                mapper.add("q", "SELECT '" + accepted + "'", Map.of("note", "a" + accepted + "b"));
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                mapper.saveTo(bos);

                try (InputStream is = new ByteArrayInputStream(bos.toByteArray())) {
                    final SqlMapper loaded = SqlMapper.loadFrom(is);
                    assertEquals("SELECT '" + accepted + "'", loaded.get("q").originalSql());
                    assertEquals("a" + accepted + "b", loaded.attributes("q").get("note"));
                }
            }

        }

        @Test
        void testSaveTo_illegalXmlCharInAttributeValueThrowsIllegalStateException() {
            // Validate stored state before the serializer can write a partial document.
            SqlMapper mapper = new SqlMapper();
            mapper.add("q", "SELECT 1", Map.of("k", "a\u0001b"));

            IllegalStateException e = assertThrows(IllegalStateException.class, () -> mapper.saveTo(new ByteArrayOutputStream()));
            assertTrue(e.getMessage().contains("Attribute 'k' for 'q'"));

            SqlMapper badBody = new SqlMapper();
            badBody.add("q", "SELECT '\u0001'");
            IllegalStateException bodyError = assertThrows(IllegalStateException.class, () -> badBody.saveTo(new ByteArrayOutputStream()));
            assertTrue(bodyError.getMessage().contains("SQL body for 'q'"));

            SqlMapper badId = new SqlMapper();
            badId.add("q\u0001", "SELECT 1");
            IllegalStateException idError = assertThrows(IllegalStateException.class, () -> badId.saveTo(new ByteArrayOutputStream()));
            assertTrue(idError.getMessage().contains("SQL identifier"));
        }

        @Test
        void testSaveTo_unpairedSurrogateMatrix() throws IOException {
            // Every unpaired surrogate is rejected before serialization, including a trailing high surrogate
            // that the underlying serializer otherwise silently drops.
            SqlMapper midHigh = new SqlMapper();
            midHigh.add("q", "SELECT '\uD800x'");
            assertThrows(IllegalStateException.class, () -> midHigh.saveTo(new ByteArrayOutputStream()));

            SqlMapper midLow = new SqlMapper();
            midLow.add("q", "SELECT '\uDC00x'");
            assertThrows(IllegalStateException.class, () -> midLow.saveTo(new ByteArrayOutputStream()));

            SqlMapper trailingLow = new SqlMapper();
            trailingLow.add("q", "SELECT '\uDC00");
            assertThrows(IllegalStateException.class, () -> trailingLow.saveTo(new ByteArrayOutputStream()));

            // the id and an attribute value go through the same serializer path as the body
            SqlMapper idMidHigh = new SqlMapper();
            idMidHigh.add("q\uD800x", "SELECT 1");
            assertThrows(IllegalStateException.class, () -> idMidHigh.saveTo(new ByteArrayOutputStream()));

            SqlMapper attrMidLow = new SqlMapper();
            attrMidLow.add("q", "SELECT 1", Map.of("k", "a\uDC00b"));
            assertThrows(IllegalStateException.class, () -> attrMidLow.saveTo(new ByteArrayOutputStream()));

            // A trailing lone high surrogate must not silently disappear from a stored definition.
            SqlMapper trailingHigh = new SqlMapper();
            trailingHigh.add("q", "SELECT '\uD800");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            assertThrows(IllegalStateException.class, () -> trailingHigh.saveTo(bos));
            assertEquals(0, bos.size());

            // a well-formed surrogate pair is written and reloads unchanged
            SqlMapper pair = new SqlMapper();
            pair.add("q", "SELECT '\uD800\uDC00'");
            ByteArrayOutputStream pairOut = new ByteArrayOutputStream();
            pair.saveTo(pairOut);

            try (InputStream is = new ByteArrayInputStream(pairOut.toByteArray())) {
                assertEquals("SELECT '\uD800\uDC00'", SqlMapper.loadFrom(is).get("q").originalSql());
            }
        }

        @Test
        void testSaveToRejectsInvalidXmlBeforeTouchingDestination(@TempDir final File directory) throws IOException {
            for (final String invalid : new String[] { "\u0001", "\uD800", "\uDC00", "\uFFFE", "\uFFFF" }) {
                for (int location = 0; location < 3; location++) {
                    final SqlMapper mapper = new SqlMapper();
                    mapper.add("valid", "SELECT 1");
                    mapper.add(location == 0 ? "id" + invalid : "bad", location == 1 ? "SELECT '" + invalid + "'" : "SELECT 2",
                            location == 2 ? Map.of("note", "text" + invalid) : Map.of());

                    final ByteArrayOutputStream output = new ByteArrayOutputStream();
                    output.write("existing".getBytes(StandardCharsets.UTF_8));
                    assertThrows(IllegalStateException.class, () -> mapper.saveTo(output));
                    assertEquals("existing", output.toString(StandardCharsets.UTF_8));

                    final File file = new File(directory, "existing.xml");
                    java.nio.file.Files.writeString(file.toPath(), "existing", StandardCharsets.UTF_8);
                    assertThrows(IllegalStateException.class, () -> mapper.saveTo(file));
                    assertEquals("existing", java.nio.file.Files.readString(file.toPath(), StandardCharsets.UTF_8));

                    final File newFile = new File(directory, "not-created/output.xml");
                    assertThrows(IllegalStateException.class, () -> mapper.saveTo(newFile.getAbsolutePath()));
                    assertFalse(newFile.getParentFile().exists());
                }
            }
        }
    }

    @Nested
    class LifecycleAndValueSemantics {

        @Test
        void testDebugLoggingIncludesMappingLifecycleMetadata() {
            final var records = QueryTestSupport.captureLogs(SqlMapper.class, () -> {
                final SqlMapper mapper = new SqlMapper();
                mapper.add("first", ParsedSql.parse("SELECT 1"));
                mapper.add("second", ParsedSql.parse("SELECT 2"), Map.of("timeout", "3"));
                mapper.add("third", "SELECT 3", Map.of("timeout", "4"));
                mapper.remove("first");
                final ByteArrayOutputStream output = new ByteArrayOutputStream();
                mapper.saveTo(output);
                final SqlMapper reloaded = SqlMapper.loadFrom(new ByteArrayInputStream(output.toByteArray()));
                assertEquals(mapper, reloaded);
            });
            assertTrue(records.stream().anyMatch(record -> record.getMessage().contains("Added SQL mapping")));
            assertTrue(records.stream().anyMatch(record -> record.getMessage().contains("Removed SQL mapping")));
            assertTrue(records.stream().anyMatch(record -> record.getMessage().contains("Loaded 2 SQL statements")));
        }

        @Test
        void testSize() {
            SqlMapper mapper = new SqlMapper();
            assertEquals(0, mapper.size());

            mapper.add("query1", ParsedSql.parse("SELECT 1"));
            assertEquals(1, mapper.size());

            mapper.add("query2", ParsedSql.parse("SELECT 2"));
            assertEquals(2, mapper.size());

            mapper.remove("query1");
            assertEquals(1, mapper.size());
        }

        @Test
        void testIsEmpty() {
            SqlMapper mapper = new SqlMapper();
            assertTrue(mapper.isEmpty());

            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));
            assertFalse(mapper.isEmpty());

            mapper.remove("query1");
            assertTrue(mapper.isEmpty());
        }

        @Test
        void testHashCode() {
            SqlMapper firstMapper = new SqlMapper();
            firstMapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            SqlMapper secondMapper = new SqlMapper();
            secondMapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            assertEquals(firstMapper.hashCode(), secondMapper.hashCode());
        }

        @Test
        void testHashCode_DifferentAttributesAreDifferent() {
            SqlMapper firstMapper = new SqlMapper();
            firstMapper.add("query1", "SELECT * FROM users", Map.of("timeout", "10"));

            SqlMapper secondMapper = new SqlMapper();
            secondMapper.add("query1", "SELECT * FROM users", Map.of("timeout", "30"));

            assertNotEquals(firstMapper.hashCode(), secondMapper.hashCode());
        }

        @Test
        void testHashCodeConsistency() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            int hash1 = mapper.hashCode();
            int hash2 = mapper.hashCode();
            assertEquals(hash1, hash2);
        }

        @Test
        void testEquals() {
            SqlMapper firstMapper = new SqlMapper();
            firstMapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            SqlMapper secondMapper = new SqlMapper();
            secondMapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            assertEquals(firstMapper, secondMapper);
        }

        @Test
        void testEqualsSameObject() {
            SqlMapper mapper = new SqlMapper();
            assertEquals(mapper, mapper);
        }

        @Test
        void testEqualsNull() {
            SqlMapper mapper = new SqlMapper();
            assertFalse(mapper.equals(null));
        }

        @Test
        void testEqualsDifferentClass() {
            SqlMapper mapper = new SqlMapper();
            assertFalse(mapper.equals("string"));
        }

        @Test
        void testEqualsDifferentContent() {
            SqlMapper firstMapper = new SqlMapper();
            firstMapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            SqlMapper secondMapper = new SqlMapper();
            secondMapper.add("query1", ParsedSql.parse("SELECT * FROM orders"));

            assertFalse(firstMapper.equals(secondMapper));
        }

        @Test
        void testEquals_DifferentAttributesAreNotEqual() {
            SqlMapper firstMapper = new SqlMapper();
            firstMapper.add("query1", "SELECT * FROM users", Map.of("timeout", "10"));

            SqlMapper secondMapper = new SqlMapper();
            secondMapper.add("query1", "SELECT * FROM users", Map.of("timeout", "30"));

            assertNotEquals(firstMapper, secondMapper);
        }

        @Test
        void testToString() {
            SqlMapper mapper = new SqlMapper();
            mapper.add("query1", ParsedSql.parse("SELECT * FROM users"));

            String str = mapper.toString();
            assertNotNull(str);
            assertTrue(str.contains("query1"));
        }

        @Test
        void testToStringEmpty() {
            SqlMapper mapper = new SqlMapper();
            String str = mapper.toString();
            assertNotNull(str);
        }
    }
}
