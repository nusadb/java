package com.nusadb.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusadb.testing.NusaTestServer;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** PreparedStatement batches, pipelined: counts, errors part-way, and the transaction around them. */
class BatchPipelineIT {

    private static void table(Statement st) throws SQLException {
        st.execute("DROP TABLE IF EXISTS bp_t");
        st.execute("CREATE TABLE bp_t (id INT PRIMARY KEY, v TEXT, n INT)");
    }

    private static int count(Statement st, String where) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT count(*) FROM bp_t " + where)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void everyRowReportsItsCount() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            int rows = 10_000;
            long start = System.nanoTime();
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, ?)")) {
                for (int i = 0; i < rows; i++) {
                    ps.setInt(1, i);
                    ps.setString(2, "v" + i);
                    ps.setInt(3, i % 7);
                    ps.addBatch();
                }
                int[] counts = ps.executeBatch();
                assertEquals(rows, counts.length);
                assertTrue(Arrays.stream(counts).allMatch(n -> n == 1));
            }
            System.out.println("[nusadb-test] pipelined batch of " + rows + " rows: " + (System.nanoTime() - start) / 1_000_000 + " ms");
            assertEquals(rows, count(st, ""));
            try (PreparedStatement ps = c.prepareStatement("UPDATE bp_t SET v = ? WHERE n = ?")) {
                for (int n : new int[] {0, 99, 3}) {
                    ps.setString(1, "u");
                    ps.setInt(2, n);
                    ps.addBatch();
                }
                assertArrayEquals(new int[] {1429, 0, 1429}, ps.executeBatch());
            }
            st.execute("DROP TABLE bp_t");
        }
    }

    @Test
    void rowsWithDifferentParameterTypesShareTheBatch() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, ?)")) {
                for (int i = 0; i < 6; i++) {
                    ps.setInt(1, i);
                    if (i % 2 == 0) {
                        ps.setString(2, "s" + i);
                    } else {
                        ps.setNull(2, java.sql.Types.VARCHAR);
                    }
                    ps.setObject(3, i % 3 == 0 ? null : (Object) i);
                    ps.addBatch();
                }
                assertArrayEquals(new int[] {1, 1, 1, 1, 1, 1}, ps.executeBatch());
            }
            assertEquals(3, count(st, "WHERE v IS NULL"));
            st.execute("DROP TABLE bp_t");
        }
    }

    @Test
    void anErrorInATransactionMarksTheRowsBeforeAsFailed() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            st.execute("INSERT INTO bp_t VALUES (300, 'taken', 0)");
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, 0)")) {
                for (int i = 0; i < 600; i++) {
                    ps.setInt(1, i);
                    ps.setString(2, "v" + i);
                    ps.addBatch();
                }
                BatchUpdateException e = assertThrows(BatchUpdateException.class, ps::executeBatch);
                assertEquals("23505", e.getSQLState());
                assertEquals(300, e.getUpdateCounts().length, "rows 0..299 ran before row 300 failed");
                // The failure leaves the transaction failed: those rows can only be rolled back.
                assertTrue(Arrays.stream(e.getUpdateCounts()).allMatch(n -> n == Statement.EXECUTE_FAILED));
            }
            c.rollback();
            c.setAutoCommit(true);
            assertEquals(1, count(st, ""), "the rollback undid the whole batch");
            assertTrue(c.isValid(2));
            st.execute("DROP TABLE bp_t");
        }
    }

    @Test
    void statementBatchesArePipelinedToo() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            for (int i = 0; i < 600; i++) {
                st.addBatch("INSERT INTO bp_t VALUES (" + i + ", 'v', " + (i % 2) + ")");
            }
            st.addBatch("UPDATE bp_t SET v = 'odd' WHERE n = 1");
            st.addBatch("DELETE FROM bp_t WHERE id = 999");
            int[] counts = st.executeBatch();
            assertEquals(602, counts.length);
            assertTrue(Arrays.stream(counts, 0, 600).allMatch(n -> n == 1));
            assertEquals(300, counts[600]);
            assertEquals(0, counts[601]);
            assertEquals(0, st.executeBatch().length, "the batch was cleared");

            st.addBatch("INSERT INTO bp_t VALUES (1000, 'a', 0)");
            st.addBatch("INSERT INTO bp_t VALUES (0, 'duplicate', 0)");
            st.addBatch("INSERT INTO bp_t VALUES (1001, 'b', 0)");
            BatchUpdateException e = assertThrows(BatchUpdateException.class, st::executeBatch);
            assertEquals("23505", e.getSQLState());
            assertArrayEquals(new int[] {Statement.EXECUTE_FAILED}, e.getUpdateCounts());
            assertEquals(0, count(st, "WHERE id >= 1000"), "autocommit: the failed batch left nothing behind");
            assertEquals(600, count(st, ""));
            st.execute("DROP TABLE bp_t");
        }
    }

    @Test
    void anErrorInAutocommit() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            st.execute("INSERT INTO bp_t VALUES (300, 'taken', 0)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, 0)")) {
                for (int i = 0; i < 600; i++) {
                    ps.setInt(1, i);
                    ps.setString(2, "v" + i);
                    ps.addBatch();
                }
                BatchUpdateException e = assertThrows(BatchUpdateException.class, ps::executeBatch);
                assertEquals(300, e.getUpdateCounts().length);
                assertTrue(Arrays.stream(e.getUpdateCounts()).allMatch(n -> n == Statement.EXECUTE_FAILED),
                        "the rows before the failing one were rolled back with it");
            }
            // In autocommit the batch is one transaction: the failure undoes all of it.
            assertEquals(1, count(st, ""), "only the row that was there before");
            assertTrue(c.getAutoCommit());
            st.execute("INSERT INTO bp_t VALUES (1, 'after', 0)");
            assertEquals(2, count(st, ""), "the connection is back in autocommit, not left in a transaction");
            assertTrue(c.isValid(2));
            st.execute("DROP TABLE bp_t");
        }
    }

    /** A batch of {@code size} rows whose row {@code at} repeats the key 100000 already in the table. */
    private static void addRows(PreparedStatement ps, int size, int at) throws SQLException {
        for (int i = 0; i < size; i++) {
            ps.setInt(1, i == at ? 100_000 : i);
            ps.setString(2, "v" + i);
            ps.addBatch();
        }
    }

    private static void assertNothingTookEffect(BatchUpdateException e, int at, String what) {
        assertEquals("23505", e.getSQLState(), what);
        assertEquals(at, e.getUpdateCounts().length, what + ": one count per row before the failing one");
        assertTrue(Arrays.stream(e.getUpdateCounts()).allMatch(n -> n == Statement.EXECUTE_FAILED), what);
        assertEquals(at, e.getLargeUpdateCounts().length, what);
    }

    @Test
    void anErrorAtTheFirstMiddleOrLastRowLeavesNoneOfTheBatch() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            st.execute("INSERT INTO bp_t VALUES (100000, 'taken', 0)");
            for (boolean autoCommit : new boolean[] {true, false}) {
                c.setAutoCommit(autoCommit);
                // One chunk of rows sent with one Sync, and several.
                for (int size : new int[] {5, 600}) {
                    for (int at : new int[] {0, size / 2, size - 1}) {
                        String what = "autoCommit " + autoCommit + ", " + size + " rows, failing at " + at;
                        try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, 0)")) {
                            addRows(ps, size, at);
                            assertNothingTookEffect(assertThrows(BatchUpdateException.class, ps::executeBatch), at, what);
                        }
                        if (!autoCommit) {
                            c.rollback();
                        }
                        assertEquals(1, count(st, ""), what);
                    }
                }
                // Statement batches too.
                for (int at : new int[] {0, 1, 2}) {
                    String what = "Statement batch, autoCommit " + autoCommit + ", failing at " + at;
                    for (int i = 0; i < 3; i++) {
                        st.addBatch("INSERT INTO bp_t VALUES (" + (i == at ? 100_000 : i) + ", 's', 0)");
                    }
                    assertNothingTookEffect(assertThrows(BatchUpdateException.class, st::executeBatch), at, what);
                    if (!autoCommit) {
                        c.rollback();
                    }
                    assertEquals(1, count(st, ""), what);
                }
            }
            c.setAutoCommit(true);
            st.execute("DROP TABLE bp_t");
        }
    }

    @Test
    void aCommitThatFailsReportsEveryRowAsFailed() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS bp_d");
            st.execute("CREATE TABLE bp_d (id INT UNIQUE DEFERRABLE INITIALLY DEFERRED)");
            st.execute("INSERT INTO bp_d VALUES (1)");
            // Every row runs; the deferred key is checked at COMMIT, which then rolls all of them back.
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_d VALUES (?)")) {
                for (int id : new int[] {2, 3, 1}) {
                    ps.setInt(1, id);
                    ps.addBatch();
                }
                BatchUpdateException e = assertThrows(BatchUpdateException.class, ps::executeBatch);
                assertEquals("23505", e.getSQLState());
                assertArrayEquals(new int[] {Statement.EXECUTE_FAILED, Statement.EXECUTE_FAILED, Statement.EXECUTE_FAILED},
                        e.getUpdateCounts());
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM bp_d")) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }
            assertTrue(c.getAutoCommit());
            st.execute("DROP TABLE bp_d");
        }
    }

    @Test
    void aBatchReadingGeneratedKeysIsOneTransactionToo() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st);
            st.execute("INSERT INTO bp_t VALUES (100000, 'taken', 0)");
            for (int at : new int[] {0, 2, 4}) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, 0)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    addRows(ps, 5, at);
                    assertNothingTookEffect(assertThrows(BatchUpdateException.class, ps::executeBatch), at,
                            "generated keys, failing at " + at);
                }
                assertEquals(1, count(st, ""), "failing at " + at);
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO bp_t VALUES (?, ?, 0)",
                    Statement.RETURN_GENERATED_KEYS)) {
                addRows(ps, 3, -1);
                assertArrayEquals(new int[] {1, 1, 1}, ps.executeBatch());
            }
            assertEquals(4, count(st, ""));
            st.execute("DROP TABLE bp_t");
        }
    }
}
