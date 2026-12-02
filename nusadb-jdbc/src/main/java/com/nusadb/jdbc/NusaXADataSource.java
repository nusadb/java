package com.nusadb.jdbc;

import java.sql.SQLException;
import javax.sql.XAConnection;
import javax.sql.XADataSource;

/**
 * An {@link XADataSource} for JTA transaction managers (Narayana, Atomikos, application servers):
 * each {@link XAConnection} carries an {@link javax.transaction.xa.XAResource} that runs two-phase
 * commit with the server's {@code PREPARE TRANSACTION}. Configured like {@link NusaDataSource}.
 *
 * <p>The server must allow prepared transactions ({@code --max-prepared-transactions}, 64 by
 * default; 0 turns two-phase commit off).
 */
public class NusaXADataSource extends NusaDataSource implements XADataSource {
    private static final long serialVersionUID = 1L;

    @Override
    public XAConnection getXAConnection() throws SQLException {
        return NusaConnectionPoolDataSource.pooled(getConnection());
    }

    @Override
    public XAConnection getXAConnection(String user, String password) throws SQLException {
        return NusaConnectionPoolDataSource.pooled(getConnection(user, password));
    }
}
