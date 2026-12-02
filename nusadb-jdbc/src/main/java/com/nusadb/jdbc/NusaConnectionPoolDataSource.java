package com.nusadb.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.ConnectionPoolDataSource;
import javax.sql.PooledConnection;

/**
 * A {@link ConnectionPoolDataSource} for application servers and pools that manage
 * {@link PooledConnection}s themselves. Configured like {@link NusaDataSource} (url or
 * serverName/portNumber/databaseName, user, password, options).
 */
public class NusaConnectionPoolDataSource extends NusaDataSource implements ConnectionPoolDataSource {
    private static final long serialVersionUID = 1L;

    @Override
    public PooledConnection getPooledConnection() throws SQLException {
        return pooled(getConnection());
    }

    @Override
    public PooledConnection getPooledConnection(String user, String password) throws SQLException {
        return pooled(getConnection(user, password));
    }

    static NusaPooledConnection pooled(Connection c) throws SQLException {
        return new NusaPooledConnection(c.unwrap(NusaConnection.class));
    }
}
