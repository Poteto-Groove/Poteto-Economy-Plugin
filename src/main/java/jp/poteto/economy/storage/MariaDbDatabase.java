package jp.poteto.economy.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * A MariaDB server shared by several Minecraft servers, through a small HikariCP pool.
 * Transactions use READ COMMITTED; balance changes lock the rows they touch (SELECT ... FOR
 * UPDATE), so two servers can never both spend the same money.
 */
public final class MariaDbDatabase implements Database {
    /** Connection settings. {@code options} is appended to the JDBC URL as its query string. */
    public record Settings(String host, int port, String database, String username, String password,
                           int poolSize, String options) {
        public String jdbcUrl() {
            String url = "jdbc:mariadb://" + host + ":" + port + "/" + database;
            return options == null || options.isBlank() ? url : url + "?" + options.strip();
        }
    }

    private final HikariDataSource pool;
    private final String description;

    public MariaDbDatabase(Settings settings) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("PotetoEconomy-MariaDB");
        config.setDriverClassName(org.mariadb.jdbc.Driver.class.getName());
        config.setJdbcUrl(settings.jdbcUrl());
        config.setUsername(settings.username());
        config.setPassword(settings.password());
        config.setMaximumPoolSize(Math.max(2, settings.poolSize()));
        config.setMinimumIdle(1);
        config.setConnectionTimeout(5_000);
        config.setKeepaliveTime(60_000);
        config.setAutoCommit(true);
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        this.pool = new HikariDataSource(config);
        this.description = "MariaDB " + settings.host() + ":" + settings.port() + "/" + settings.database();
    }

    @Override public Dialect dialect() { return Dialect.MARIADB; }

    @Override public Connection acquire() throws SQLException { return pool.getConnection(); }

    @Override public void release(Connection c) throws SQLException { c.close(); }

    @Override public String describe() { return description; }

    @Override public void close() { pool.close(); }
}
