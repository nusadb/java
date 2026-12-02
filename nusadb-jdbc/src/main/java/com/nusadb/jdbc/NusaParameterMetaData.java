package com.nusadb.jdbc;

import java.sql.ParameterMetaData;
import java.sql.SQLException;
import java.sql.Types;

/**
 * A prepared statement's parameters, as the server's {@code ParameterDescription} reports them:
 * their number. The Nusa Wire Protocol does not carry the parameter types there, so every
 * parameter is reported as an IN parameter of unknown type ({@link Types#OTHER}, class
 * {@code java.lang.Object}) rather than a guessed one; {@code setNull(i, Types.OTHER)} and
 * {@code setObject} work with it.
 */
final class NusaParameterMetaData implements ParameterMetaData {
    private final int count;
    /** The JDBC index of a {@code {? = call ..}} return value, which is an OUT parameter; 0 if none. */
    private final int returnIndex;

    NusaParameterMetaData(int count, int returnIndex) {
        this.count = count;
        this.returnIndex = returnIndex;
    }

    private void check(int param) throws SQLException {
        if (param < 1 || param > count) {
            throw new SQLException("nusadb: parameter index " + param + " is out of range 1.." + count, "07009");
        }
    }

    @Override
    public int getParameterCount() {
        return count;
    }

    @Override
    public int isNullable(int param) throws SQLException {
        check(param);
        return parameterNullableUnknown;
    }

    @Override
    public boolean isSigned(int param) throws SQLException {
        check(param);
        return false;
    }

    @Override
    public int getPrecision(int param) throws SQLException {
        check(param);
        return 0;
    }

    @Override
    public int getScale(int param) throws SQLException {
        check(param);
        return 0;
    }

    @Override
    public int getParameterType(int param) throws SQLException {
        check(param);
        return Types.OTHER;
    }

    @Override
    public String getParameterTypeName(int param) throws SQLException {
        check(param);
        return "unknown";
    }

    @Override
    public String getParameterClassName(int param) throws SQLException {
        check(param);
        return Object.class.getName();
    }

    @Override
    public int getParameterMode(int param) throws SQLException {
        check(param);
        return param == returnIndex ? parameterModeOut : parameterModeIn;
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("nusadb: not a wrapper for " + iface.getName(), "HY000");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
