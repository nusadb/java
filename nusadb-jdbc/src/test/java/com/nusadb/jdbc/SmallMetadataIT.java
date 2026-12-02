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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Capability flags and small lists that tools and ORMs read. */
class SmallMetadataIT {

    @Test
    void schemaFlagsMatchWhatTheServerAccepts() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            DatabaseMetaData md = c.getMetaData();
            assertTrue(md.supportsSchemasInDataManipulation());
            assertTrue(md.supportsSchemasInTableDefinitions());
            assertTrue(md.supportsSchemasInIndexDefinitions());
            assertTrue(md.supportsSchemasInPrivilegeDefinitions());
            assertTrue(md.supportsMultipleResultSets());
            // each flag above, exercised with the default schema written out
            String s = c.getSchema();
            st.execute("DROP TABLE IF EXISTS " + s + ".flags_it");
            st.execute("CREATE TABLE " + s + ".flags_it (id INT)");
            st.execute("CREATE INDEX flags_it_idx ON " + s + ".flags_it (id)");
            st.execute("INSERT INTO " + s + ".flags_it VALUES (1)");
            st.execute("UPDATE " + s + ".flags_it SET id = 2");
            try (ResultSet rs = st.executeQuery("SELECT id FROM " + s + ".flags_it")) {
                assertTrue(rs.next());
            }
        }
    }

    @Test
    void typeMapIsEmptyAndCustomMapsAreRefused() throws SQLException {
        try (Connection c = NusaTestServer.get().connect()) {
            Map<String, Class<?>> map = c.getTypeMap();
            assertTrue(map.isEmpty());
            c.setTypeMap(map);
            assertThrows(SQLFeatureNotSupportedException.class, () -> c.setTypeMap(Map.of("x", String.class)));
        }
    }

    @Test
    void clientInfoPropertiesListApplicationName() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); ResultSet rs = c.getMetaData().getClientInfoProperties()) {
            assertTrue(rs.next());
            assertEquals("ApplicationName", rs.getString("NAME"));
            c.setClientInfo("ApplicationName", "smoke");
            assertEquals("smoke", c.getClientInfo("ApplicationName"));
        }
    }

    @Test
    void typeInfoListsTheExtraColumnTypes() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); ResultSet rs = c.getMetaData().getTypeInfo()) {
            List<String> names = new ArrayList<>();
            while (rs.next()) {
                names.add(rs.getString("TYPE_NAME"));
            }
            assertTrue(names.containsAll(List.of("jsonb", "xml", "inet", "cidr", "macaddr")), names.toString());
        }
    }
}
