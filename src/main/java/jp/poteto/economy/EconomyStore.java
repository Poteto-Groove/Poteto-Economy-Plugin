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
 *
 * <p>All public methods are {@code synchronized} on this store, so each one is atomic with
 * respect to every other call, from any thread. Balance checks and the matching update always
 * happen inside a single call; callers must not split a "check then change" across two calls.
 *
 * <p>Names: an account's {@code name} is the last name seen for that UUID. Minecraft names can
 * be renamed and later taken by someone else, so several accounts may hold the same name.
 * {@code name_current} marks the account that most recently joined with that name; only those
 * are returned by {@link #findCurrentByName(String)}.
 */
public final class EconomyStore implements AutoCloseable {
    public record Account(UUID uuid, String name, long balance) {}
    public record LedgerEntry(long id, long timestamp, UUID uuid, long delta, long balanceAfter,
                              String type, UUID counterparty, String reason) {}

    public enum Result {
        OK,
        /** Not enough money for a withdrawal or transfer. Nothing was changed. */
        INSUFFICIENT,
        /** One of the accounts does not exist. Nothing was changed. */
        NO_ACCOUNT,
        /** Amount was zero or negative. Nothing was changed. */
        INVALID_AMOUNT,
        /** Sender and receiver are the same account. Nothing was changed. */
        SAME_ACCOUNT,
        /** The resulting balance would not fit in a long. Nothing was changed. */
        OVERFLOW
    }

    /** Outcome of a single-account change. {@code balance} is the new balance when OK, else -1. */
    public record Change(Result result, long balance) {
        static Change fail(Result result) { return new Change(result, -1); }
        public boolean ok() { return result == Result.OK; }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    private final Connection connection;
    private final long initialBalance;

    public EconomyStore(File dbFile, long initialBalance) throws SQLException {
        this.initialBalance = initialBalance;
        String url = "jdbc:sqlite:" + dbFile.getAbsolutePath();
        this.connection = DriverManager.getConnection(url);
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=5000");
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
            if (!hasColumn(st, "accounts", "name_current")) {
                // Added after the MVP. Existing rows start as current; if two of them share a
                // name, lookups report it as ambiguous until one of the players joins again.
                st.execute("ALTER TABLE accounts ADD COLUMN name_current INTEGER NOT NULL DEFAULT 1");
            }
            st.execute("CREATE INDEX IF NOT EXISTS idx_accounts_name ON accounts(name COLLATE NOCASE)");
        }
    }

    private static boolean hasColumn(Statement st, String table, String column) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return true;
            }
        }
        return false;
    }

    /**
     * Creates the account with the initial balance if missing, refreshes the stored name, and
     * marks this account as the current holder of that name (any other account that still has
     * the same name is marked stale). Call this with the name of a player who is online now.
     */
    public synchronized Account ensureAccount(UUID uuid, String name) throws SQLException {
        return inTransaction(() -> {
            Account existing = getAccount(uuid);
            long now = System.currentTimeMillis();
            if (existing == null) {
                try (PreparedStatement ps = connection.prepareStatement(
                        "INSERT INTO accounts(uuid,name,balance,created_at,updated_at,name_current) "
                                + "VALUES(?,?,?,?,?,1)")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, name);
                    ps.setLong(3, initialBalance);
                    ps.setLong(4, now);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                }
                insertLedger(uuid, initialBalance, initialBalance, "INITIAL", null, "initial balance");
            } else {
                try (PreparedStatement ps = connection.prepareStatement(
                        "UPDATE accounts SET name=?, name_current=1, updated_at=? "
                                + "WHERE uuid=? AND (name<>? OR name_current<>1)")) {
                    ps.setString(1, name);
                    ps.setLong(2, now);
                    ps.setString(3, uuid.toString());
                    ps.setString(4, name);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "UPDATE accounts SET name_current=0 "
                            + "WHERE name=? COLLATE NOCASE AND uuid<>? AND name_current=1")) {
                ps.setString(1, name);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
            return existing == null
                    ? new Account(uuid, name, initialBalance)
                    : new Account(uuid, name, existing.balance());
        });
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

    /**
     * Accounts that currently hold {@code name} (case-insensitive). Normally zero or one; more
     * than one means the name is ambiguous (old data from before name tracking) and callers
     * must not pick one of them.
     */
    public synchronized List<Account> findCurrentByName(String name) throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT uuid, name, balance FROM accounts WHERE name=? COLLATE NOCASE AND name_current=1")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Account(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3)));
                }
            }
        }
        return out;
    }

    /** Atomic player-to-player transfer; both sides and both ledger rows commit together. */
    public synchronized Result transfer(UUID from, UUID to, long amount, String reason)
            throws SQLException {
        if (amount <= 0) return Result.INVALID_AMOUNT;
        if (from.equals(to)) return Result.SAME_ACCOUNT;
        return inTransaction(() -> {
            Account sender = getAccount(from);
            Account receiver = getAccount(to);
            if (sender == null || receiver == null) return Result.NO_ACCOUNT;
            if (sender.balance() < amount) return Result.INSUFFICIENT;
            long receiverAfter;
            try {
                receiverAfter = Math.addExact(receiver.balance(), amount);
            } catch (ArithmeticException e) {
                return Result.OVERFLOW;
            }
            long senderAfter = sender.balance() - amount;
            long now = System.currentTimeMillis();
            updateBalance(from, senderAfter, now);
            updateBalance(to, receiverAfter, now);
            insertLedger(from, -amount, senderAfter, "PAY_OUT", to, reason);
            insertLedger(to, amount, receiverAfter, "PAY_IN", from, reason);
            return Result.OK;
        });
    }

    /** Adds {@code amount} (must be positive). Fails with OVERFLOW instead of wrapping around. */
    public synchronized Change deposit(UUID uuid, long amount, String type, String reason)
            throws SQLException {
        if (amount <= 0) return Change.fail(Result.INVALID_AMOUNT);
        return inTransaction(() -> {
            Account account = getAccount(uuid);
            if (account == null) return Change.fail(Result.NO_ACCOUNT);
            long after;
            try {
                after = Math.addExact(account.balance(), amount);
            } catch (ArithmeticException e) {
                return Change.fail(Result.OVERFLOW);
            }
            updateBalance(uuid, after, System.currentTimeMillis());
            insertLedger(uuid, amount, after, type, null, reason);
            return new Change(Result.OK, after);
        });
    }

    /**
     * Takes exactly {@code amount} (must be positive), or nothing at all if the balance is too
     * low. The check and the update happen in one call, so concurrent withdrawals can never
     * take more than the account holds.
     */
    public synchronized Change withdraw(UUID uuid, long amount, String type, String reason)
            throws SQLException {
        if (amount <= 0) return Change.fail(Result.INVALID_AMOUNT);
        return inTransaction(() -> {
            Account account = getAccount(uuid);
            if (account == null) return Change.fail(Result.NO_ACCOUNT);
            if (account.balance() < amount) return Change.fail(Result.INSUFFICIENT);
            long after = account.balance() - amount;
            updateBalance(uuid, after, System.currentTimeMillis());
            insertLedger(uuid, -amount, after, type, null, reason);
            return new Change(Result.OK, after);
        });
    }

    /**
     * Admin adjustment. delta may be negative; the resulting balance is clamped at zero (an admin
     * "take" of more than the balance empties the account). Positive deltas fail with OVERFLOW
     * instead of wrapping around.
     */
    public synchronized Change adjust(UUID uuid, long delta, String type, String reason) throws SQLException {
        return inTransaction(() -> {
            Account account = getAccount(uuid);
            if (account == null) return Change.fail(Result.NO_ACCOUNT);
            long newBalance;
            if (delta >= 0) {
                try {
                    newBalance = Math.addExact(account.balance(), delta);
                } catch (ArithmeticException e) {
                    return Change.fail(Result.OVERFLOW);
                }
            } else {
                // balance >= 0 and delta < 0, so this subtraction cannot overflow.
                newBalance = Math.max(0, account.balance() + delta);
            }
            long applied = newBalance - account.balance();
            updateBalance(uuid, newBalance, System.currentTimeMillis());
            insertLedger(uuid, applied, newBalance, type, null, reason);
            return new Change(Result.OK, newBalance);
        });
    }

    /** Admin set. {@code target} must be zero or more. */
    public synchronized Change setBalance(UUID uuid, long target, String type, String reason) throws SQLException {
        if (target < 0) return Change.fail(Result.INVALID_AMOUNT);
        Account account = getAccount(uuid);
        if (account == null) return Change.fail(Result.NO_ACCOUNT);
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

    /**
     * Runs {@code work} in one transaction. Nested calls (e.g. setBalance -> adjust) join the
     * outer transaction. Rolls back on SQLException or RuntimeException.
     */
    private <T> T inTransaction(SqlWork<T> work) throws SQLException {
        if (!connection.getAutoCommit()) {
            return work.run();
        }
        connection.setAutoCommit(false);
        try {
            T result = work.run();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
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
    public synchronized void close() throws SQLException {
        connection.close();
    }
}
