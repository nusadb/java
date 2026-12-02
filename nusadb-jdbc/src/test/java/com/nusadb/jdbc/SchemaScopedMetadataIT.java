package com.nusadb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusadb.testing.NusaTestServer;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Metadata calls narrowed by catalog and schema, with the argument shapes a GUI tool uses: DBeaver's
 * generic provider passes the schema to every call and {@code "%"} as the table to getPrimaryKeys /
 * getIndexInfo / getImportedKeys when it loads a whole schema. Two schemas each hold a table called
 * {@code items}, so a call that ignores the schema mixes their columns and keys.
 */
class SchemaScopedMetadataIT {

    private static final String S = "scoped_meta_it";

    private static void fixture(Statement st) throws SQLException {
        st.execute("DROP TABLE IF EXISTS " + S + ".orders");
        st.execute("DROP TABLE IF EXISTS " + S + ".items");
        st.execute("DROP TABLE IF EXISTS public.items");
        try {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + S);
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "the test user may not create a schema: " + e.getMessage());
        }
        st.execute("CREATE TABLE public.items (id INT NOT NULL, title TEXT, PRIMARY KEY (id))");
        st.execute("CREATE TABLE " + S + ".items (sku TEXT NOT NULL, qty INT, PRIMARY KEY (sku))");
        st.execute("CREATE INDEX scoped_qty_idx ON " + S + ".items (qty)");
        st.execute("CREATE TABLE " + S + ".orders (oid INT NOT NULL, sku TEXT REFERENCES " + S
                + ".items (sku), PRIMARY KEY (oid))");
    }

    private static List<String> rows(ResultSet rs, String... cols) throws SQLException {
        List<String> out = new ArrayList<>();
        try (rs) {
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (String c : cols) {
                    if (sb.length() > 0) {
                        sb.append('.');
                    }
                    sb.append(rs.getString(c));
                }
                out.add(sb.toString());
            }
        }
        Collections.sort(out);
        return out;
    }

    @Test
    void onlyTheConnectedDatabaseIsACatalog() throws SQLException {
        try (Connection c = NusaTestServer.get().connect()) {
            DatabaseMetaData md = c.getMetaData();
            String db = c.getCatalog();
            assertEquals(List.of(db), rows(md.getCatalogs(), "TABLE_CAT"));
            // Any other database cannot be read on this connection: its metadata is empty ...
            assertEquals(List.of(), rows(md.getSchemas("no_such_db_it", "%"), "TABLE_SCHEM"));
            assertEquals(List.of(), rows(md.getTables("no_such_db_it", null, "%", null), "TABLE_NAME"));
            assertEquals(List.of(), rows(md.getColumns("no_such_db_it", null, "%", "%"), "COLUMN_NAME"));
            // ... and switching to it is refused rather than silently ignored.
            assertThrows(SQLFeatureNotSupportedException.class, () -> c.setCatalog("no_such_db_it"));
            assertEquals(db, c.getCatalog());
            c.setCatalog(db);
            c.setCatalog(null);
            // The connected database's own name selects it.
            assertTrue(!rows(md.getSchemas(db, "%"), "TABLE_SCHEM").isEmpty());
        }
    }

    /**
     * Needs no privilege beyond creating tables, so it runs for any test user: everything lives in
     * the default schema, and naming another schema must narrow every call to nothing.
     */
    @Test
    void everyCallIsNarrowedBySchemaAndTakesAPercentTable() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS scoped_child_it");
            st.execute("DROP TABLE IF EXISTS scoped_parent_it");
            st.execute("CREATE TABLE scoped_parent_it (id INT NOT NULL, PRIMARY KEY (id))");
            st.execute("CREATE TABLE scoped_child_it (cid INT NOT NULL, pid INT REFERENCES scoped_parent_it (id), "
                    + "PRIMARY KEY (cid))");
            st.execute("CREATE INDEX scoped_child_pid_idx ON scoped_child_it (pid)");
            DatabaseMetaData md = c.getMetaData();
            String home = c.getSchema();
            String none = "no_such_schema_it";

            assertEquals(List.of(), rows(md.getSchemas(null, none), "TABLE_SCHEM"));
            assertEquals(List.of(home), rows(md.getSchemas(null, home), "TABLE_SCHEM"));

            assertEquals(List.of(), rows(md.getTables(null, none, "scoped%", null), "TABLE_NAME"));
            assertEquals(List.of("scoped_child_it", "scoped_parent_it"),
                    rows(md.getTables(null, home, "scoped%", null), "TABLE_NAME"));
            assertEquals(List.of(), rows(md.getColumns(null, none, "scoped_parent_it", "%"), "COLUMN_NAME"));
            assertEquals(List.of("id"), rows(md.getColumns(null, home, "scoped_parent_it", "%"), "COLUMN_NAME"));

            assertEquals(List.of(), rows(md.getPrimaryKeys(null, none, "scoped_parent_it"), "COLUMN_NAME"));
            assertEquals(List.of("id"), rows(md.getPrimaryKeys(null, home, "scoped_parent_it"), "COLUMN_NAME"));
            // "%" as the table loads the keys of the whole schema in one call.
            List<String> pks = rows(md.getPrimaryKeys(null, home, "%"), "TABLE_NAME", "COLUMN_NAME");
            assertTrue(pks.contains("scoped_child_it.cid") && pks.contains("scoped_parent_it.id"), pks.toString());

            assertEquals(List.of(), rows(md.getIndexInfo(null, none, "scoped_child_it", false, true), "INDEX_NAME"));
            List<String> idx = rows(md.getIndexInfo(null, home, "%", false, true), "TABLE_NAME", "INDEX_NAME");
            assertTrue(idx.contains("scoped_child_it.scoped_child_pid_idx"), idx.toString());

            assertEquals(List.of(), rows(md.getImportedKeys(null, none, "scoped_child_it"), "FKTABLE_NAME"));
            assertEquals(List.of("scoped_child_it.pid"),
                    rows(md.getImportedKeys(null, home, "scoped_child_it"), "FKTABLE_NAME", "FKCOLUMN_NAME"));
            assertTrue(rows(md.getImportedKeys(null, home, "%"), "FKTABLE_NAME").contains("scoped_child_it"));
            assertEquals(List.of(), rows(md.getExportedKeys(null, none, "scoped_parent_it"), "FKTABLE_NAME"));
            assertEquals(List.of("scoped_child_it"), rows(md.getExportedKeys(null, home, "scoped_parent_it"), "FKTABLE_NAME"));
        }
    }

    @Test
    void schemasTablesAndColumnsStayInTheirSchema() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            fixture(st);
            DatabaseMetaData md = c.getMetaData();
            String db = c.getCatalog();
            assertEquals(List.of(S), rows(md.getSchemas(db, "scoped\\_meta%"), "TABLE_SCHEM"));
            assertEquals(List.of("public.items"),
                    rows(md.getTables(db, "public", "items", null), "TABLE_SCHEM", "TABLE_NAME"));
            assertEquals(List.of(S + ".items", S + ".orders"),
                    rows(md.getTables(db, S.replace("_", "\\_"), "%", null), "TABLE_SCHEM", "TABLE_NAME"));
            assertEquals(List.of("public.id", "public.title"),
                    rows(md.getColumns(null, "public", "items", "%"), "TABLE_SCHEM", "COLUMN_NAME"));
            assertEquals(List.of(S + ".qty", S + ".sku"),
                    rows(md.getColumns(null, S, "items", "%"), "TABLE_SCHEM", "COLUMN_NAME"));
            // No schema given: both tables, as before.
            List<String> all = rows(md.getTables(null, null, "items", null), "TABLE_SCHEM");
            assertTrue(all.contains("public") && all.contains(S), all.toString());
        }
    }

    @Test
    void keysAndIndexesStayInTheirSchemaAndAcceptAPercentTable() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            fixture(st);
            DatabaseMetaData md = c.getMetaData();
            assertEquals(List.of("public.id"), rows(md.getPrimaryKeys(null, "public", "items"), "TABLE_SCHEM", "COLUMN_NAME"));
            assertEquals(List.of(S + ".sku"), rows(md.getPrimaryKeys(null, S, "items"), "TABLE_SCHEM", "COLUMN_NAME"));
            assertEquals(List.of("items.sku", "orders.oid"), rows(md.getPrimaryKeys(null, S, "%"), "TABLE_NAME", "COLUMN_NAME"));

            List<String> idx = rows(md.getIndexInfo(null, S, "%", false, true), "TABLE_NAME", "INDEX_NAME");
            assertTrue(idx.contains("items.scoped_qty_idx"), idx.toString());
            List<String> pubIdx = rows(md.getIndexInfo(null, "public", "items", false, true), "INDEX_NAME");
            assertTrue(pubIdx.stream().noneMatch(n -> n.contains("scoped_qty_idx")), pubIdx.toString());

            assertEquals(List.of("orders.sku." + S + ".items"),
                    rows(md.getImportedKeys(null, S, "orders"), "FKTABLE_NAME", "FKCOLUMN_NAME", "PKTABLE_SCHEM", "PKTABLE_NAME"));
            assertEquals(List.of("orders"), rows(md.getImportedKeys(null, S, "%"), "FKTABLE_NAME"));
            assertEquals(List.of("orders"), rows(md.getExportedKeys(null, S, "items"), "FKTABLE_NAME"));
            assertEquals(List.of(), rows(md.getExportedKeys(null, "public", "items"), "FKTABLE_NAME"));
            assertEquals(List.of("orders"), rows(md.getCrossReference(null, S, "items", null, S, "orders"), "FKTABLE_NAME"));
            assertEquals(List.of(), rows(md.getCrossReference(null, "public", "items", null, S, "orders"), "FKTABLE_NAME"));
        }
    }
}
