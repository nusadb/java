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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * A batch that runs in a transaction of its own (autocommit) runs again after a write conflict, as
 * the server retries a single statement; one inside the caller's transaction does not.
 */
class BatchRetryIT {

    private static final String UPDATE = "UPDATE br_t SET n = n + 10 WHERE id = ?";

    private static void table(Statement st, int rows) throws SQLException {
        st.execute("DROP TABLE IF EXISTS br_t");
        st.execute("CREATE TABLE br_t (id INT PRIMARY KEY, n INT)");
        st.execute("INSERT INTO br_t SELECT g, 0 FROM generate_series(0, " + (rows - 1) + ") AS g");
    }

    private static List<Integer> values(Statement st) throws SQLException {
        List<Integer> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("SELECT n FROM br_t ORDER BY id")) {
            while (rs.next()) {
                out.add(rs.getInt(1));
            }
        }
        return out;
    }

    /**
     * Writes row {@code id} in an open transaction on a second connection, so a batch touching it
     * hits a write conflict (40001) at once, and commits after {@code millis}. The future completes
     * once the holder has committed and closed.
     */
    private static CompletableFuture<Void> hold(int id, long millis) throws SQLException {
        Connection holder = NusaTestServer.get().connect();
        holder.setAutoCommit(false);
        try (Statement st = holder.createStatement()) {
            st.execute("UPDATE br_t SET n = n + 1 WHERE id = " + id);
        }
        return CompletableFuture.runAsync(() -> {
            try (holder) {
                TimeUnit.MILLISECONDS.sleep(millis);
                holder.commit();
            } catch (SQLException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void addAll(PreparedStatement ps, int rows) throws SQLException {
        for (int i = 0; i < rows; i++) {
            ps.setInt(1, i);
            ps.addBatch();
        }
    }

    @Test
    void aConflictRunsThePreparedBatchAgainUntilItGoesThrough() throws Exception {
        for (int rows : new int[] {3, 600}) {
            try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
                table(st, rows);
                CompletableFuture<Void> released = hold(1, 30);
                try (PreparedStatement ps = c.prepareStatement(UPDATE)) {
                    addAll(ps, rows);
                    int[] counts = ps.executeBatch();
                    // The counts of the attempt that went through.
                    assertEquals(rows, counts.length);
                    assertTrue(Arrays.stream(counts).allMatch(n -> n == 1), "rows " + rows);
                }
                released.get(10, TimeUnit.SECONDS);
                List<Integer> n = values(st);
                // 11, not 10: the batch saw the holder's commit, so it ran again after it (a write
                // conflict does not wait).
                assertEquals(11, n.get(1), "rows " + rows);
                assertEquals(rows - 1, n.stream().filter(v -> v == 10).count(), "rows " + rows);
                assertTrue(c.getAutoCommit());
            }
        }
    }

    @Test
    void aConflictRunsTheStatementBatchAgainToo() throws Exception {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st, 3);
            CompletableFuture<Void> released = hold(2, 30);
            try (Statement batch = c.createStatement()) {
                for (int i = 0; i < 3; i++) {
                    batch.addBatch("UPDATE br_t SET n = n + 10 WHERE id = " + i);
                }
                assertArrayEquals(new int[] {1, 1, 1}, batch.executeBatch());
            }
            released.get(10, TimeUnit.SECONDS);
            assertEquals(List.of(10, 10, 11), values(st));
        }
    }

    @Test
    void aBatchInTheCallersTransactionIsNotRunAgain() throws Exception {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st, 3);
            CompletableFuture<Void> released = hold(1, 30);
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(UPDATE)) {
                addAll(ps, 3);
                BatchUpdateException e = assertThrows(BatchUpdateException.class, ps::executeBatch);
                assertEquals("40001", e.getSQLState());
                assertEquals(1, e.getUpdateCounts().length, "the entry before the conflict");
                assertEquals(Statement.EXECUTE_FAILED, e.getUpdateCounts()[0]);
            }
            c.rollback();
            c.setAutoCommit(true);
            released.get(10, TimeUnit.SECONDS);
            assertEquals(List.of(0, 1, 0), values(st));
        }
    }

    @Test
    void theRetriesAreBounded() throws Exception {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            table(st, 3);
            CompletableFuture<Void> released = hold(1, 3_000);
            long started = System.nanoTime();
            try (PreparedStatement ps = c.prepareStatement(UPDATE)) {
                addAll(ps, 3);
                BatchUpdateException e = assertThrows(BatchUpdateException.class, ps::executeBatch);
                assertEquals("40001", e.getSQLState());
                // The counts of the last attempt, which failed at entry 1.
                assertArrayEquals(new long[] {Statement.EXECUTE_FAILED}, e.getLargeUpdateCounts());
            }
            assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(2_500),
                    "gave up before the holder committed");
            assertEquals(List.of(0, 0, 0), values(st));
            assertTrue(c.getAutoCommit());
            released.get(10, TimeUnit.SECONDS);
        }
    }
}
