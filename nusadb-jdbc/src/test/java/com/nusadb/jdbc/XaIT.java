package com.nusadb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nusadb.testing.NusaTestServer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.ConnectionEvent;
import javax.sql.ConnectionEventListener;
import javax.sql.PooledConnection;
import javax.sql.XAConnection;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** NusaXADataSource / NusaConnectionPoolDataSource against a real server. */
class XaIT {

    private static final AtomicInteger SEQ = new AtomicInteger();

    private static Xid xid() {
        byte[] g = ("xa-it-" + System.nanoTime() + "-" + SEQ.incrementAndGet()).getBytes(StandardCharsets.UTF_8);
        byte[] b = {1, 2, 3};
        return new Xid() {
            public int getFormatId() { return 4660; }
            public byte[] getGlobalTransactionId() { return g; }
            public byte[] getBranchQualifier() { return b; }
        };
    }

    private static NusaXADataSource xads() {
        NusaXADataSource ds = new NusaXADataSource();
        ds.setUrl(NusaTestServer.get().url());
        return ds;
    }

    private static int count(String where) throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM xa_it WHERE " + where)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static boolean recovered(XAResource xr, Xid x) throws XAException {
        for (Xid r : xr.recover(XAResource.TMSTARTRSCAN | XAResource.TMENDRSCAN)) {
            if (r.getFormatId() == x.getFormatId() && Arrays.equals(r.getGlobalTransactionId(), x.getGlobalTransactionId())
                    && Arrays.equals(r.getBranchQualifier(), x.getBranchQualifier())) {
                return true;
            }
        }
        return false;
    }

    @BeforeEach
    void table() throws SQLException {
        try (Connection c = NusaTestServer.get().connect(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS xa_it (k TEXT)");
        }
    }

    @Test
    void twoPhaseCommitFinishedFromAnotherConnection() throws Exception {
        Xid x = xid();
        XAConnection a = xads().getXAConnection();
        XAResource ra = a.getXAResource();
        ra.start(x, XAResource.TMNOFLAGS);
        try (Connection c = a.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO xa_it VALUES ('2pc')");
        }
        ra.end(x, XAResource.TMSUCCESS);
        assertEquals(XAResource.XA_OK, ra.prepare(x));
        assertEquals(0, count("k = '2pc'"), "prepared, not yet committed");
        a.close(); // the branch survives its connection

        XAConnection b = xads().getXAConnection();
        XAResource rb = b.getXAResource();
        assertTrue(ra.isSameRM(rb));
        assertTrue(recovered(rb, x), "recover lists the prepared branch");
        rb.commit(x, false);
        assertEquals(1, count("k = '2pc'"));
        assertFalse(recovered(rb, x));
        XAException e = assertThrows(XAException.class, () -> rb.commit(x, false));
        assertEquals(XAException.XAER_NOTA, e.errorCode);
        b.close();
    }

    @Test
    void preparedBranchRolledBack() throws Exception {
        Xid x = xid();
        XAConnection a = xads().getXAConnection();
        XAResource r = a.getXAResource();
        r.start(x, XAResource.TMNOFLAGS);
        try (Statement st = a.getConnection().createStatement()) {
            st.execute("INSERT INTO xa_it VALUES ('rolled')");
        }
        r.end(x, XAResource.TMSUCCESS);
        assertEquals(XAResource.XA_OK, r.prepare(x));
        r.rollback(x);
        assertEquals(0, count("k = 'rolled'"));
        a.close();
    }

    @Test
    void onePhaseCommitAndUnpreparedRollback() throws Exception {
        XAConnection a = xads().getXAConnection();
        XAResource r = a.getXAResource();
        Xid one = xid();
        r.start(one, XAResource.TMNOFLAGS);
        Connection c = a.getConnection();
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO xa_it VALUES ('one')");
        }
        r.end(one, XAResource.TMSUCCESS);
        r.commit(one, true);
        assertEquals(1, count("k = 'one'"));

        Xid two = xid();
        r.start(two, XAResource.TMNOFLAGS);
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO xa_it VALUES ('never')");
        }
        r.end(two, XAResource.TMSUCCESS);
        r.rollback(two);
        assertEquals(0, count("k = 'never'"));
        // after the branches the connection is back in autocommit and usable on its own
        assertTrue(c.getAutoCommit());
        try (Statement st = c.createStatement()) {
            st.execute("INSERT INTO xa_it VALUES ('local')");
        }
        assertEquals(1, count("k = 'local'"));
        a.close();
    }

    @Test
    void aBranchThatDidNothingIsReadOnly() throws Exception {
        XAConnection a = xads().getXAConnection();
        XAResource r = a.getXAResource();
        Xid x = xid();
        r.start(x, XAResource.TMNOFLAGS);
        r.end(x, XAResource.TMSUCCESS);
        assertEquals(XAResource.XA_RDONLY, r.prepare(x));
        assertFalse(recovered(r, x));
        a.close();
    }

    @Test
    void theHandleCannotEndAnXaTransactionItself() throws Exception {
        XAConnection a = xads().getXAConnection();
        XAResource r = a.getXAResource();
        Xid x = xid();
        r.start(x, XAResource.TMNOFLAGS);
        Connection c = a.getConnection();
        assertThrows(SQLException.class, c::commit);
        assertThrows(SQLException.class, c::rollback);
        assertThrows(SQLException.class, () -> c.setAutoCommit(true));
        r.end(x, XAResource.TMSUCCESS);
        r.rollback(x);
        a.close();
    }

    @Test
    void pooledHandleCloseReturnsTheConnectionAndRollsBackLeftovers() throws Exception {
        NusaConnectionPoolDataSource ds = new NusaConnectionPoolDataSource();
        ds.setUrl(NusaTestServer.get().url());
        PooledConnection pc = ds.getPooledConnection();
        List<String> events = new ArrayList<>();
        pc.addConnectionEventListener(new ConnectionEventListener() {
            public void connectionClosed(ConnectionEvent e) { events.add("closed"); }
            public void connectionErrorOccurred(ConnectionEvent e) { events.add("error"); }
        });
        Connection h1 = pc.getConnection();
        h1.setAutoCommit(false);
        try (Statement st = h1.createStatement()) {
            st.execute("INSERT INTO xa_it VALUES ('leftover')");
        }
        h1.close();
        assertTrue(h1.isClosed());
        assertEquals(List.of("closed"), events);
        assertEquals(0, count("k = 'leftover'"), "uncommitted work is not passed on");

        Connection h2 = pc.getConnection(); // the same physical connection, reused
        assertTrue(h2.getAutoCommit());
        try (Statement st = h2.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
            assertTrue(rs.next());
        }
        Connection h3 = pc.getConnection();
        assertTrue(h2.isClosed(), "a new handle closes the previous one");
        assertThrows(SQLException.class, h2::createStatement);
        h3.close();
        pc.close();
        assertThrows(SQLException.class, pc::getConnection);
    }
}
