package jp.poteto.economy.storage;

import java.sql.Connection;
import java.sql.SQLException;

/** Where {@link jp.poteto.economy.EconomyStore} gets its connections. */
public interface Database extends AutoCloseable {
    Dialect dialect();

    /** A connection in auto-commit mode. Give it back with {@link #release}. */
    Connection acquire() throws SQLException;

    void release(Connection connection) throws SQLException;

    /** Short description for logs, without passwords. */
    String describe();

    @Override
    void close() throws SQLException;
}
