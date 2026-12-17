package jp.poteto.economy.storage;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * One SQLite file used by one server. A single connection is shared; the store's lock makes
 * sure only one call uses it at a time.
 */
public final class SqliteDatabase implements Database {
    private final File file;
    private final Connection connection;

    public SqliteDatabase(File file) throws SQLException {
        this.file = file;
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=5000");
        }
    }

    @Override public Dialect dialect() { return Dialect.SQLITE; }

    @Override public Connection acquire() { return connection; }

    @Override public void release(Connection c) { /* shared connection stays open */ }

    @Override public String describe() { return "SQLite " + file.getName(); }

    @Override public void close() throws SQLException { connection.close(); }
}
