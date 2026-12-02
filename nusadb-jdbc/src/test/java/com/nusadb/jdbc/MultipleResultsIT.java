package com.nusadb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusadb.testing.NusaTestServer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/** One execute holding several statements: each statement's result comes back on its own. */
class MultipleResultsIT {

    @Test
    void eachStatementHasItsOwnResultSet() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            assertTrue(st.execute("SELECT 1 AS a; SELECT 'x' AS b, 2 AS c"));
            try (ResultSet rs = st.getResultSet()) {
                assertEquals(1, rs.getMetaData().getColumnCount());
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("a"));
                assertFalse(rs.next(), "the second statement's row must not leak into the first result");
            }
            assertTrue(st.getMoreResults());
            try (ResultSet rs = st.getResultSet()) {
                assertEquals(2, rs.getMetaData().getColumnCount());
                assertTrue(rs.next());
                assertEquals("x", rs.getString("b"));
                assertEquals(2, rs.getInt("c"));
                assertFalse(rs.next());
            }
            assertFalse(st.getMoreResults());
            assertEquals(-1, st.getUpdateCount());
        }
    }

    @Test
    void updateCountsAndResultSetsInterleave() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS multi_results_it");
            st.execute("CREATE TABLE multi_results_it (i INT)");
            boolean isRs = st.execute("INSERT INTO multi_results_it VALUES (1), (2); "
                    + "SELECT count(*) FROM multi_results_it; UPDATE multi_results_it SET i = i + 1");
            assertFalse(isRs);
            assertEquals(2, st.getUpdateCount());
            assertTrue(st.getMoreResults());
            try (ResultSet rs = st.getResultSet()) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
            assertFalse(st.getMoreResults());
            assertEquals(2, st.getUpdateCount());
            assertFalse(st.getMoreResults());
            assertEquals(-1, st.getUpdateCount());
        }
    }

    @Test
    void keepCurrentResultLeavesThePreviousResultSetReadable() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("SELECT 1; SELECT 2");
            ResultSet first = st.getResultSet();
            assertTrue(st.getMoreResults(Statement.KEEP_CURRENT_RESULT));
            assertTrue(first.next());
            assertEquals(1, first.getInt(1));
            try (ResultSet second = st.getResultSet()) {
                assertTrue(second.next());
                assertEquals(2, second.getInt(1));
            }
            first.close();
        }
    }

    @Test
    void aSingleStatementStillHasNoMoreResults() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            assertTrue(st.execute("SELECT 1"));
            assertFalse(st.getMoreResults());
            assertEquals(-1, st.getUpdateCount());
        }
    }
}
