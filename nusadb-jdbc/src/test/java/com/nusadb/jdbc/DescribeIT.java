package com.nusadb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusadb.testing.NusaTestServer;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import org.junit.jupiter.api.Test;

/** PreparedStatement.getMetaData / getParameterMetaData answered by Describe, without running. */
class DescribeIT {

    @Test
    void columnsAreKnownBeforeExecute() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS describe_it");
            st.execute("CREATE TABLE describe_it (id INT NOT NULL, name TEXT, PRIMARY KEY (id))");
            try (PreparedStatement ps = c.prepareStatement("SELECT id, name, id * 2 AS twice FROM describe_it WHERE id = ?")) {
                ResultSetMetaData m = ps.getMetaData();
                assertNotNull(m);
                assertEquals(3, m.getColumnCount());
                assertEquals("id", m.getColumnLabel(1));
                assertEquals("name", m.getColumnLabel(2));
                assertEquals("twice", m.getColumnLabel(3));
                assertEquals(Types.VARCHAR, m.getColumnType(2));
                // describing did not consume anything: the statement still runs normally
                ps.setInt(1, 1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertEquals(3, rs.getMetaData().getColumnCount());
                }
            }
        }
    }

    @Test
    void describingAnUpdateDoesNotRunIt() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS describe_side_it");
            st.execute("CREATE TABLE describe_side_it (id INT)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO describe_side_it VALUES (?)")) {
                assertNull(ps.getMetaData(), "an INSERT returns no rows");
                assertEquals(1, ps.getParameterMetaData().getParameterCount());
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM describe_side_it")) {
                rs.next();
                assertEquals(0, rs.getInt(1), "Describe must not have inserted a row");
            }
        }
    }

    @Test
    void parameterMetaDataCountsAndBoundsTheParameters() throws SQLException {
        try (Connection c = NusaTestServer.get().connect();
                PreparedStatement ps = c.prepareStatement("SELECT ? || ?, ? + 1")) {
            ParameterMetaData p = ps.getParameterMetaData();
            assertEquals(3, p.getParameterCount());
            assertEquals(ParameterMetaData.parameterModeIn, p.getParameterMode(1));
            assertEquals(Types.OTHER, p.getParameterType(2));
            assertThrows(SQLException.class, () -> p.getParameterType(4));
            // a NULL bound with the reported type is accepted, as frameworks do
            ps.setNull(1, p.getParameterType(1));
            ps.setString(2, "b");
            ps.setInt(3, 1);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
            }
        }
    }

    @Test
    void callReturnValueIsAnOutParameter() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP FUNCTION IF EXISTS describe_add(INT, INT)");
            st.execute("CREATE FUNCTION describe_add(a INT, b INT) RETURNS INT LANGUAGE SQL AS 'SELECT a + b'");
            try (CallableStatement cs = c.prepareCall("{? = call describe_add(?, ?)}")) {
                ParameterMetaData p = cs.getParameterMetaData();
                assertEquals(3, p.getParameterCount());
                assertEquals(ParameterMetaData.parameterModeOut, p.getParameterMode(1));
                assertEquals(ParameterMetaData.parameterModeIn, p.getParameterMode(2));
            }
        }
    }

    @Test
    void aBadStatementFailsToDescribeAndTheConnectionStaysUsable() throws SQLException {
        try (Connection c = NusaTestServer.get().connect()) {
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS describe_gone_it");
                st.execute("CREATE TABLE describe_gone_it (x INT)");
            }
            PreparedStatement ps = c.prepareStatement("SELECT x FROM describe_gone_it");
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE describe_gone_it");
            }
            assertThrows(SQLException.class, ps::getMetaData);
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
            }
        }
    }
}
