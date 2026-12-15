package jp.poteto.economy;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * SQLite-backed account + ledger storage.
 * Every balance change is written to the ledger in the same transaction,
 * so the ledger is the audit trail for all money movement.
 */
public final class EconomyStore implements AutoCloseable {
    public record Account(UUID uuid, String name, long balance) {}
    public record LedgerEntry(long id, long timestamp, UUID uuid, long delta, long balanceAfter,
                              String type, UUID counterparty, String reason) {}

    public enum TransferResult { OK, INSUFFICIENT, NO_ACCOUNT }

    private final Connection connection;
    private final long initialBalance;

    public EconomyStore(File dbFile, long initialBalance) throws SQLException {
        this.initialBalance = initialBalance;
        String url = "jdbc:sqlite:" + dbFile.getAbsolutePath();
        this.connection = DriverManager.getConnection(url);
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS accounts (
                      uuid TEXT PRIMARY KEY,
                      name TEXT NOT NULL,
                      balance INTEGER NOT NULL CHECK (balance >= 0),
                      created_at INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS ledger (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      ts INTEGER NOT NULL,
                      uuid TEXT NOT NULL,
                      delta INTEGER NOT NULL,
                      balance_after INTEGER NOT NULL,
                      type TEXT NOT NULL,
                      counterparty TEXT,
                      reason TEXT
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_ledger_uuid ON ledger(uuid, id DESC)");
        }
    }

    /** Creates the account with the initial balance if missing; refreshes the stored name. */
    public synchronized Account ensureAccount(UUID uuid, String name) throws SQLException {
        Account existing = getAccount(uuid);
        long now = System.currentTimeMillis();
        if (existing == null) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement ps = connection.prepareStatement(
                        "INSERT INTO accounts(uuid,name,balance,created_at,updated_at) VALUES(?,?,?,?,?)")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, name);
                    ps.setLong(3, initialBalance);
                    ps.setLong(4, now);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                }
                insertLedger(uuid, initialBalance, initialBalance, "INITIAL", null, "initial balance");
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
            return new Account(uuid, name, initialBalance);
        }
        if (!existing.name().equals(name)) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "UPDATE accounts SET name=?, updated_at=? WHERE uuid=?")) {
                ps.setString(1, name);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.executeUpdate();
            }
            return new Account(uuid, name, existing.balance());
        }
        return existing;
    }

    public synchronized Account getAccount(UUID uuid) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT name, balance FROM accounts WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Account(uuid, rs.getString(1), rs.getLong(2));
            }
        }
    }

    public synchronized Account getAccountByName(String name) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT uuid, name, balance FROM accounts WHERE name=? COLLATE NOCASE")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Account(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3));
            }
        }
    }

    /** Atomic player-to-player transfer; both sides and both ledger rows commit together. */
    public synchronized TransferResult transfer(UUID from, UUID to, long amount, String reason)
            throws SQLException {
        Account sender = getAccount(from);
        Account receiver = getAccount(to);
        if (sender == null || receiver == null) return TransferResult.NO_ACCOUNT;
        if (sender.balance() < amount) return TransferResult.INSUFFICIENT;

        connection.setAutoCommit(false);
        try {
            long now = System.currentTimeMillis();
            updateBalance(from, sender.balance() - amount, now);
            updateBalance(to, receiver.balance() + amount, now);
            insertLedger(from, -amount, sender.balance() - amount, "PAY_OUT", to, reason);
            insertLedger(to, amount, receiver.balance() + amount, "PAY_IN", from, reason);
            connection.commit();
            return TransferResult.OK;
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** Admin adjustment. delta may be negative; resulting balance is clamped at zero. Returns new balance, or -1 if no account. */
    public synchronized long adjust(UUID uuid, long delta, String type, String reason) throws SQLException {
        Account account = getAccount(uuid);
        if (account == null) return -1;
        long newBalance = Math.max(0, account.balance() + delta);
        long applied = newBalance - account.balance();
        connection.setAutoCommit(false);
        try {
            updateBalance(uuid, newBalance, System.currentTimeMillis());
            insertLedger(uuid, applied, newBalance, type, null, reason);
            connection.commit();
            return newBalance;
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized long setBalance(UUID uuid, long target, String type, String reason) throws SQLException {
        Account account = getAccount(uuid);
        if (account == null) return -1;
        return adjust(uuid, target - account.balance(), type, reason);
    }

    public synchronized List<Account> topBalances(int limit, int offset) throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT uuid, name, balance FROM accounts ORDER BY balance DESC, name ASC LIMIT ? OFFSET ?")) {
            ps.setInt(1, limit);
            ps.setInt(2, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Account(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3)));
                }
            }
        }
        return out;
    }

    public synchronized List<LedgerEntry> history(UUID uuid, int limit) throws SQLException {
        List<LedgerEntry> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id, ts, delta, balance_after, type, counterparty, reason FROM ledger "
                        + "WHERE uuid=? ORDER BY id DESC LIMIT ?")) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String cp = rs.getString(6);
                    out.add(new LedgerEntry(rs.getLong(1), rs.getLong(2), uuid, rs.getLong(3),
                            rs.getLong(4), rs.getString(5),
                            cp == null ? null : UUID.fromString(cp), rs.getString(7)));
                }
            }
        }
        return out;
    }

    private void updateBalance(UUID uuid, long balance, long now) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE accounts SET balance=?, updated_at=? WHERE uuid=?")) {
            ps.setLong(1, balance);
            ps.setLong(2, now);
            ps.setString(3, uuid.toString());
            ps.executeUpdate();
        }
    }

    private void insertLedger(UUID uuid, long delta, long balanceAfter, String type,
                              UUID counterparty, String reason) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO ledger(ts,uuid,delta,balance_after,type,counterparty,reason) VALUES(?,?,?,?,?,?,?)")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, uuid.toString());
            ps.setLong(3, delta);
            ps.setLong(4, balanceAfter);
            ps.setString(5, type);
            ps.setString(6, counterparty == null ? null : counterparty.toString());
            ps.setString(7, reason);
            ps.executeUpdate();
        }
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
