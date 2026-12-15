package com.nusadb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusadb.testing.NusaTestServer;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Metadata read from NusaDB's own catalogs: comments (nusadb_comments), sequences,
 * materialized views (nusadb_matviews), enum column types (nusadb_enum_columns) and routine
 * parameters (nusadb_functions / nusadb_procedures).
 */
class CatalogMetadataIT {

    /** The nusadb_* system catalogs are superuser-only; the details they add need that access. */
    private static void assumeSystemCatalogs(Connection c) {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT name FROM nusadb_matviews")) {
            rs.next();
        } catch (SQLException e) {
            // 42P01: the catalog is made with the first materialized view; only a refusal (42501) skips
            Assumptions.assumeTrue(!"42501".equals(e.getSQLState()),
                    "the test user may not read the nusadb_* catalogs: " + e.getMessage());
        }
    }

    private static String one(ResultSet rs, String col) throws SQLException {
        try (rs) {
            return rs.next() ? rs.getString(col) : null;
        }
    }

    private static List<String> all(ResultSet rs, String col) throws SQLException {
        List<String> out = new ArrayList<>();
        try (rs) {
            while (rs.next()) {
                out.add(rs.getString(col));
            }
        }
        return out;
    }

    @Test
    void commentsAreRemarks() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS remarks_it");
            st.execute("CREATE TABLE remarks_it (id INT PRIMARY KEY, note TEXT)");
            st.execute("COMMENT ON TABLE remarks_it IS 'Satu baris per catatan'");
            st.execute("COMMENT ON COLUMN remarks_it.note IS 'Isi catatan'");
            DatabaseMetaData md = c.getMetaData();
            String home = c.getSchema();
            assertEquals("Satu baris per catatan", one(md.getTables(null, home, "remarks_it", null), "REMARKS"));
            assertEquals("Isi catatan", one(md.getColumns(null, home, "remarks_it", "note"), "REMARKS"));
            assertEquals(null, one(md.getColumns(null, home, "remarks_it", "id"), "REMARKS"));
        }
    }

    @Test
    void sequencesAndMaterializedViewsHaveTheirOwnTableType() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            assumeSystemCatalogs(c);
            st.execute("DROP MATERIALIZED VIEW IF EXISTS kinds_mv_it");
            st.execute("DROP TABLE IF EXISTS kinds_base_it");
            st.execute("DROP SEQUENCE IF EXISTS kinds_seq_it");
            st.execute("CREATE TABLE kinds_base_it (id INT)");
            st.execute("CREATE MATERIALIZED VIEW kinds_mv_it AS SELECT id FROM kinds_base_it");
            st.execute("CREATE SEQUENCE kinds_seq_it");
            DatabaseMetaData md = c.getMetaData();
            List<String> tableTypes = all(md.getTableTypes(), "TABLE_TYPE");
            assertTrue(tableTypes.containsAll(List.of("MATERIALIZED VIEW", "SEQUENCE", "TABLE", "VIEW")), tableTypes.toString());
            assertEquals("MATERIALIZED VIEW", one(md.getTables(null, "public", "kinds_mv_it", null), "TABLE_TYPE"));
            assertEquals("TABLE", one(md.getTables(null, "public", "kinds_base_it", null), "TABLE_TYPE"));
            assertEquals("SEQUENCE", one(md.getTables(null, "public", "kinds_seq_it", null), "TABLE_TYPE"));
            // a types filter keeps only the kinds asked for
            assertEquals(List.of("kinds_mv_it"),
                    all(md.getTables(null, "public", "kinds%", new String[] {"MATERIALIZED VIEW"}), "TABLE_NAME"));
            assertEquals(List.of("kinds_base_it"), all(md.getTables(null, "public", "kinds%", new String[] {"TABLE"}), "TABLE_NAME"));
            assertEquals(List.of("kinds_seq_it"), all(md.getTables(null, "public", "kinds%", new String[] {"SEQUENCE"}), "TABLE_NAME"));
        }
    }

    /** The server lists a view in information_schema.views only, not in information_schema.tables. */
    @Test
    void viewsAreListedWithTheirColumns() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP VIEW IF EXISTS listed_b_v_it");
            st.execute("DROP TABLE IF EXISTS listed_c_it");
            st.execute("DROP TABLE IF EXISTS listed_a_it");
            st.execute("CREATE TABLE listed_a_it (id INT, note TEXT)");
            st.execute("CREATE TABLE listed_c_it (id INT)");
            st.execute("CREATE VIEW listed_b_v_it AS SELECT id, note FROM listed_a_it");
            DatabaseMetaData md = c.getMetaData();
            String home = c.getSchema();

            try (ResultSet rs = md.getTables(null, home, "listed_b_v_it", null)) {
                assertTrue(rs.next(), "the view is listed");
                assertEquals(c.getCatalog(), rs.getString("TABLE_CAT"));
                assertEquals(home, rs.getString("TABLE_SCHEM"));
                assertEquals("VIEW", rs.getString("TABLE_TYPE"));
                assertFalse(rs.next(), "and listed once");
            }
            // sorted by name among the tables
            assertEquals(List.of("listed_a_it", "listed_b_v_it", "listed_c_it"),
                    all(md.getTables(null, home, "listed%", null), "TABLE_NAME"));
            assertEquals(List.of("listed_a_it", "listed_b_v_it", "listed_c_it"),
                    all(md.getTables(null, home, "listed%", new String[] {"TABLE", "VIEW"}), "TABLE_NAME"));
            // the type, schema, name and catalog arguments apply to views too
            assertEquals(List.of("listed_b_v_it"),
                    all(md.getTables(null, home, "listed%", new String[] {"VIEW"}), "TABLE_NAME"));
            assertEquals(List.of("listed_a_it", "listed_c_it"),
                    all(md.getTables(null, home, "listed%", new String[] {"TABLE"}), "TABLE_NAME"));
            assertEquals(List.of(), all(md.getTables(null, "no_such_schema", "listed%", null), "TABLE_NAME"));
            assertEquals(List.of(), all(md.getTables("no_such_db", home, "listed%", null), "TABLE_NAME"));

            assertEquals(List.of("id", "note"), all(md.getColumns(null, home, "listed_b_v_it", "%"), "COLUMN_NAME"));
            st.execute("DROP VIEW listed_b_v_it");
            assertEquals(List.of(), all(md.getTables(null, home, "listed_b_v_it", null), "TABLE_NAME"));
        }
    }

    @Test
    void anEnumColumnReportsItsEnumType() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            assumeSystemCatalogs(c);
            st.execute("DROP TABLE IF EXISTS enum_col_it");
            st.execute("DROP TYPE IF EXISTS enum_mood_it");
            st.execute("CREATE TYPE enum_mood_it AS ENUM ('sad', 'ok', 'happy')");
            st.execute("CREATE TABLE enum_col_it (id INT, mood enum_mood_it)");
            try (ResultSet rs = c.getMetaData().getColumns(null, c.getSchema(), "enum_col_it", "mood")) {
                assertTrue(rs.next());
                assertEquals("enum_mood_it", rs.getString("TYPE_NAME"));
                assertEquals(Types.VARCHAR, rs.getInt("DATA_TYPE"));
            }
        }
    }

    @Test
    void routineParametersAreListed() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            assumeSystemCatalogs(c);
            st.execute("DROP FUNCTION IF EXISTS params_add_it(INT, INT)");
            st.execute("CREATE FUNCTION params_add_it(a INT, b INT) RETURNS INT LANGUAGE SQL AS 'SELECT a + b'");
            st.execute("DROP PROCEDURE IF EXISTS params_log_it");
            st.execute("CREATE PROCEDURE params_log_it(msg TEXT, lvl INT) LANGUAGE SQL AS 'SELECT 1'");
            DatabaseMetaData md = c.getMetaData();

            try (ResultSet rs = md.getFunctionColumns(null, "public", "params_add_it", "%")) {
                assertTrue(rs.next());
                assertEquals(DatabaseMetaData.functionReturn, rs.getInt("COLUMN_TYPE"));
                assertEquals(Types.BIGINT == rs.getInt("DATA_TYPE") || Types.INTEGER == rs.getInt("DATA_TYPE"), true);
                assertTrue(rs.next());
                assertEquals("a", rs.getString("COLUMN_NAME"));
                assertEquals(DatabaseMetaData.functionColumnIn, rs.getInt("COLUMN_TYPE"));
                assertEquals(1, rs.getInt("ORDINAL_POSITION"));
                assertTrue(rs.next());
                assertEquals("b", rs.getString("COLUMN_NAME"));
                assertEquals(2, rs.getInt("ORDINAL_POSITION"));
            }
            assertEquals(List.of("msg", "lvl"),
                    all(md.getProcedureColumns(null, "public", "params_log_it", "%"), "COLUMN_NAME"));
            assertEquals(List.of("b"), all(md.getFunctionColumns(null, "public", "params_add_it", "b"), "COLUMN_NAME"));
            assertEquals(List.of(), all(md.getFunctionColumns(null, "public", "params_log_it", "%"), "COLUMN_NAME"),
                    "a procedure is not a function");
        }
    }

    /**
     * Any user, superuser or not: metadata asked inside a transaction leaves it usable, even when the
     * server refuses one of the catalogs the driver reads.
     */
    @Test
    void metadataInsideATransactionLeavesItUsable() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS meta_tx_it");
            st.execute("CREATE TABLE meta_tx_it (id INT)");
            c.setAutoCommit(false);
            st.execute("INSERT INTO meta_tx_it VALUES (1)");
            DatabaseMetaData md = c.getMetaData();
            assertEquals(List.of("meta_tx_it"), all(md.getTables(null, c.getSchema(), "meta_tx_it", null), "TABLE_NAME"));
            assertEquals(List.of("id"), all(md.getColumns(null, c.getSchema(), "meta_tx_it", "%"), "COLUMN_NAME"));
            all(md.getFunctionColumns(null, null, "%", "%"), "COLUMN_NAME");
            st.execute("INSERT INTO meta_tx_it VALUES (2)");
            c.commit();
            c.setAutoCommit(true);
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM meta_tx_it")) {
                rs.next();
                assertEquals(2, rs.getInt(1));
            }
        }
    }
}
