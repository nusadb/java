package com.nusadb.jdbc;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.ConnectionEvent;
import javax.sql.ConnectionEventListener;
import javax.sql.StatementEventListener;
import javax.sql.XAConnection;
import javax.transaction.xa.XAResource;

/**
 * One physical NusaDB connection handed out by a connection pool or transaction manager
 * ({@link javax.sql.PooledConnection} / {@link XAConnection}).
 *
 * <p>{@link #getConnection()} returns a logical handle: closing it does not close the physical
 * connection but tells the listeners ({@code connectionClosed}) so the pool can reuse it; an error
 * that leaves the physical connection unusable is reported as {@code connectionErrorOccurred}.
 * Asking for a new handle closes the previous one, as JDBC specifies. While an XA branch is active
 * on it, the handle refuses {@code commit}, {@code rollback} and {@code setAutoCommit(true)}: the
 * transaction manager ends the transaction through the {@link XAResource}.
 */
public class NusaPooledConnection implements XAConnection {
    private final NusaConnection physical;
    private final List<ConnectionEventListener> listeners = new CopyOnWriteArrayList<>();
    private final List<StatementEventListener> statementListeners = new CopyOnWriteArrayList<>();
    private Handle current;
    private NusaXAResource xaResource;
    private boolean closed;

    NusaPooledConnection(NusaConnection physical) {
        this.physical = physical;
    }

    NusaConnection physical() {
        return physical;
    }

    @Override
    public synchronized Connection getConnection() throws SQLException {
        if (closed) {
            throw new SQLException("nusadb: the pooled connection is closed", "08003");
        }
        if (physical.isClosed()) {
            throw new SQLException("nusadb: the physical connection is closed", "08003");
        }
        if (current != null) {
            current.closed = true; // a newer handle replaces it; it is not returned to the pool twice
        }
        if (xaResource == null || !xaResource.isActive()) {
            // A fresh handle starts in autocommit, as a new connection would.
            physical.setAutoCommit(true);
        }
        current = new Handle();
        return (Connection) Proxy.newProxyInstance(NusaPooledConnection.class.getClassLoader(),
                new Class<?>[] {Connection.class, NusaListener.class}, current);
    }

    @Override
    public synchronized void close() throws SQLException {
        if (closed) {
            return;
        }
        closed = true;
        if (current != null) {
            current.closed = true;
        }
        physical.close();
    }

    @Override
    public synchronized XAResource getXAResource() throws SQLException {
        if (closed) {
            throw new SQLException("nusadb: the pooled connection is closed", "08003");
        }
        if (xaResource == null) {
            xaResource = new NusaXAResource(physical);
        }
        return xaResource;
    }

    @Override
    public void addConnectionEventListener(ConnectionEventListener listener) {
        listeners.add(listener);
    }

    @Override
    public void removeConnectionEventListener(ConnectionEventListener listener) {
        listeners.remove(listener);
    }

    @Override
    public void addStatementEventListener(StatementEventListener listener) {
        statementListeners.add(listener);
    }

    @Override
    public void removeStatementEventListener(StatementEventListener listener) {
        statementListeners.remove(listener);
    }

    private void fireClosed() {
        ConnectionEvent event = new ConnectionEvent(this);
        for (ConnectionEventListener l : listeners) {
            l.connectionClosed(event);
        }
    }

    private void fireError(SQLException e) {
        ConnectionEvent event = new ConnectionEvent(this, e);
        for (ConnectionEventListener l : listeners) {
            l.connectionErrorOccurred(event);
        }
    }

    private boolean xaActive() {
        return xaResource != null && xaResource.isActive();
    }

    /** The logical connection: every call goes to the physical connection, except closing it. */
    private final class Handle implements InvocationHandler {
        volatile boolean closed;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            switch (name) {
                case "close":
                    synchronized (NusaPooledConnection.this) {
                        if (!closed) {
                            closed = true;
                            if (current == this) {
                                current = null;
                            }
                            if (!xaActive() && !physical.isClosed() && !physical.getAutoCommit()) {
                                // work left uncommitted by the borrower is not passed to the next one
                                physical.rollback();
                            }
                            fireClosed();
                        }
                    }
                    return null;
                case "isClosed":
                    return closed || physical.isClosed();
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "NusaPooledConnection handle" + (closed ? " (closed)" : "") + " on " + physical;
                case "isWrapperFor":
                    return ((Class<?>) args[0]).isInstance(proxy) || physical.isWrapperFor((Class<?>) args[0]);
                case "unwrap":
                    if (((Class<?>) args[0]).isInstance(proxy)) {
                        return proxy;
                    }
                    break;
                default:
                    break;
            }
            if (closed) {
                throw new SQLException("nusadb: the connection handle is closed", "08003");
            }
            if (xaActive() && ("commit".equals(name) || "rollback".equals(name) && (args == null || args.length == 0)
                    || "setAutoCommit".equals(name) && Boolean.TRUE.equals(args[0]))) {
                throw new SQLException("nusadb: " + name + " is not allowed while an XA transaction is active;"
                        + " the transaction manager ends it", "2D000");
            }
            try {
                return method.invoke(physical, args);
            } catch (InvocationTargetException ite) {
                Throwable t = ite.getCause();
                if (t instanceof SQLException se && (physical.isClosed()
                        || se.getSQLState() != null && se.getSQLState().startsWith("08"))) {
                    fireError(se);
                }
                throw t;
            }
        }
    }
}
