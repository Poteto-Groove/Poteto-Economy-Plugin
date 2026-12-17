package jp.poteto.economy;

import jp.poteto.economy.storage.MariaDbDatabase;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mariadb.MariaDBContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * One MariaDB container shared by every MariaDB test in the run (Testcontainers stops it when
 * the JVM exits). Without Docker the tests are skipped locally but fail on CI, so CI never
 * passes without having run them.
 */
final class MariaDbTestSupport {
    static final String IMAGE = "mariadb:11.8";

    private static MariaDBContainer container;

    private MariaDbTestSupport() {
    }

    static synchronized MariaDbDatabase.Settings settings() {
        if (container == null) {
            if (!DockerClientFactory.instance().isDockerAvailable()) {
                if (System.getenv("CI") != null) {
                    Assertions.fail("Docker is not available, so the MariaDB tests cannot run on CI");
                }
                Assumptions.abort("Docker is not available; MariaDB tests skipped");
            }
            MariaDBContainer c = new MariaDBContainer(IMAGE);
            c.start();
            container = c;
        }
        return new MariaDbDatabase.Settings(container.getHost(), container.getMappedPort(3306),
                container.getDatabaseName(), container.getUsername(), container.getPassword(), 4, "");
    }

    /** Drops the plugin's tables so the next store starts from an empty database. */
    static void dropTables() throws SQLException {
        MariaDbDatabase.Settings s = settings();
        try (Connection c = DriverManager.getConnection(s.jdbcUrl(), s.username(), s.password());
             Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS ledger, accounts, meta");
        }
    }

    static EconomyStore openStore(long initialBalance) throws SQLException {
        return new EconomyStore(new MariaDbDatabase(settings()), initialBalance);
    }
}
