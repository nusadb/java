package com.nusadb.jdbc;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;

/**
 * Two-phase commit on one NusaDB connection, on top of the server's {@code PREPARE TRANSACTION},
 * {@code COMMIT PREPARED}, {@code ROLLBACK PREPARED} and the {@code nusadb_prepared_xacts} catalog.
 *
 * <p>One connection carries one transaction branch at a time. An {@link Xid} is stored on the server
 * as the gid {@code nusaxa:<formatId>:<gtrid>:<bqual>}, both byte strings base64url-encoded, so
 * {@link #recover} can rebuild exactly the Xids of this driver's branches and leave other prepared
 * transactions alone. A branch prepared on one connection can be committed or rolled back from any
 * connection to the same database, as recovery requires.
 */
final class NusaXAResource implements XAResource {
    private static final String GID_PREFIX = "nusaxa:";

    private final NusaConnection conn;
    /** The branch associated with the connection (between start and end/prepare/commit), or null. */
    private Xid active;
    /** True between start and end: statements on the connection belong to {@link #active}. */
    private boolean associated;
    private boolean savedAutoCommit;
    private int timeoutSeconds;

    NusaXAResource(NusaConnection conn) {
        this.conn = conn;
    }

    /** Whether an XA branch owns the connection's transaction (so the handle may not end it itself). */
    boolean isActive() {
        return active != null;
    }

    static String gid(Xid xid) {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return GID_PREFIX + xid.getFormatId() + ":" + b64.encodeToString(xid.getGlobalTransactionId()) + ":"
                + b64.encodeToString(xid.getBranchQualifier());
    }

    /** The Xid of one of this driver's gids, or null for a gid written by someone else. */
    static Xid xid(String gid) {
        if (gid == null || !gid.startsWith(GID_PREFIX)) {
            return null;
        }
        String[] parts = gid.substring(GID_PREFIX.length()).split(":", -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            Base64.Decoder b64 = Base64.getUrlDecoder();
            return new NusaXid(Integer.parseInt(parts[0]), b64.decode(parts[1]), b64.decode(parts[2]));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static XAException xa(int code, String message, Throwable cause) {
        XAException e = new XAException("nusadb: " + message);
        e.errorCode = code;
        if (cause != null) {
            e.initCause(cause);
        }
        return e;
    }

    /** Maps a server error while finishing a branch to the XA code a transaction manager acts on. */
    private static XAException finishing(SQLException e, String what) {
        String state = e.getSQLState();
        if ("42704".equals(state)) { // no prepared transaction with that gid
            return xa(XAException.XAER_NOTA, what + ": no such prepared transaction", e);
        }
        if (state != null && state.startsWith("08")) {
            return xa(XAException.XAER_RMFAIL, what + ": connection failure", e);
        }
        return xa(XAException.XAER_RMERR, what + " failed: " + e.getMessage(), e);
    }

    @Override
    public void start(Xid xid, int flags) throws XAException {
        if (xid == null) {
            throw xa(XAException.XAER_INVAL, "null Xid", null);
        }
        if (flags == TMJOIN || flags == TMRESUME) {
            // The branch must be the one this connection already carries.
            if (active == null || !sameXid(active, xid)) {
                throw xa(XAException.XAER_NOTA, "TMJOIN/TMRESUME of a branch this connection does not carry", null);
            }
            associated = true;
            return;
        }
        if (flags != TMNOFLAGS) {
            throw xa(XAException.XAER_INVAL, "unsupported start flags " + flags, null);
        }
        if (active != null) {
            throw xa(XAException.XAER_OUTSIDE, "the connection already carries an XA branch", null);
        }
        try {
            if (conn.inTransaction()) {
                throw xa(XAException.XAER_OUTSIDE, "the connection has a local transaction open", null);
            }
            savedAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
        } catch (SQLException e) {
            throw xa(XAException.XAER_RMFAIL, "start failed: " + e.getMessage(), e);
        }
        active = xid;
        associated = true;
    }

    @Override
    public void end(Xid xid, int flags) throws XAException {
        if (active == null || !sameXid(active, xid)) {
            throw xa(XAException.XAER_NOTA, "end of a branch this connection does not carry", null);
        }
        if (flags != TMSUCCESS && flags != TMFAIL && flags != TMSUSPEND) {
            throw xa(XAException.XAER_INVAL, "unsupported end flags " + flags, null);
        }
        associated = false;
        if (flags == TMFAIL) {
            try {
                conn.rollback();
            } catch (SQLException e) {
                throw xa(XAException.XAER_RMERR, "rollback after TMFAIL failed", e);
            } finally {
                release();
            }
            throw xa(XAException.XA_RBROLLBACK, "branch marked rollback-only (TMFAIL)", null);
        }
    }

    @Override
    public int prepare(Xid xid) throws XAException {
        if (active == null || !sameXid(active, xid)) {
            throw xa(XAException.XAER_NOTA, "prepare of a branch this connection does not carry", null);
        }
        if (associated) {
            throw xa(XAException.XAER_PROTO, "prepare before end", null);
        }
        try {
            boolean prepared = conn.prepareTransaction(gid(xid));
            return prepared ? XA_OK : XA_RDONLY; // a branch that did no work has nothing to commit
        } catch (SQLException e) {
            throw xa(XAException.XA_RBROLLBACK, "prepare failed, the branch was rolled back: " + e.getMessage(), e);
        } finally {
            release();
        }
    }

    @Override
    public void commit(Xid xid, boolean onePhase) throws XAException {
        if (xid == null) {
            throw xa(XAException.XAER_INVAL, "null Xid", null);
        }
        if (onePhase) {
            if (active == null || !sameXid(active, xid)) {
                throw xa(XAException.XAER_NOTA, "one-phase commit of a branch this connection does not carry", null);
            }
            if (associated) {
                throw xa(XAException.XAER_PROTO, "commit before end", null);
            }
            try {
                conn.commit();
            } catch (SQLException e) {
                throw xa(XAException.XA_RBROLLBACK, "one-phase commit failed: " + e.getMessage(), e);
            } finally {
                release();
            }
            return;
        }
        if (active != null && sameXid(active, xid)) {
            throw xa(XAException.XAER_PROTO, "two-phase commit before prepare", null);
        }
        try {
            conn.finishPrepared(gid(xid), true);
        } catch (SQLException e) {
            throw finishing(e, "commit");
        }
    }

    @Override
    public void rollback(Xid xid) throws XAException {
        if (xid == null) {
            throw xa(XAException.XAER_INVAL, "null Xid", null);
        }
        if (active != null && sameXid(active, xid)) {
            // Not prepared yet: an ordinary rollback of the connection's transaction.
            try {
                conn.rollback();
            } catch (SQLException e) {
                throw xa(XAException.XAER_RMERR, "rollback failed: " + e.getMessage(), e);
            } finally {
                release();
            }
            return;
        }
        try {
            conn.finishPrepared(gid(xid), false);
        } catch (SQLException e) {
            throw finishing(e, "rollback");
        }
    }

    @Override
    public Xid[] recover(int flag) throws XAException {
        if ((flag & ~(TMSTARTRSCAN | TMENDRSCAN)) != 0) {
            throw xa(XAException.XAER_INVAL, "unsupported recover flags " + flag, null);
        }
        if ((flag & TMSTARTRSCAN) == 0 && flag != TMNOFLAGS) {
            return new Xid[0]; // TMENDRSCAN alone: the whole list was returned at the start of the scan
        }
        // TMSTARTRSCAN (or a plain TMNOFLAGS call) gets the whole list at once: it is small.
        try {
            List<Xid> out = new ArrayList<>();
            for (String gid : conn.preparedTransactions()) {
                Xid x = xid(gid);
                if (x != null) {
                    out.add(x);
                }
            }
            return out.toArray(new Xid[0]);
        } catch (SQLException e) {
            throw xa(XAException.XAER_RMERR, "recover failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void forget(Xid xid) throws XAException {
        // The server never completes a prepared branch on its own (no heuristic outcomes), so there
        // is nothing to forget.
        throw xa(XAException.XAER_NOTA, "no heuristically completed branch to forget", null);
    }

    @Override
    public boolean isSameRM(XAResource other) {
        if (!(other instanceof NusaXAResource o)) {
            return false;
        }
        // Branches of one database on one server share prepared transactions.
        return conn.wire.database.equals(o.conn.wire.database) && String.valueOf(conn.url).equals(String.valueOf(o.conn.url));
    }

    @Override
    public int getTransactionTimeout() {
        return timeoutSeconds;
    }

    @Override
    public boolean setTransactionTimeout(int seconds) throws XAException {
        if (seconds < 0) {
            throw xa(XAException.XAER_INVAL, "negative timeout", null);
        }
        timeoutSeconds = seconds;
        return false; // recorded, not enforced by the server
    }

    /** The branch is over on this connection: give it back its autocommit setting. */
    private void release() {
        active = null;
        associated = false;
        try {
            conn.setAutoCommit(savedAutoCommit);
        } catch (SQLException ignored) {
            // a broken connection is reported on its next use
        }
    }

    private static boolean sameXid(Xid a, Xid b) {
        return a.getFormatId() == b.getFormatId()
                && Arrays.equals(a.getGlobalTransactionId(), b.getGlobalTransactionId())
                && Arrays.equals(a.getBranchQualifier(), b.getBranchQualifier());
    }

    /** An Xid rebuilt from a gid by {@link #recover}. */
    static final class NusaXid implements Xid {
        private final int formatId;
        private final byte[] gtrid;
        private final byte[] bqual;

        NusaXid(int formatId, byte[] gtrid, byte[] bqual) {
            this.formatId = formatId;
            this.gtrid = gtrid;
            this.bqual = bqual;
        }

        @Override
        public int getFormatId() {
            return formatId;
        }

        @Override
        public byte[] getGlobalTransactionId() {
            return gtrid.clone();
        }

        @Override
        public byte[] getBranchQualifier() {
            return bqual.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Xid x && sameXid(this, x);
        }

        @Override
        public int hashCode() {
            return 31 * formatId + Arrays.hashCode(gtrid);
        }

        @Override
        public String toString() {
            return gid(this);
        }
    }
}
