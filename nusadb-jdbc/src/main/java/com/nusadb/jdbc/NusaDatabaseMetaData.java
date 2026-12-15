package com.nusadb.jdbc;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * JDBC {@link DatabaseMetaData} for NusaDB. The introspection methods a tool such as
 * DBeaver uses to build its schema tree ({@link #getCatalogs()}, {@link #getSchemas()},
 * {@link #getTableTypes()}, {@link #getTables}, {@link #getColumns}, {@link #getTypeInfo()}) are
 * answered from the server's {@code information_schema} views. Primary keys
 * ({@link #getPrimaryKeys}) and indexes ({@link #getIndexInfo}) are likewise answered from the
 * {@code information_schema.table_constraints} / {@code key_column_usage} / {@code statistics}
 * views. Relational metadata NusaDB does not model yet (foreign keys, procedures)
 * returns an empty result of the JDBC-specified shape, which tools tolerate. Capability flags
 * report NusaDB's single-node SQL surface.
 */
final class NusaDatabaseMetaData implements DatabaseMetaData {
    private final NusaConnection connection;

    NusaDatabaseMetaData(NusaConnection connection) {
        this.connection = connection;
    }

    // --- ResultSet construction helpers ------------------------------------

    private static byte[] utf8(String s) {
        return s == null ? null : s.getBytes(StandardCharsets.UTF_8);
    }

    /** Build an in-memory result set with the given column names and string rows. */
    private ResultSet rows(String[] columns, List<String[]> data) throws SQLException {
        List<String> cols = new ArrayList<>(columns.length);
        for (String c : columns) {
            cols.add(c);
        }
        List<List<byte[]>> out = new ArrayList<>(data.size());
        for (String[] row : data) {
            List<byte[]> r = new ArrayList<>(row.length);
            for (String cell : row) {
                r.add(utf8(cell));
            }
            out.add(r);
        }
        // The metadata result sets report their columns as text (no per-column type tags).
        List<String> colTypes = java.util.Arrays.asList(new String[cols.size()]);
        return new NusaResultSet(
                new NusaStatement(connection), new Wire.Result(cols, colTypes, out, null));
    }

    private ResultSet empty(String[] columns) throws SQLException {
        return rows(columns, new ArrayList<>());
    }

    /** Run an introspection query and return its collected rows as strings (NULL → null). */
    private List<String[]> query(String sql) throws SQLException {
        Wire.Result result = connection.wire.simpleQuery(sql);
        List<String[]> out = new ArrayList<>(result.rows.size());
        for (List<byte[]> row : result.rows) {
            String[] r = new String[row.size()];
            for (int i = 0; i < row.size(); i++) {
                byte[] cell = row.get(i);
                r[i] = cell == null ? null : new String(cell, StandardCharsets.UTF_8);
            }
            out.add(r);
        }
        return out;
    }

    /**
     * {@link #query} for a NusaDB system catalog an older server may not have: a missing table or
     * column ({@code 42P01} / {@code 42703}) reads as no rows, so the metadata call still answers.
     */
    private List<String[]> optionalQuery(String sql) throws SQLException {
        // The nusadb_* system catalogs are readable by superusers only (42501 for anyone else).
        // Once refused on this connection they are not asked again: the extra detail they give
        // (materialized views, enum types, routine parameters) is simply left out.
        boolean systemCatalog = sql.contains("FROM nusadb_");
        if (systemCatalog && connection.systemCatalogsRefused) {
            return new ArrayList<>();
        }
        // Inside the caller's transaction a failed catalog query would abort it; a savepoint keeps
        // the transaction intact whatever the answer.
        boolean inTx = connection.inTransaction();
        if (inTx) {
            connection.wire.simpleQuery("SAVEPOINT nusadb_jdbc_metadata");
        }
        try {
            List<String[]> rows = query(sql);
            if (inTx) {
                connection.wire.simpleQuery("RELEASE SAVEPOINT nusadb_jdbc_metadata");
            }
            return rows;
        } catch (SQLException e) {
            if (inTx) {
                connection.wire.simpleQuery("ROLLBACK TO SAVEPOINT nusadb_jdbc_metadata");
                connection.wire.simpleQuery("RELEASE SAVEPOINT nusadb_jdbc_metadata");
            }
            String state = e.getSQLState();
            if ("42501".equals(state) && systemCatalog) {
                connection.systemCatalogsRefused = true;
                return new ArrayList<>();
            }
            if ("42P01".equals(state) || "42703".equals(state)) {
                return new ArrayList<>();
            }
            throw e;
        }
    }

    private static String key(String... parts) {
        return String.join("\u0000", parts);
    }

    /**
     * {@code COMMENT ON} text from {@code information_schema.nusadb_comments}, keyed
     * {@code TABLE\0schema\0table} for a table, view or materialized view and
     * {@code COLUMN\0schema\0table\0column} for a column.
     */
    private Map<String, String> comments(String objectType) throws SQLException {
        Map<String, String> out = new HashMap<>();
        for (String[] r : optionalQuery("SELECT object_type, object_schema, table_name, object_name, description "
                + "FROM information_schema.nusadb_comments")) {
            String type = r[0] == null ? "" : r[0].toUpperCase(java.util.Locale.ROOT);
            if ("COLUMN".equals(objectType) && "COLUMN".equals(type)) {
                out.put(key("COLUMN", r[1], r[2], r[3]), r[4]);
            } else if ("TABLE".equals(objectType)
                    && ("TABLE".equals(type) || "VIEW".equals(type) || "MATERIALIZED VIEW".equals(type))) {
                out.put(key("TABLE", r[1], r[2] != null ? r[2] : r[3]), r[4]);
            }
        }
        return out;
    }

    /** The separator NusaDB's system catalogs use inside a compound value ({@code schema␟table␟column}). */
    private static final String CATALOG_SEPARATOR = "\u001f";

    /**
     * The enum type of each enum column, from {@code nusadb_enum_columns}, keyed
     * {@code schema\0table\0column}: information_schema only says {@code USER-DEFINED}.
     */
    private Map<String, String> enumColumns() throws SQLException {
        Map<String, String> out = new HashMap<>();
        for (String[] r : optionalQuery("SELECT name, def FROM nusadb_enum_columns")) {
            String[] parts = r[0] == null ? new String[0] : r[0].split(CATALOG_SEPARATOR, -1);
            if (parts.length == 3) {
                out.put(key(parts[0], parts[1], parts[2]), r[1]);
            }
        }
        return out;
    }

    /** Names of the materialized views ({@code nusadb_matviews}); they live in {@code public}. */
    private java.util.Set<String> materializedViews() throws SQLException {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String[] r : optionalQuery("SELECT name FROM nusadb_matviews")) {
            out.add(r[0]);
        }
        return out;
    }

    /** Map a NusaDB type name (from {@code information_schema}) to a {@link java.sql.Types} code. */
    private static int sqlType(String typeName) {
        if (typeName == null) {
            return Types.OTHER;
        }
        String t = typeName.trim().toUpperCase();
        // The declared width, as information_schema reports it: a schema validator compares it
        // with the mapped field (Integer is INTEGER, Long is BIGINT).
        switch (t) {
            case "SMALLINT":
            case "INT2":
                return Types.SMALLINT;
            case "INTEGER":
            case "INT":
            case "INT4":
                return Types.INTEGER;
            case "REAL":
            case "FLOAT4":
                return Types.REAL;
            case "CHARACTER":
            case "CHAR":
            case "BPCHAR":
                return Types.CHAR;
            default:
                break;
        }
        if (t.startsWith("INT") || t.equals("BIGINT")) {
            return Types.BIGINT;
        }
        if (t.startsWith("BOOL")) {
            return Types.BOOLEAN;
        }
        if (t.startsWith("FLOAT") || t.startsWith("DOUBLE")) {
            return Types.DOUBLE;
        }
        if (t.startsWith("NUMERIC") || t.startsWith("DECIMAL")) {
            return Types.NUMERIC;
        }
        if (t.startsWith("TIMESTAMP")) {
            return Types.TIMESTAMP;
        }
        if (t.startsWith("TIME")) {
            return Types.TIME;
        }
        if (t.startsWith("DATE")) {
            return Types.DATE;
        }
        if (t.startsWith("TEXT") || t.startsWith("VARCHAR") || t.startsWith("CHAR")) {
            return Types.VARCHAR;
        }
        if (t.startsWith("BYTE") || t.startsWith("VARBINARY") || t.startsWith("BLOB")) {
            return Types.VARBINARY;
        }
        return Types.OTHER;
    }

    /**
     * A representative {@code COLUMN_SIZE}/{@code PRECISION} for a type: max digits for numbers,
     * a canonical text width for temporals, {@code 0} (unknown/unbounded) for text and others.
     */
    private static int columnSize(String typeName) {
        switch (sqlType(typeName)) {
            case Types.SMALLINT:
                return 5;
            case Types.INTEGER:
                return 10;
            case Types.BIGINT:
                return 19;
            case Types.BOOLEAN:
                return 1;
            case Types.REAL:
                return 8;
            case Types.DOUBLE:
                return 15;
            case Types.NUMERIC:
                return 38;
            case Types.DATE:
                return 10; // YYYY-MM-DD
            case Types.TIME:
                return 8; // HH:MM:SS
            case Types.TIMESTAMP:
                return 26; // YYYY-MM-DD HH:MM:SS.ffffff
            default:
                return 0; // text / binary / other: unbounded or unknown
        }
    }

    // --- Identity / product info -------------------------------------------

    @Override
    public Connection getConnection() {
        return connection;
    }

    @Override
    public String getDatabaseProductName() {
        return "NusaDB";
    }

    /** The server's version string, asked once per metadata object. */
    private String serverVersion;

    private String serverVersion() throws SQLException {
        if (serverVersion == null) {
            List<String[]> r = query("SHOW server_version");
            serverVersion = r.isEmpty() || r.get(0)[0] == null ? "0.0.0" : r.get(0)[0].trim();
        }
        return serverVersion;
    }

    @Override
    public String getDatabaseProductVersion() throws SQLException {
        return serverVersion();
    }

    @Override
    public int getDatabaseMajorVersion() throws SQLException {
        return Version.parse(serverVersion())[0];
    }

    @Override
    public int getDatabaseMinorVersion() throws SQLException {
        return Version.parse(serverVersion())[1];
    }

    @Override
    public String getDriverName() {
        return "nusadb-jdbc";
    }

    @Override
    public String getDriverVersion() {
        return Version.FULL;
    }

    @Override
    public int getDriverMajorVersion() {
        return Version.MAJOR;
    }

    @Override
    public int getDriverMinorVersion() {
        return Version.MINOR;
    }

    @Override
    public int getJDBCMajorVersion() {
        return 4;
    }

    @Override
    public int getJDBCMinorVersion() {
        return 2;
    }

    @Override
    public String getURL() {
        return connection.url;
    }

    @Override
    public String getUserName() {
        return connection.user;
    }

    @Override
    public String getIdentifierQuoteString() {
        return "\"";
    }

    @Override
    public String getCatalogSeparator() {
        return ".";
    }

    @Override
    public String getCatalogTerm() {
        return "database";
    }

    @Override
    public String getSchemaTerm() {
        return "schema";
    }

    @Override
    public String getProcedureTerm() {
        return "procedure";
    }

    @Override
    public String getSQLKeywords() {
        return "analyze,cluster,current_catalog,current_schema,explain,index,key,limit,offset,pivot,replace,returning,top,unpivot,view";
    }

    @Override
    public String getNumericFunctions() {
        return "abs,acos,asin,atan,atan2,ceiling,cos,cot,degrees,exp,floor,log,log10,mod,pi,power,radians,rand,round,sign,sin,sqrt,tan,truncate";
    }

    @Override
    public String getStringFunctions() {
        return "ascii,char,char_length,character_length,concat,insert,lcase,left,length,locate,ltrim,octet_length,position,repeat,replace,right,rtrim,space,substring,ucase";
    }

    @Override
    public String getSystemFunctions() {
        return "database,ifnull,user";
    }

    @Override
    public String getTimeDateFunctions() {
        return "curdate,curtime,current_date,current_time,current_timestamp,dayname,dayofmonth,dayofweek,dayofyear,extract,hour,minute,month,monthname,now,quarter,second,timestampadd,timestampdiff,week,year";
    }

    @Override
    public String getSearchStringEscape() {
        return "\\";
    }

    @Override
    public String getExtraNameCharacters() {
        return "";
    }

    @Override
    public int getSQLStateType() {
        return DatabaseMetaData.sqlStateSQL;
    }

    // --- Introspection result sets (information_schema) --------------------

    @Override
    public ResultSet getCatalogs() throws SQLException {
        // A catalog is a whole database. NusaDB is engine-per-database: a connection can only read
        // and query its own database, and setCatalog cannot switch to another one. So only the
        // connected database is listed. Listing the whole cluster made
        // GUI tools show every other database with the connected database's tables inside it, and
        // run queries against the wrong database after "switching" to it.
        String[] cols = {"TABLE_CAT"};
        List<String[]> out = new ArrayList<>();
        out.add(new String[] {currentCatalog()});
        return rows(cols, out);
    }

    /** The connected database: the only catalog this connection can introspect or query. */
    private String currentCatalog() throws SQLException {
        return connection.getCatalog();
    }

    /**
     * Whether a JDBC {@code catalog} argument selects the connected database: {@code null} means
     * "do not narrow by catalog". Any other database cannot be read on this connection, so it
     * matches nothing.
     */
    private boolean catalogMatches(String catalog) throws SQLException {
        return catalog == null || "%".equals(catalog) || catalog.equals(currentCatalog());
    }

    /**
     * An exact-name argument (getPrimaryKeys, getIndexInfo, getImportedKeys, ...): {@code null}
     * means any. {@code "%"} is also taken as any, because tools such as DBeaver pass it to load the
     * keys / indexes of every table of a schema in one call.
     */
    private static boolean nameMatches(String name, String value) {
        return name == null || "%".equals(name) || name.equals(value);
    }

    @Override
    public ResultSet getSchemas() throws SQLException {
        return getSchemas(null, null);
    }

    @Override
    public ResultSet getSchemas(String catalog, String schemaPattern) throws SQLException {
        String[] cols = {"TABLE_SCHEM", "TABLE_CATALOG"};
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        for (String[] r : query(
                "SELECT schema_name, catalog_name FROM information_schema.schemata ORDER BY schema_name")) {
            if (schemaPattern != null && !likeMatches(schemaPattern, r[0])) {
                continue;
            }
            out.add(new String[] {r[0], r[1]});
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getTableTypes() throws SQLException {
        String[] cols = {"TABLE_TYPE"};
        List<String[]> out = new ArrayList<>();
        // Ordered by name, as JDBC asks.
        for (String t : new String[] {"LOCAL TEMPORARY", "MATERIALIZED VIEW", "SEQUENCE", "TABLE", "VIEW"}) {
            out.add(new String[] {t});
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getTables(String catalog, String schemaPattern, String tableNamePattern,
            String[] types) throws SQLException {
        String[] cols = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "TABLE_TYPE", "REMARKS", "TYPE_CAT",
            "TYPE_SCHEM", "TYPE_NAME", "SELF_REFERENCING_COL_NAME", "REF_GENERATION",
        };
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        List<String> wanted = types == null ? null : java.util.Arrays.asList(types);
        Map<String, String> remarks = comments("TABLE");
        // information_schema.tables reports a materialized view as BASE TABLE; nusadb_matviews
        // names them (they live in public).
        java.util.Set<String> matviews = materializedViews();
        // JDBC orders getTables rows by TABLE_TYPE, TABLE_CAT, TABLE_SCHEM and TABLE_NAME; the
        // driver has always sorted by name, so keep that, with the schema as tie-breaker.
        for (String[] r : tablesAndViews()) {
            String type = "public".equals(r[1]) && matviews.contains(r[2]) ? "MATERIALIZED VIEW" : jdbcTableType(r[3]);
            if (schemaPattern != null && !likeMatches(schemaPattern, r[1])) {
                continue;
            }
            if (tableNamePattern != null && !likeMatches(tableNamePattern, r[2])) {
                continue;
            }
            if (wanted != null && !wanted.contains(type)) {
                continue;
            }
            out.add(new String[] {r[0], r[1], r[2], type, remarks.get(key("TABLE", r[1], r[2])), null, null, null, null, null});
        }
        // Sequences are not in information_schema.tables; JDBC lists them with TABLE_TYPE SEQUENCE.
        if (wanted == null || wanted.contains("SEQUENCE")) {
            String db = currentCatalog();
            for (String[] r : optionalQuery("SELECT sequence_schema, sequence_name FROM information_schema.sequences "
                    + "ORDER BY sequence_name, sequence_schema")) {
                if (schemaPattern != null && !likeMatches(schemaPattern, r[0])) {
                    continue;
                }
                if (tableNamePattern != null && !likeMatches(tableNamePattern, r[1])) {
                    continue;
                }
                out.add(new String[] {db, r[0], r[1], "SEQUENCE", null, null, null, null, null, null});
            }
        }
        return rows(cols, out);
    }

    /**
     * Catalog, schema, name and type of every table and view, sorted by name and schema. NusaDB lists
     * views in {@code information_schema.views} only; one that {@code information_schema.tables} also
     * reports, as the SQL standard has it, is not repeated.
     */
    private List<String[]> tablesAndViews() throws SQLException {
        List<String[]> out = query("SELECT table_catalog, table_schema, table_name, table_type "
                + "FROM information_schema.tables");
        java.util.Set<String> listed = new java.util.HashSet<>();
        for (String[] r : out) {
            listed.add(key(r[1], r[2]));
        }
        for (String[] r : optionalQuery("SELECT table_catalog, table_schema, table_name FROM information_schema.views")) {
            if (listed.add(key(r[1], r[2]))) {
                out.add(new String[] {r[0], r[1], r[2], "VIEW"});
            }
        }
        out.sort(java.util.Comparator.<String[], String>comparing(r -> r[2]).thenComparing(r -> r[1]));
        return out;
    }

    /**
     * The JDBC table type for an {@code information_schema.tables.table_type}: {@code BASE TABLE} is
     * {@code TABLE} in JDBC, which is what tools and ORMs (schema update/validate) look for.
     */
    static String jdbcTableType(String infoSchemaType) {
        if (infoSchemaType == null || infoSchemaType.equalsIgnoreCase("BASE TABLE")) {
            return "TABLE";
        }
        if (infoSchemaType.equalsIgnoreCase("LOCAL TEMPORARY")) {
            return "LOCAL TEMPORARY";
        }
        return infoSchemaType.toUpperCase(java.util.Locale.ROOT);
    }

    @Override
    public ResultSet getColumns(String catalog, String schemaPattern, String tableNamePattern,
            String columnNamePattern) throws SQLException {
        String[] cols = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME",
            "COLUMN_SIZE", "BUFFER_LENGTH", "DECIMAL_DIGITS", "NUM_PREC_RADIX", "NULLABLE",
            "REMARKS", "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH",
            "ORDINAL_POSITION", "IS_NULLABLE", "SCOPE_CATALOG", "SCOPE_SCHEMA", "SCOPE_TABLE",
            "SOURCE_DATA_TYPE", "IS_AUTOINCREMENT", "IS_GENERATEDCOLUMN",
        };
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        Map<String, String> remarks = comments("COLUMN");
        Map<String, String> enums = enumColumns();
        for (String[] r : query("SELECT table_catalog, table_schema, table_name, column_name, "
                + "ordinal_position, data_type, is_nullable, character_maximum_length, "
                + "numeric_precision, numeric_scale, column_default FROM information_schema.columns "
                + "ORDER BY table_schema, table_name, ordinal_position")) {
            String tableName = r[2];
            String columnName = r[3];
            if (schemaPattern != null && !likeMatches(schemaPattern, r[1])) {
                continue;
            }
            if (tableNamePattern != null && !likeMatches(tableNamePattern, tableName)) {
                continue;
            }
            if (columnNamePattern != null && !likeMatches(columnNamePattern, columnName)) {
                continue;
            }
            String typeName = r[5];
            String enumType = enums.get(key(r[1], tableName, columnName));
            boolean nullable = !"NO".equalsIgnoreCase(r[6]);
            // COLUMN_SIZE / DECIMAL_DIGITS from the reflected length & precision: the declared
            // VARCHAR(n)/CHAR(n) length, or NUMERIC(p,s) precision, else a per-type default.
            Integer charLen = parseIntOrNull(r[7]);
            Integer numPrecision = parseIntOrNull(r[8]);
            Integer numScale = parseIntOrNull(r[9]);
            int columnSize =
                    charLen != null ? charLen : numPrecision != null ? numPrecision : columnSize(typeName);
            String decimalDigits = numScale == null ? null : Integer.toString(numScale);
            // COLUMN_DEF is the column's DEFAULT SQL; a SERIAL/IDENTITY column's default is
            // nextval('<seq>'), which (as mainstream JDBC drivers do) marks it auto-increment.
            String columnDef = r[10];
            String autoIncrement = columnDef != null && columnDef.startsWith("nextval(") ? "YES" : "NO";
            // An enum column is a labelled string: its own type name, read and bound as text.
            String dataType = Integer.toString(enumType != null ? Types.VARCHAR : sqlType(typeName));
            out.add(new String[] {
                r[0], r[1], tableName, columnName, dataType, enumType != null ? enumType : typeName,
                Integer.toString(columnSize), null, decimalDigits, "10",
                Integer.toString(nullable ? columnNullable : columnNoNulls),
                remarks.get(key("COLUMN", r[1], tableName, columnName)), columnDef, null, null, null, r[4],
                nullable ? "YES" : "NO", null, null, null, null,
                autoIncrement, "NO",
            });
        }
        return rows(cols, out);
    }

    /** Parse an optional integer field (a {@code NULL} catalog cell stays {@code null}). */
    private static Integer parseIntOrNull(String s) {
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public ResultSet getTypeInfo() throws SQLException {
        String[] cols = {
            "TYPE_NAME", "DATA_TYPE", "PRECISION", "LITERAL_PREFIX", "LITERAL_SUFFIX",
            "CREATE_PARAMS", "NULLABLE", "CASE_SENSITIVE", "SEARCHABLE", "UNSIGNED_ATTRIBUTE",
            "FIXED_PREC_SCALE", "AUTO_INCREMENT", "LOCAL_TYPE_NAME", "MINIMUM_SCALE",
            "MAXIMUM_SCALE", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "NUM_PREC_RADIX",
        };
        // The server's column types, ordered by DATA_TYPE as JDBC asks. Its integers are all
        // 64-bit, so they are listed as BIGINT; bigserial is the auto-increment one.
        // {name, DATA_TYPE, PRECISION, quoted literal, CREATE_PARAMS, numeric, auto-increment, max scale}
        Object[][] types = {
            {"bigint", Types.BIGINT, 19, false, null, true, false, 0},
            {"bigserial", Types.BIGINT, 19, false, null, true, true, 0},
            {"bytea", Types.VARBINARY, Integer.MAX_VALUE, true, null, false, false, 0},
            {"char", Types.CHAR, Integer.MAX_VALUE, true, "length", false, false, 0},
            {"numeric", Types.NUMERIC, 38, false, "precision,scale", true, false, 38},
            {"double precision", Types.DOUBLE, 17, false, null, true, false, 0},
            {"text", Types.VARCHAR, Integer.MAX_VALUE, true, null, false, false, 0},
            {"varchar", Types.VARCHAR, Integer.MAX_VALUE, true, "length", false, false, 0},
            {"boolean", Types.BOOLEAN, 1, false, null, false, false, 0},
            {"date", Types.DATE, 10, true, null, false, false, 0},
            {"time", Types.TIME, 15, true, null, false, false, 6},
            {"timestamp", Types.TIMESTAMP, 26, true, null, false, false, 6},
            {"interval", Types.OTHER, 49, true, null, false, false, 6},
            {"json", Types.OTHER, Integer.MAX_VALUE, true, null, false, false, 0},
            {"jsonb", Types.OTHER, Integer.MAX_VALUE, true, null, false, false, 0},
            {"uuid", Types.OTHER, 36, true, null, false, false, 0},
            {"inet", Types.OTHER, 43, true, null, false, false, 0},
            {"cidr", Types.OTHER, 43, true, null, false, false, 0},
            {"macaddr", Types.OTHER, 17, true, null, false, false, 0},
            {"xml", Types.SQLXML, Integer.MAX_VALUE, true, null, false, false, 0},
            {"timetz", Types.TIME_WITH_TIMEZONE, 21, true, null, false, false, 6},
            {"timestamptz", Types.TIMESTAMP_WITH_TIMEZONE, 32, true, null, false, false, 6},
        };
        List<String[]> out = new ArrayList<>();
        for (Object[] t : types) {
            boolean quoted = (Boolean) t[3];
            boolean numeric = (Boolean) t[5];
            boolean text = (Integer) t[1] == Types.VARCHAR || (Integer) t[1] == Types.CHAR;
            out.add(new String[] {
                (String) t[0], t[1].toString(), t[2].toString(), quoted ? "'" : null, quoted ? "'" : null,
                (String) t[4], Integer.toString(typeNullable), Boolean.toString(text),
                Integer.toString(typeSearchable), Boolean.toString(!numeric), "false", t[6].toString(),
                null, "0", t[7].toString(), null, null, numeric ? "10" : null,
            });
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
        String[] cols = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "KEY_SEQ", "PK_NAME",
        };
        // Collect the PRIMARY KEY constraint names (per table) from table_constraints, then expand
        // their member columns from key_column_usage. Keyed by schema+table+constraint so two tables
        // that reuse a constraint name (also across schemas) do not bleed into each other.
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        java.util.Set<String> pkConstraints = new java.util.HashSet<>();
        for (String[] r : query("SELECT table_schema, table_name, constraint_name, constraint_type "
                + "FROM information_schema.table_constraints")) {
            if (!"PRIMARY KEY".equalsIgnoreCase(r[3])) {
                continue;
            }
            if (!nameMatches(schema, r[0]) || !nameMatches(table, r[1])) {
                continue;
            }
            pkConstraints.add(r[0] + "\u0000" + r[1] + "\u0000" + r[2]);
        }
        // JDBC orders getPrimaryKeys rows by COLUMN_NAME (KEY_SEQ still carries the key position).
        for (String[] r : query("SELECT table_catalog, table_schema, table_name, constraint_name, "
                + "column_name, ordinal_position FROM information_schema.key_column_usage "
                + "ORDER BY column_name")) {
            if (!nameMatches(schema, r[1]) || !nameMatches(table, r[2])) {
                continue;
            }
            if (!pkConstraints.contains(r[1] + "\u0000" + r[2] + "\u0000" + r[3])) {
                continue;
            }
            // KEY_SEQ = ordinal_position, PK_NAME = constraint_name.
            out.add(new String[] {r[0], r[1], r[2], r[4], r[5], r[3]});
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getImportedKeys(String catalog, String schema, String table) throws SQLException {
        // Ordered by the referenced table, then KEY_SEQ (JDBC).
        if (!catalogMatches(catalog)) {
            return rows(FK_COLUMNS, new ArrayList<>());
        }
        return foreignKeys(null, null, schema, table, "pk");
    }

    @Override
    public ResultSet getExportedKeys(String catalog, String schema, String table) throws SQLException {
        // Ordered by the referencing table, then KEY_SEQ (JDBC).
        if (!catalogMatches(catalog)) {
            return rows(FK_COLUMNS, new ArrayList<>());
        }
        return foreignKeys(schema, table, null, null, "fk");
    }

    @Override
    public ResultSet getCrossReference(String pc, String ps, String pt, String fc, String fs,
            String ft) throws SQLException {
        if (!catalogMatches(pc) || !catalogMatches(fc)) {
            return rows(FK_COLUMNS, new ArrayList<>());
        }
        return foreignKeys(ps, pt, fs, ft, "fk");
    }

    private static final String[] FK_COLUMNS = {
        "PKTABLE_CAT", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_CAT",
        "FKTABLE_SCHEM", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "UPDATE_RULE",
        "DELETE_RULE", "FK_NAME", "PK_NAME", "DEFERRABILITY",
    };

    private static String rule(String r) {
        if (r == null) {
            return Integer.toString(importedKeyNoAction);
        }
        switch (r.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "CASCADE":
                return Integer.toString(importedKeyCascade);
            case "SET NULL":
                return Integer.toString(importedKeySetNull);
            case "SET DEFAULT":
                return Integer.toString(importedKeySetDefault);
            case "RESTRICT":
                return Integer.toString(importedKeyRestrict);
            default:
                return Integer.toString(importedKeyNoAction);
        }
    }

    /**
     * Foreign keys, built from {@code referential_constraints} (which names the referenced
     * PRIMARY KEY / UNIQUE constraint) and {@code key_column_usage} (the columns of both). The n-th
     * referencing column pairs with the n-th column of the referenced constraint.
     *
     * @param pkSchema only keys pointing at a table in this schema (null: any)
     * @param pkTable only keys pointing at this table (null or "%": any)
     * @param fkSchema only keys declared on a table in this schema (null: any)
     * @param fkTable only keys declared on this table (null or "%": any)
     * @param orderBy {@code "pk"} sorts by the referenced table, {@code "fk"} by the referencing one
     */
    private ResultSet foreignKeys(String pkSchema, String pkTable, String fkSchema, String fkTable,
            String orderBy) throws SQLException {
        // constraint (schema + name) -> its columns in ordinal order, plus the owning table
        java.util.Map<String, List<String[]>> keyColumns = new java.util.HashMap<>();
        for (String[] r : query("SELECT constraint_schema, constraint_name, table_catalog, table_schema, "
                + "table_name, column_name, ordinal_position FROM information_schema.key_column_usage "
                + "ORDER BY constraint_schema, constraint_name, ordinal_position")) {
            keyColumns.computeIfAbsent(r[0] + "\u0000" + r[1], k -> new ArrayList<>()).add(r);
        }
        List<String[]> out = new ArrayList<>();
        List<String[]> constraints;
        try {
            constraints = query("SELECT constraint_schema, constraint_name, unique_constraint_schema, "
                    + "unique_constraint_name, update_rule, delete_rule FROM information_schema.referential_constraints");
        } catch (SQLException e) {
            if (!"42P01".equals(e.getSQLState())) {
                throw e;
            }
            // An older server without the view: report no foreign keys, as the driver always did.
            return rows(FK_COLUMNS, out);
        }
        for (String[] rc : constraints) {
            List<String[]> fkCols = keyColumns.get(rc[0] + "\u0000" + rc[1]);
            List<String[]> pkCols = keyColumns.get(rc[2] + "\u0000" + rc[3]);
            if (fkCols == null || pkCols == null) {
                continue;
            }
            String[] fkOwner = fkCols.get(0);
            String[] pkOwner = pkCols.get(0);
            if (!nameMatches(fkSchema, fkOwner[3]) || !nameMatches(fkTable, fkOwner[4])
                    || !nameMatches(pkSchema, pkOwner[3]) || !nameMatches(pkTable, pkOwner[4])) {
                continue;
            }
            for (int i = 0; i < fkCols.size() && i < pkCols.size(); i++) {
                String[] f = fkCols.get(i);
                String[] k = pkCols.get(i);
                out.add(new String[] {
                    k[2], k[3], k[4], k[5], f[2], f[3], f[4], f[5], Integer.toString(i + 1),
                    rule(rc[4]), rule(rc[5]), rc[1], rc[3], Integer.toString(importedKeyNotDeferrable),
                });
            }
        }
        int table = "pk".equals(orderBy) ? 2 : 6;
        out.sort(java.util.Comparator
                .comparing((String[] r) -> r[table - 1] == null ? "" : r[table - 1])
                .thenComparing(r -> r[table] == null ? "" : r[table])
                .thenComparing(r -> r[11])
                .thenComparingInt(r -> Integer.parseInt(r[8])));
        return rows(FK_COLUMNS, out);
    }

    @Override
    public ResultSet getIndexInfo(String catalog, String schema, String table, boolean unique,
            boolean approximate) throws SQLException {
        String[] cols = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "NON_UNIQUE", "INDEX_QUALIFIER", "INDEX_NAME",
            "TYPE", "ORDINAL_POSITION", "COLUMN_NAME", "ASC_OR_DESC", "CARDINALITY", "PAGES",
            "FILTER_CONDITION",
        };
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        // JDBC orders getIndexInfo rows by NON_UNIQUE, TYPE, INDEX_NAME, ORDINAL_POSITION. TYPE is a
        // constant here (tableIndexOther), so non_unique, index_name, seq_in_index suffices.
        for (String[] r : query("SELECT table_catalog, table_schema, table_name, non_unique, "
                + "index_name, seq_in_index, column_name FROM information_schema.statistics "
                + "ORDER BY non_unique, index_name, seq_in_index")) {
            if (!nameMatches(schema, r[1]) || !nameMatches(table, r[2])) {
                continue;
            }
            boolean nonUnique = r[3] != null && !"0".equals(r[3].trim());
            // When the caller asks for unique indexes only, drop the non-unique ones.
            if (unique && nonUnique) {
                continue;
            }
            out.add(new String[] {
                r[0], r[1], r[2], nonUnique ? "true" : "false", null, r[4],
                Integer.toString(tableIndexOther), r[5], r[6], "A", null, null, null,
            });
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getProcedures(String catalog, String schemaPattern, String procedureNamePattern)
            throws SQLException {
        String[] cols = {
            "PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "RESERVED1", "RESERVED2",
            "RESERVED3", "REMARKS", "PROCEDURE_TYPE", "SPECIFIC_NAME",
        };
        // Functions and procedures alike, as JDBC lists them here: a function returns a result.
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        for (String[] r : routines(schemaPattern, procedureNamePattern)) {
            int type = "FUNCTION".equalsIgnoreCase(r[3]) ? procedureReturnsResult : procedureNoResult;
            out.add(new String[] {r[0], r[1], r[2], null, null, null, null, Integer.toString(type), r[2]});
        }
        return rows(cols, out);
    }

    /**
     * {@code information_schema.routines}: catalog, schema, name and type ({@code FUNCTION} or
     * {@code PROCEDURE}) of the routines matching the patterns. Their parameters come from
     * {@link #routineParameters}.
     */
    private List<String[]> routines(String schemaPattern, String namePattern) throws SQLException {
        List<String[]> out = new ArrayList<>();
        for (String[] r : query("SELECT routine_catalog, routine_schema, routine_name, routine_type "
                + "FROM information_schema.routines ORDER BY routine_schema, routine_name")) {
            if ((schemaPattern == null || likeMatches(schemaPattern, r[1])) && likeMatches(namePattern, r[2])) {
                out.add(r);
            }
        }
        return out;
    }

    /**
     * One routine's parameters as NusaDB's own catalogs record them: {@code nusadb_functions}
     * (name, param_count, param_names, ..., return_type) and {@code nusadb_procedures} (name,
     * param_count, out_params, param_names, ...). Each entry is {routine name, kind, comma-separated
     * parameter names, return type or null}. The catalogs keep parameter names, not parameter types.
     */
    private List<String[]> routineParameters() throws SQLException {
        List<String[]> out = new ArrayList<>();
        for (String[] r : optionalQuery("SELECT name, param_names, return_type FROM nusadb_functions")) {
            out.add(new String[] {r[0], "FUNCTION", r[1], r[2]});
        }
        for (String[] r : optionalQuery("SELECT name, param_names FROM nusadb_procedures")) {
            out.add(new String[] {r[0], "PROCEDURE", r[1], null});
        }
        return out;
    }

    /**
     * Rows for getProcedureColumns / getFunctionColumns: for each matching routine its return value
     * (functions) and then its parameters in order. A parameter's type is not in the catalog, so it
     * is reported as {@link Types#OTHER} with type name {@code unknown}.
     */
    private List<String[]> routineColumns(String schemaPattern, String namePattern, String columnPattern,
            boolean functionsOnly, int returnKind, int inKind, int nullableUnknown) throws SQLException {
        Map<String, String[]> params = new HashMap<>();
        for (String[] p : routineParameters()) {
            params.put(key(p[1], p[0]), p);
        }
        List<String[]> out = new ArrayList<>();
        for (String[] routine : routines(schemaPattern, namePattern)) {
            String kind = routine[3] == null ? "" : routine[3].toUpperCase(java.util.Locale.ROOT);
            if (functionsOnly && !"FUNCTION".equals(kind)) {
                continue;
            }
            String[] p = params.get(key(kind, routine[2]));
            if (p == null) {
                continue;
            }
            if (p[3] != null && likeMatches(columnPattern, "")) {
                String returnType = p[3].toLowerCase(java.util.Locale.ROOT);
                out.add(new String[] {routine[0], routine[1], routine[2], "", Integer.toString(returnKind),
                    Integer.toString(sqlType(returnType)), returnType, "0", routine[2],
                    Integer.toString(nullableUnknown)});
            }
            String names = p[2] == null ? "" : p[2].trim();
            if (names.isEmpty()) {
                continue;
            }
            int position = 0;
            for (String name : names.split(",")) {
                position++;
                name = name.trim();
                if (!likeMatches(columnPattern, name)) {
                    continue;
                }
                out.add(new String[] {routine[0], routine[1], routine[2], name, Integer.toString(inKind),
                    Integer.toString(Types.OTHER), "unknown", Integer.toString(position), routine[2],
                    Integer.toString(nullableUnknown)});
            }
        }
        return out;
    }

    @Override
    public ResultSet getProcedureColumns(String catalog, String schemaPattern,
            String procedureNamePattern, String columnNamePattern) throws SQLException {
        String[] cols = {
            "PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "COLUMN_NAME", "COLUMN_TYPE",
            "DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE", "REMARKS",
            "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION",
            "IS_NULLABLE", "SPECIFIC_NAME",
        };
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        for (String[] r : routineColumns(schemaPattern, procedureNamePattern, columnNamePattern, false,
                procedureColumnReturn, procedureColumnIn, procedureNullableUnknown)) {
            out.add(new String[] {r[0], r[1], r[2], r[3], r[4], r[5], r[6], null, null, null, null, r[9], null,
                null, null, null, null, r[7], "", r[8]});
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getFunctions(String catalog, String schemaPattern, String functionNamePattern)
            throws SQLException {
        String[] cols = {
            "FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "REMARKS", "FUNCTION_TYPE",
            "SPECIFIC_NAME",
        };
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        for (String[] r : routines(schemaPattern, functionNamePattern)) {
            if ("FUNCTION".equalsIgnoreCase(r[3])) {
                out.add(new String[] {r[0], r[1], r[2], null, Integer.toString(functionNoTable), r[2]});
            }
        }
        return rows(cols, out);
    }

    @Override
    public ResultSet getFunctionColumns(String catalog, String schemaPattern,
            String functionNamePattern, String columnNamePattern) throws SQLException {
        String[] cols = {
            "FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "COLUMN_NAME", "COLUMN_TYPE",
            "DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE", "REMARKS",
            "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME",
        };
        List<String[]> out = new ArrayList<>();
        if (!catalogMatches(catalog)) {
            return rows(cols, out);
        }
        for (String[] r : routineColumns(schemaPattern, functionNamePattern, columnNamePattern, true,
                functionReturn, functionColumnIn, functionNullableUnknown)) {
            out.add(new String[] {r[0], r[1], r[2], r[3], r[4], r[5], r[6], null, null, null, null, r[9], null,
                null, r[7], "", r[8]});
        }
        return rows(cols, out);
    }

    /**
     * The primary key columns: they identify a row for as long as the session lasts. A table
     * without a primary key has no best row identifier.
     */
    @Override
    public ResultSet getBestRowIdentifier(String catalog, String schema, String table, int scope,
            boolean nullable) throws SQLException {
        String[] cols = {
            "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH",
            "DECIMAL_DIGITS", "PSEUDO_COLUMN",
        };
        List<String> keys = new ArrayList<>();
        try (ResultSet pk = getPrimaryKeys(catalog, schema, table)) {
            while (pk.next()) {
                if (schema == null || schema.equals(pk.getString("TABLE_SCHEM"))) {
                    keys.add(pk.getString("COLUMN_NAME"));
                }
            }
        }
        List<String[]> out = new ArrayList<>();
        if (!keys.isEmpty()) {
            try (ResultSet c = getColumns(catalog, schema, table, null)) {
                while (c.next()) {
                    if (table.equals(c.getString("TABLE_NAME")) && keys.contains(c.getString("COLUMN_NAME"))) {
                        out.add(new String[] {
                            Integer.toString(bestRowSession), c.getString("COLUMN_NAME"), c.getString("DATA_TYPE"),
                            c.getString("TYPE_NAME"), c.getString("COLUMN_SIZE"), null, c.getString("DECIMAL_DIGITS"),
                            Integer.toString(bestRowNotPseudo),
                        });
                    }
                }
            }
        }
        return rows(cols, out);
    }

    /** No column changes on its own when a row is updated (there is no row version column). */
    @Override
    public ResultSet getVersionColumns(String catalog, String schema, String table)
            throws SQLException {
        return empty(new String[] {
            "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH",
            "DECIMAL_DIGITS", "PSEUDO_COLUMN",
        });
    }

    /**
     * The privileges granted on a table's columns. The server grants on whole tables, so every
     * column carries the table's SELECT, INSERT, UPDATE and REFERENCES grants.
     */
    @Override
    public ResultSet getColumnPrivileges(String catalog, String schema, String table,
            String columnNamePattern) throws SQLException {
        String[] cols = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "GRANTOR", "GRANTEE",
            "PRIVILEGE", "IS_GRANTABLE",
        };
        List<String[]> grants = tableGrants(schema, table, false);
        List<String[]> out = new ArrayList<>();
        try (ResultSet c = getColumns(catalog, schema, table, columnNamePattern)) {
            while (c.next()) {
                if (table != null && !table.equals(c.getString("TABLE_NAME"))) {
                    continue;
                }
                for (String[] g : grants) {
                    if (g[2].equals(c.getString("TABLE_NAME")) && g[1].equals(c.getString("TABLE_SCHEM"))
                            && COLUMN_PRIVILEGES.contains(g[5])) {
                        out.add(new String[] {g[0], g[1], g[2], c.getString("COLUMN_NAME"), g[3], g[4], g[5], g[6]});
                    }
                }
            }
        }
        out.sort(java.util.Comparator.<String[], String>comparing(r -> r[3]).thenComparing(r -> r[6]));
        return rows(cols, out);
    }

    private static final java.util.Set<String> COLUMN_PRIVILEGES =
            java.util.Set.of("SELECT", "INSERT", "UPDATE", "REFERENCES");

    @Override
    public ResultSet getTablePrivileges(String catalog, String schemaPattern, String tableNamePattern)
            throws SQLException {
        String[] cols = {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "GRANTOR", "GRANTEE", "PRIVILEGE",
            "IS_GRANTABLE",
        };
        if (!catalogMatches(catalog)) {
            return rows(cols, new ArrayList<>());
        }
        return rows(cols, tableGrants(schemaPattern, tableNamePattern, true));
    }

    /**
     * Rows of {@code information_schema.table_privileges} as {TABLE_CAT, TABLE_SCHEM, TABLE_NAME,
     * GRANTOR, GRANTEE, PRIVILEGE, IS_GRANTABLE}, ordered as JDBC asks; names are LIKE patterns
     * when {@code patterns}, else exact.
     */
    private List<String[]> tableGrants(String schema, String table, boolean patterns) throws SQLException {
        List<String[]> out = new ArrayList<>();
        for (String[] r : query("SELECT table_catalog, table_schema, table_name, grantor, grantee, "
                + "privilege_type, is_grantable FROM information_schema.table_privileges "
                + "ORDER BY table_schema, table_name, privilege_type")) {
            if (schema != null && !(patterns ? likeMatches(schema, r[1]) : schema.equals(r[1]))) {
                continue;
            }
            if (table != null && !(patterns ? likeMatches(table, r[2]) : table.equals(r[2]))) {
                continue;
            }
            out.add(r);
        }
        return out;
    }

    @Override
    public ResultSet getUDTs(String catalog, String schemaPattern, String typeNamePattern,
            int[] types) throws SQLException {
        return empty(new String[] {
            "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "CLASS_NAME", "DATA_TYPE", "REMARKS", "BASE_TYPE",
        });
    }

    @Override
    public ResultSet getSuperTypes(String catalog, String schemaPattern, String typeNamePattern)
            throws SQLException {
        return empty(new String[] {
            "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "SUPERTYPE_CAT", "SUPERTYPE_SCHEM",
            "SUPERTYPE_NAME",
        });
    }

    @Override
    public ResultSet getSuperTables(String catalog, String schemaPattern, String tableNamePattern)
            throws SQLException {
        return empty(new String[] {"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "SUPERTABLE_NAME"});
    }

    @Override
    public ResultSet getAttributes(String catalog, String schemaPattern, String typeNamePattern,
            String attributeNamePattern) throws SQLException {
        return empty(new String[] {
            "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "ATTR_NAME", "DATA_TYPE", "ATTR_TYPE_NAME",
            "ATTR_SIZE", "DECIMAL_DIGITS", "NUM_PREC_RADIX", "NULLABLE", "REMARKS", "ATTR_DEF",
            "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION",
            "IS_NULLABLE", "SCOPE_CATALOG", "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE",
        });
    }

    @Override
    public ResultSet getClientInfoProperties() throws SQLException {
        // The one property setClientInfo keeps (by the driver; see NusaConnection#setClientInfo).
        List<String[]> out = new ArrayList<>();
        out.add(new String[] {"ApplicationName", Integer.toString(Integer.MAX_VALUE), "",
                "The name of the application using the connection (kept by the driver, no length limit)"});
        return rows(new String[] {"NAME", "MAX_LEN", "DEFAULT_VALUE", "DESCRIPTION"}, out);
    }

    @Override
    public ResultSet getPseudoColumns(String catalog, String schemaPattern, String tableNamePattern,
            String columnNamePattern) throws SQLException {
        return empty(new String[] {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE", "COLUMN_SIZE",
            "DECIMAL_DIGITS", "NUM_PREC_RADIX", "COLUMN_USAGE", "REMARKS", "CHAR_OCTET_LENGTH",
            "IS_NULLABLE",
        });
    }

    /**
     * A minimal SQL `LIKE` matcher for the metadata name patterns: `%` (any run) and `_` (any one)
     * wildcards, with `\` as the search-string escape ({@link #getSearchStringEscape()}) so `\_`,
     * `\%`, and `\\` match a literal `_`, `%`, and `\`.
     */
    private static boolean likeMatches(String pattern, String value) {
        if (pattern == null || "%".equals(pattern)) {
            return true;
        }
        if (value == null) {
            return false;
        }
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\' && i + 1 < pattern.length()) {
                // Escaped: the next character is a literal, not a wildcard.
                regex.append(java.util.regex.Pattern.quote(String.valueOf(pattern.charAt(i + 1))));
                i++;
            } else if (c == '%') {
                regex.append(".*");
            } else if (c == '_') {
                regex.append('.');
            } else {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(c)));
            }
        }
        return value.matches(regex.toString());
    }

    // --- Capability flags ---------------------------------------------------

    @Override
    public boolean isReadOnly() {
        return false;
    }

    @Override
    public boolean supportsTransactions() {
        return true;
    }

    /** The isolation a new session starts with (the server's configured default). */
    @Override
    public int getDefaultTransactionIsolation() throws SQLException {
        List<String[]> r = query("SHOW default_transaction_isolation");
        String level = r.isEmpty() || r.get(0)[0] == null ? "" : r.get(0)[0].trim().toLowerCase(java.util.Locale.ROOT);
        switch (level) {
            case "read uncommitted":
                return Connection.TRANSACTION_READ_UNCOMMITTED;
            case "repeatable read":
                return Connection.TRANSACTION_REPEATABLE_READ;
            case "serializable":
                return Connection.TRANSACTION_SERIALIZABLE;
            default:
                return Connection.TRANSACTION_READ_COMMITTED;
        }
    }

    @Override
    public boolean supportsTransactionIsolationLevel(int level) {
        return level == Connection.TRANSACTION_READ_UNCOMMITTED
                || level == Connection.TRANSACTION_READ_COMMITTED
                || level == Connection.TRANSACTION_REPEATABLE_READ
                || level == Connection.TRANSACTION_SERIALIZABLE;
    }

    @Override
    public boolean supportsResultSetType(int type) {
        return type == ResultSet.TYPE_FORWARD_ONLY || type == ResultSet.TYPE_SCROLL_INSENSITIVE;
    }

    @Override
    public boolean supportsResultSetConcurrency(int type, int concurrency) {
        return supportsResultSetType(type)
                && (concurrency == ResultSet.CONCUR_READ_ONLY || concurrency == ResultSet.CONCUR_UPDATABLE);
    }

    @Override
    public boolean supportsResultSetHoldability(int holdability) {
        return holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getResultSetHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public boolean supportsAlterTableWithAddColumn() {
        return true;
    }

    @Override
    public boolean supportsAlterTableWithDropColumn() {
        return true;
    }

    @Override
    public boolean supportsColumnAliasing() {
        return true;
    }

    @Override
    public boolean supportsTableCorrelationNames() {
        return true;
    }

    @Override
    public boolean supportsExpressionsInOrderBy() {
        return true;
    }

    @Override
    public boolean supportsOrderByUnrelated() {
        return true;
    }

    @Override
    public boolean supportsGroupBy() {
        return true;
    }

    @Override
    public boolean supportsGroupByUnrelated() {
        return true;
    }

    @Override
    public boolean supportsGroupByBeyondSelect() {
        return true;
    }

    @Override
    public boolean supportsLikeEscapeClause() {
        return true;
    }

    @Override
    public boolean supportsMultipleResultSets() {
        // one execute of several statements returns one result per statement (getMoreResults)
        return true;
    }

    @Override
    public boolean supportsMultipleTransactions() {
        return true;
    }

    @Override
    public boolean supportsNonNullableColumns() {
        return true;
    }

    @Override
    public boolean supportsMinimumSQLGrammar() {
        return true;
    }

    @Override
    public boolean supportsCoreSQLGrammar() {
        return true;
    }

    @Override
    public boolean supportsExtendedSQLGrammar() {
        return false;
    }

    @Override
    public boolean supportsANSI92EntryLevelSQL() {
        return true;
    }

    @Override
    public boolean supportsANSI92IntermediateSQL() {
        return false;
    }

    @Override
    public boolean supportsANSI92FullSQL() {
        return false;
    }

    @Override
    public boolean supportsIntegrityEnhancementFacility() {
        return false;
    }

    @Override
    public boolean supportsOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsFullOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsLimitedOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsSchemasInDataManipulation() {
        // SELECT/INSERT/UPDATE/DELETE take schema.table
        return true;
    }

    @Override
    public boolean supportsSchemasInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsSchemasInTableDefinitions() {
        // CREATE TABLE schema.table
        return true;
    }

    @Override
    public boolean supportsSchemasInIndexDefinitions() {
        // CREATE INDEX .. ON schema.table
        return true;
    }

    @Override
    public boolean supportsSchemasInPrivilegeDefinitions() {
        // GRANT .. ON schema.table
        return true;
    }

    @Override
    public boolean supportsCatalogsInDataManipulation() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInTableDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInIndexDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean isCatalogAtStart() {
        return true;
    }

    @Override
    public boolean supportsPositionedDelete() {
        return false;
    }

    @Override
    public boolean supportsPositionedUpdate() {
        return false;
    }

    @Override
    public boolean supportsSelectForUpdate() {
        return true;
    }

    @Override
    public boolean supportsStoredProcedures() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInComparisons() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInExists() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInIns() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInQuantifieds() {
        return true;
    }

    @Override
    public boolean supportsCorrelatedSubqueries() {
        return true;
    }

    @Override
    public boolean supportsUnion() {
        return true;
    }

    @Override
    public boolean supportsUnionAll() {
        return true;
    }

    @Override
    public boolean supportsOpenCursorsAcrossCommit() {
        return false;
    }

    @Override
    public boolean supportsOpenCursorsAcrossRollback() {
        return false;
    }

    @Override
    public boolean supportsOpenStatementsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenStatementsAcrossRollback() {
        return true;
    }

    @Override
    public boolean supportsStoredFunctionsUsingCallSyntax() {
        return true;
    }

    @Override
    public boolean supportsSavepoints() {
        return true;
    }

    @Override
    public boolean supportsNamedParameters() {
        return false;
    }

    @Override
    public boolean supportsMultipleOpenResults() {
        return false;
    }

    @Override
    public boolean supportsGetGeneratedKeys() {
        return true;
    }

    @Override
    public boolean supportsBatchUpdates() {
        return true;
    }

    @Override
    public boolean supportsStatementPooling() {
        return false;
    }

    @Override
    public boolean autoCommitFailureClosesAllResultSets() {
        return false;
    }

    @Override
    public boolean generatedKeyAlwaysReturned() {
        return false;
    }

    @Override
    public boolean locatorsUpdateCopy() {
        return false;
    }

    @Override
    public RowIdLifetime getRowIdLifetime() {
        return RowIdLifetime.ROWID_UNSUPPORTED;
    }

    @Override
    public boolean allProceduresAreCallable() {
        return false;
    }

    @Override
    public boolean allTablesAreSelectable() {
        return true;
    }

    @Override
    public boolean nullsAreSortedHigh() {
        return false;
    }

    @Override
    public boolean nullsAreSortedLow() {
        return true;
    }

    @Override
    public boolean nullsAreSortedAtStart() {
        return false;
    }

    @Override
    public boolean nullsAreSortedAtEnd() {
        return false;
    }

    @Override
    public boolean usesLocalFiles() {
        return false;
    }

    @Override
    public boolean usesLocalFilePerTable() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesUpperCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseIdentifiers() {
        return true;
    }

    @Override
    public boolean storesMixedCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public boolean storesUpperCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesMixedCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public boolean supportsConvert() {
        return false;
    }

    @Override
    public boolean supportsConvert(int fromType, int toType) {
        return false;
    }

    @Override
    public boolean supportsDifferentTableCorrelationNames() {
        return false;
    }

    @Override
    public boolean nullPlusNonNullIsNull() {
        return true;
    }

    @Override
    public boolean supportsDataDefinitionAndDataManipulationTransactions() {
        return true;
    }

    @Override
    public boolean supportsDataManipulationTransactionsOnly() {
        return false;
    }

    @Override
    public boolean dataDefinitionCausesTransactionCommit() {
        return false;
    }

    @Override
    public boolean dataDefinitionIgnoredInTransactions() {
        return false;
    }

    @Override
    public boolean ownUpdatesAreVisible(int type) {
        return supportsResultSetType(type);
    }

    @Override
    public boolean ownDeletesAreVisible(int type) {
        return supportsResultSetType(type);
    }

    @Override
    public boolean ownInsertsAreVisible(int type) {
        return supportsResultSetType(type);
    }

    @Override
    public boolean othersUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean updatesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean deletesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean insertsAreDetected(int type) {
        return false;
    }

    // --- Limits (0 = no limit / unknown) -----------------------------------

    @Override
    public int getMaxBinaryLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxCharLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxColumnNameLength() {
        return 0;
    }

    @Override
    public int getMaxColumnsInGroupBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInIndex() {
        return 0;
    }

    @Override
    public int getMaxColumnsInOrderBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInSelect() {
        return 0;
    }

    @Override
    public int getMaxColumnsInTable() {
        return 0;
    }

    @Override
    public int getMaxConnections() {
        return 0;
    }

    @Override
    public int getMaxCursorNameLength() {
        return 0;
    }

    @Override
    public int getMaxIndexLength() {
        return 0;
    }

    @Override
    public int getMaxSchemaNameLength() {
        return 0;
    }

    @Override
    public int getMaxProcedureNameLength() {
        return 0;
    }

    @Override
    public int getMaxCatalogNameLength() {
        return 0;
    }

    @Override
    public int getMaxRowSize() {
        return 0;
    }

    @Override
    public boolean doesMaxRowSizeIncludeBlobs() {
        return false;
    }

    @Override
    public int getMaxStatementLength() {
        return 0;
    }

    @Override
    public int getMaxStatements() {
        return 0;
    }

    @Override
    public int getMaxTableNameLength() {
        return 0;
    }

    @Override
    public int getMaxTablesInSelect() {
        return 0;
    }

    @Override
    public int getMaxUserNameLength() {
        return 0;
    }

    // --- Wrapper ------------------------------------------------------------

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("nusadb: not a wrapper for " + iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
