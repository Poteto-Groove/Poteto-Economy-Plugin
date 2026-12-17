package jp.poteto.economy.storage;

import java.sql.SQLException;
import java.util.List;

/** The SQL that differs between the supported databases. */
public enum Dialect {
    SQLITE {
        @Override public List<String> createTables() {
            return List.of(
                    """
                    CREATE TABLE IF NOT EXISTS accounts (
                      uuid TEXT PRIMARY KEY,
                      name TEXT NOT NULL,
                      balance INTEGER NOT NULL CHECK (balance >= 0),
                      created_at INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL
                    )""",
                    """
                    CREATE TABLE IF NOT EXISTS ledger (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      ts INTEGER NOT NULL,
                      uuid TEXT NOT NULL,
                      delta INTEGER NOT NULL,
                      balance_after INTEGER NOT NULL,
                      type TEXT NOT NULL,
                      counterparty TEXT,
                      reason TEXT
                    )""",
                    "CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT)");
        }
        @Override public boolean isDuplicateKey(SQLException e) {
            String m = String.valueOf(e.getMessage());
            return m.contains("UNIQUE constraint failed") || m.contains("PRIMARY KEY constraint failed");
        }
        @Override public String nameEquals() { return "name=? COLLATE NOCASE"; }
        @Override public String nameDiffersExactly() { return "name<>?"; }
        @Override public String forUpdate() { return ""; }
        @Override public boolean isRetryable(SQLException e) { return false; }
    },

    /** MariaDB 10.5+ (InnoDB). MySQL 8 uses the same SQL but is not tested. */
    MARIADB {
        @Override public List<String> createTables() {
            return List.of(
                    """
                    CREATE TABLE IF NOT EXISTS accounts (
                      uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
                      name VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
                      balance BIGINT NOT NULL CHECK (balance >= 0),
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      name_current TINYINT NOT NULL DEFAULT 1,
                      kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PLAYER',
                      account_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
                      owner CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                      UNIQUE KEY idx_accounts_key (account_key),
                      KEY idx_accounts_name (name)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
                    """
                    CREATE TABLE IF NOT EXISTS ledger (
                      id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      ts BIGINT NOT NULL,
                      uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                      delta BIGINT NOT NULL,
                      balance_after BIGINT NOT NULL,
                      type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                      counterparty CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                      reason TEXT CHARACTER SET utf8mb4 NULL,
                      tx_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                      KEY idx_ledger_uuid (uuid, id),
                      KEY idx_ledger_tx (tx_id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""",
                    """
                    CREATE TABLE IF NOT EXISTS meta (
                      k VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
                      v TEXT CHARACTER SET utf8mb4 NULL
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        }
        @Override public boolean isDuplicateKey(SQLException e) { return e.getErrorCode() == 1062; }
        // The name column's collation is case-insensitive.
        @Override public String nameEquals() { return "name=?"; }
        @Override public String nameDiffersExactly() { return "CAST(name AS BINARY)<>CAST(? AS BINARY)"; }
        @Override public String forUpdate() { return " FOR UPDATE"; }
        @Override public boolean isRetryable(SQLException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof SQLException s && (s.getErrorCode() == 1213 || "40001".equals(s.getSQLState()))) {
                    return true; // deadlock: InnoDB rolled the transaction back, so it is safe to run again
                }
            }
            return false;
        }
    };

    /** CREATE TABLE statements; each is safe to run again on an existing database. */
    public abstract List<String> createTables();

    /** True when an INSERT failed because the primary key or a unique key already exists. */
    public abstract boolean isDuplicateKey(SQLException e);

    /** Case-insensitive match of the {@code name} column against one parameter. */
    public abstract String nameEquals();

    /** True when the {@code name} column differs from one parameter, case included. */
    public abstract String nameDiffersExactly();

    /** Suffix that locks the selected rows until the transaction ends ("" if not needed). */
    public abstract String forUpdate();

    /** True when the whole transaction can safely be run again (e.g. a deadlock). */
    public abstract boolean isRetryable(SQLException e);
}
