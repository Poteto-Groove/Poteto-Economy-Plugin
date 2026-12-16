package jp.poteto.economy;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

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
 *
 * <p>Non-player accounts ({@link AccountKind#SYSTEM}, {@link AccountKind#BUSINESS}) are found by
 * a unique key such as {@code "fund_pool"}. Their UUID is derived from the key (a version 3
 * UUID), so it never collides with a player's UUID (version 4 online, version 3 of
 * "OfflinePlayer:name" offline) and is the same on every server.
 */
public final class EconomyStore implements AutoCloseable {
    public record Account(UUID uuid, String name, long balance, AccountKind kind, String key, UUID owner) {
        public Account(UUID uuid, String name, long balance) {
            this(uuid, name, balance, AccountKind.PLAYER, null, null);
        }
    }

    public record LedgerEntry(long id, long timestamp, UUID uuid, long delta, long balanceAfter,
                              String type, UUID counterparty, String reason, String txId) {}

    /** One account's change inside a committed transaction. */
    public record Posting(UUID account, long delta, long balanceAfter, String entryType, UUID counterparty) {}

    /** A committed transaction, reported to the {@link #setListener listener}. */
    public record Transaction(String txId, long timestamp, String type, String reason, List<Posting> postings) {}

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
        OVERFLOW,
        /** The account still holds money, or is a player account, so it cannot be closed. */
        NOT_ALLOWED
    }

    /** Outcome of a single-account change. {@code balance} is the new balance when OK, else -1. */
    public record Change(Result result, long balance) {
        static Change fail(Result result) { return new Change(result, -1); }
        public boolean ok() { return result == Result.OK; }
    }

    public enum ImportResult {
        /** No account existed; it was created with the imported balance. */
        CREATED,
        /** The account had only its initial balance; that was replaced by the imported balance. */
        UPDATED,
        /** The account was already imported before. Nothing was changed. */
        ALREADY_IMPORTED,
        /** The account already has other activity here, so it was left alone. */
        HAS_ACTIVITY
    }

    public static final String IMPORT_TYPE = "IMPORT_ESSENTIALS";

    @FunctionalInterface
    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    private static final int MAX_KEY_LENGTH = 100;

    private final Connection connection;
    private final long initialBalance;
    private volatile Consumer<Transaction> listener;

    // State of the transaction in progress; only touched while holding this store's lock.
    private String txId;
    private String txType;
    private String txReason;
    private List<Posting> txPostings;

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
            // Columns added after the MVP. Existing rows get the defaults.
            if (!hasColumn(st, "accounts", "name_current")) {
                // If two existing rows share a name, lookups report it as ambiguous until one
                // of the players joins again.
                st.execute("ALTER TABLE accounts ADD COLUMN name_current INTEGER NOT NULL DEFAULT 1");
            }
            if (!hasColumn(st, "accounts", "kind")) {
                st.execute("ALTER TABLE accounts ADD COLUMN kind TEXT NOT NULL DEFAULT 'PLAYER'");
            }
            if (!hasColumn(st, "accounts", "account_key")) {
                st.execute("ALTER TABLE accounts ADD COLUMN account_key TEXT");
            }
            if (!hasColumn(st, "accounts", "owner")) {
                st.execute("ALTER TABLE accounts ADD COLUMN owner TEXT");
            }
            if (!hasColumn(st, "ledger", "tx_id")) {
                st.execute("ALTER TABLE ledger ADD COLUMN tx_id TEXT");
            }
            st.execute("CREATE INDEX IF NOT EXISTS idx_accounts_name ON accounts(name COLLATE NOCASE)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_accounts_key ON accounts(account_key)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_ledger_tx ON ledger(tx_id)");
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
     * Called after each committed change, on the thread that made the change, while this store's
     * lock is held: keep it short and hand the work to another thread.
     */
    public void setListener(Consumer<Transaction> listener) {
        this.listener = listener;
    }

    /** The UUID used for the non-player account with this key. */
    public static UUID uuidForKey(String key) {
        return UUID.nameUUIDFromBytes(("PotetoEconomy:account:" + key).getBytes(StandardCharsets.UTF_8));
    }

    // ---------- players ----------

    /**
     * Creates the account with the initial balance if missing, refreshes the stored name, and
     * marks this account as the current holder of that name (any other account that still has
     * the same name is marked stale). Call this with the name of a player who is online now.
     */
    public synchronized Account ensureAccount(UUID uuid, String name) throws SQLException {
        return inTransaction("OPEN", null, () -> {
            Account existing = getAccount(uuid);
            long now = System.currentTimeMillis();
            if (existing == null) {
                insertPlayer(uuid, name, initialBalance, true, now);
                insertLedger(uuid, initialBalance, initialBalance, "INITIAL", null, "initial balance");
            } else {
                try (PreparedStatement ps = connection.prepareStatement(
                        "UPDATE accounts SET name=?, name_current=1, updated_at=? "
                                + "WHERE uuid=? AND kind='PLAYER' AND (name<>? OR name_current<>1)")) {
                    ps.setString(1, name);
                    ps.setLong(2, now);
                    ps.setString(3, uuid.toString());
                    ps.setString(4, name);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "UPDATE accounts SET name_current=0 WHERE name=? COLLATE NOCASE AND uuid<>? "
                            + "AND kind='PLAYER' AND name_current=1")) {
                ps.setString(1, name);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
            return existing == null
                    ? new Account(uuid, name, initialBalance)
                    : new Account(uuid, name, existing.balance());
        });
    }

    /**
     * Creates a player account with the initial balance if it is missing, without taking the
     * name away from anyone: use it when the player may not be online (for example a plugin
     * paying an offline player). Returns the existing or new account.
     */
    public synchronized Account createPlayerIfMissing(UUID uuid, String name) throws SQLException {
        return inTransaction("OPEN", null, () -> {
            Account existing = getAccount(uuid);
            if (existing != null) return existing;
            String stored = name == null ? uuid.toString() : name;
            insertPlayer(uuid, stored, initialBalance, !nameHasCurrentHolder(stored), System.currentTimeMillis());
            insertLedger(uuid, initialBalance, initialBalance, "INITIAL", null, "initial balance");
            return new Account(uuid, stored, initialBalance);
        });
    }

    private boolean nameHasCurrentHolder(String name) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM accounts WHERE name=? COLLATE NOCASE AND kind='PLAYER' AND name_current=1 LIMIT 1")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void insertPlayer(UUID uuid, String name, long balance, boolean current, long now) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO accounts(uuid,name,balance,created_at,updated_at,name_current,kind) "
                        + "VALUES(?,?,?,?,?,?,'PLAYER')")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, name);
            ps.setLong(3, balance);
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.setInt(6, current ? 1 : 0);
            ps.executeUpdate();
        }
    }

    private static final String ACCOUNT_COLUMNS = "uuid, name, balance, kind, account_key, owner";

    private static Account readAccount(ResultSet rs) throws SQLException {
        String owner = rs.getString(6);
        return new Account(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3),
                AccountKind.valueOf(rs.getString(4)), rs.getString(5),
                owner == null ? null : UUID.fromString(owner));
    }

    public synchronized Account getAccount(UUID uuid) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readAccount(rs) : null;
            }
        }
    }

    /**
     * Player accounts that currently hold {@code name} (case-insensitive). Normally zero or one;
     * more than one means the name is ambiguous (old data from before name tracking) and callers
     * must not pick one of them.
     */
    public synchronized List<Account> findCurrentByName(String name) throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM accounts "
                        + "WHERE name=? COLLATE NOCASE AND kind='PLAYER' AND name_current=1")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readAccount(rs));
            }
        }
        return out;
    }

    // ---------- non-player accounts ----------

    /**
     * Returns the non-player account with this key, creating it with a balance of 0 if missing.
     * An existing account keeps its name, kind and owner.
     *
     * @param key   unique, case-sensitive id chosen by the caller, e.g. {@code "fund_pool"} or
     *              {@code "shop:steves_bakery"}; 1 to 100 characters, no control characters
     * @param kind  SYSTEM or BUSINESS
     * @param name  name to show for the account
     * @param owner owning player, or null
     */
    public synchronized Account openAccount(String key, AccountKind kind, String name, UUID owner)
            throws SQLException {
        validateKey(key);
        if (kind == null || kind == AccountKind.PLAYER) {
            throw new IllegalArgumentException("kind must be SYSTEM or BUSINESS");
        }
        if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
        return inTransaction("OPEN", null, () -> {
            Account existing = getAccountByKey(key);
            if (existing != null) return existing;
            UUID uuid = uuidForKey(key);
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO accounts(uuid,name,balance,created_at,updated_at,name_current,kind,account_key,owner) "
                            + "VALUES(?,?,0,?,?,0,?,?,?)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, name);
                ps.setLong(3, now);
                ps.setLong(4, now);
                ps.setString(5, kind.name());
                ps.setString(6, key);
                ps.setString(7, owner == null ? null : owner.toString());
                ps.executeUpdate();
            }
            insertLedger(uuid, 0, 0, "OPEN", owner, "opened " + kind.name().toLowerCase() + " account");
            return new Account(uuid, name, 0, kind, key, owner);
        });
    }

    private static void validateKey(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("key must be 1 to " + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < key.length(); i++) {
            if (Character.isISOControl(key.charAt(i))) {
                throw new IllegalArgumentException("key must not contain control characters");
            }
        }
    }

    public synchronized Account getAccountByKey(String key) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE account_key=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readAccount(rs) : null;
            }
        }
    }

    /** Non-player accounts whose key starts with {@code prefix} (may be empty), ordered by key. */
    public synchronized List<Account> accountsWithKeyPrefix(String prefix) throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE account_key IS NOT NULL "
                        + "AND substr(account_key, 1, ?) = ? ORDER BY account_key")) {
            ps.setInt(1, prefix.length());
            ps.setString(2, prefix);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readAccount(rs));
            }
        }
        return out;
    }

    /**
     * Removes an empty non-player account. Its ledger rows stay. Returns NOT_ALLOWED for a
     * player account or one that still holds money.
     */
    public synchronized Result closeAccount(UUID uuid, String reason) throws SQLException {
        return inTransaction("CLOSE", reason, () -> {
            Account account = getAccount(uuid);
            if (account == null) return Result.NO_ACCOUNT;
            if (account.kind() == AccountKind.PLAYER || account.balance() != 0) return Result.NOT_ALLOWED;
            insertLedger(uuid, 0, 0, "CLOSE", null, reason);
            try (PreparedStatement ps = connection.prepareStatement("DELETE FROM accounts WHERE uuid=?")) {
                ps.setString(1, uuid.toString());
                ps.executeUpdate();
            }
            return Result.OK;
        });
    }

    // ---------- money movement ----------

    /** Atomic account-to-account transfer; both sides and both ledger rows commit together. */
    public synchronized Result transfer(UUID from, UUID to, long amount, String reason)
            throws SQLException {
        Map<UUID, Long> single = new LinkedHashMap<>();
        single.put(to, amount);
        return transferMany(from, single, "PAY", reason);
    }

    /**
     * Pays several accounts from one, all or nothing. Every amount must be positive, no receiver
     * may be the sender, and the sender must hold the sum. Writes a PAY_OUT row (sender) and a
     * PAY_IN row (receiver) per payout, all with the same transaction id.
     *
     * @param payouts receiver to amount, e.g. from {@link Splits#byWeights}; zero amounts are
     *                skipped
     * @param type    transaction type reported to listeners, e.g. "PAY" or "TAX_SPLIT"
     */
    public synchronized Result transferMany(UUID from, Map<UUID, Long> payouts, String type, String reason)
            throws SQLException {
        long total = 0;
        boolean any = false;
        for (Map.Entry<UUID, Long> e : payouts.entrySet()) {
            Long amount = e.getValue();
            if (e.getKey() == null || amount == null || amount < 0) return Result.INVALID_AMOUNT;
            if (amount == 0) continue;
            if (e.getKey().equals(from)) return Result.SAME_ACCOUNT;
            try {
                total = Math.addExact(total, amount);
            } catch (ArithmeticException ex) {
                return Result.OVERFLOW;
            }
            any = true;
        }
        if (!any) return Result.INVALID_AMOUNT;
        long sum = total;
        return inTransaction(type, reason, () -> {
            Account sender = getAccount(from);
            if (sender == null) return Result.NO_ACCOUNT;
            Map<UUID, Long> after = new LinkedHashMap<>();
            for (Map.Entry<UUID, Long> e : payouts.entrySet()) {
                if (e.getValue() == 0) continue;
                Account receiver = getAccount(e.getKey());
                if (receiver == null) return Result.NO_ACCOUNT;
                try {
                    after.put(e.getKey(), Math.addExact(receiver.balance(), e.getValue()));
                } catch (ArithmeticException ex) {
                    return Result.OVERFLOW;
                }
            }
            if (sender.balance() < sum) return Result.INSUFFICIENT;
            long now = System.currentTimeMillis();
            long senderBalance = sender.balance();
            updateBalance(from, senderBalance - sum, now);
            for (Map.Entry<UUID, Long> e : payouts.entrySet()) {
                long amount = e.getValue();
                if (amount == 0) continue;
                senderBalance -= amount;
                insertLedger(from, -amount, senderBalance, "PAY_OUT", e.getKey(), reason);
                updateBalance(e.getKey(), after.get(e.getKey()), now);
                insertLedger(e.getKey(), amount, after.get(e.getKey()), "PAY_IN", from, reason);
            }
            return Result.OK;
        });
    }

    /** Adds {@code amount} (must be positive). Fails with OVERFLOW instead of wrapping around. */
    public synchronized Change deposit(UUID uuid, long amount, String type, String reason)
            throws SQLException {
        if (amount <= 0) return Change.fail(Result.INVALID_AMOUNT);
        return inTransaction(type, reason, () -> {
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
        return inTransaction(type, reason, () -> {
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
        return inTransaction(type, reason, () -> {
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
        return inTransaction(type, reason, () -> {
            Account account = getAccount(uuid);
            if (account == null) return Change.fail(Result.NO_ACCOUNT);
            return adjust(uuid, target - account.balance(), type, reason);
        });
    }

    /**
     * One-shot import of a balance from another economy plugin. Only touches accounts that are
     * new here or still have nothing but their initial balance, and never imports the same
     * account twice, so running it again is harmless.
     */
    public synchronized ImportResult importBalance(UUID uuid, String name, long amount, String reason)
            throws SQLException {
        if (amount < 0) throw new IllegalArgumentException("amount must be zero or more");
        return inTransaction(IMPORT_TYPE, reason, () -> {
            ImportResult plan = previewImport(uuid);
            long now = System.currentTimeMillis();
            switch (plan) {
                case CREATED -> {
                    String stored = name == null ? uuid.toString() : name;
                    insertPlayer(uuid, stored, amount, !nameHasCurrentHolder(stored), now);
                    insertLedger(uuid, amount, amount, IMPORT_TYPE, null, reason);
                }
                case UPDATED -> {
                    Account account = getAccount(uuid);
                    updateBalance(uuid, amount, now);
                    insertLedger(uuid, amount - account.balance(), amount, IMPORT_TYPE, null, reason);
                }
                default -> { }
            }
            return plan;
        });
    }

    /** What {@link #importBalance} would do for this account, without changing anything. */
    public synchronized ImportResult previewImport(UUID uuid) throws SQLException {
        Account account = getAccount(uuid);
        if (account == null) return ImportResult.CREATED;
        boolean imported = false;
        boolean otherActivity = false;
        try (PreparedStatement ps = connection.prepareStatement("SELECT type FROM ledger WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String t = rs.getString(1);
                    if (IMPORT_TYPE.equals(t)) imported = true;
                    else if (!"INITIAL".equals(t)) otherActivity = true;
                }
            }
        }
        if (imported) return ImportResult.ALREADY_IMPORTED;
        if (otherActivity || account.kind() != AccountKind.PLAYER) return ImportResult.HAS_ACTIVITY;
        return ImportResult.UPDATED;
    }

    // ---------- queries ----------

    /** Richest player accounts (non-player accounts such as fund pools are left out). */
    public synchronized List<Account> topBalances(int limit, int offset) throws SQLException {
        List<Account> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE kind='PLAYER' "
                        + "ORDER BY balance DESC, name ASC LIMIT ? OFFSET ?")) {
            ps.setInt(1, limit);
            ps.setInt(2, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readAccount(rs));
            }
        }
        return out;
    }

    public synchronized List<LedgerEntry> history(UUID uuid, int limit) throws SQLException {
        List<LedgerEntry> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id, ts, delta, balance_after, type, counterparty, reason, tx_id FROM ledger "
                        + "WHERE uuid=? ORDER BY id DESC LIMIT ?")) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String cp = rs.getString(6);
                    out.add(new LedgerEntry(rs.getLong(1), rs.getLong(2), uuid, rs.getLong(3),
                            rs.getLong(4), rs.getString(5),
                            cp == null ? null : UUID.fromString(cp), rs.getString(7), rs.getString(8)));
                }
            }
        }
        return out;
    }

    // ---------- internals ----------

    /**
     * Runs {@code work} in one transaction. Nested calls (e.g. setBalance -> adjust) join the
     * outer transaction. Rolls back on SQLException or RuntimeException. After a commit that
     * changed balances, the listener gets one {@link Transaction}.
     */
    private <T> T inTransaction(String type, String reason, SqlWork<T> work) throws SQLException {
        if (!connection.getAutoCommit()) {
            return work.run();
        }
        connection.setAutoCommit(false);
        txId = UUID.randomUUID().toString();
        txType = type;
        txReason = reason;
        txPostings = new ArrayList<>();
        Transaction committed = null;
        try {
            T result = work.run();
            connection.commit();
            List<Posting> moved = txPostings.stream().filter(p -> p.delta() != 0).toList();
            if (!moved.isEmpty()) {
                committed = new Transaction(txId, System.currentTimeMillis(), txType, txReason, moved);
            }
            return result;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
            txId = null;
            txType = null;
            txReason = null;
            txPostings = null;
            notifyListener(committed);
        }
    }

    private void notifyListener(Transaction transaction) {
        Consumer<Transaction> l = listener;
        if (transaction == null || l == null) return;
        try {
            l.accept(transaction);
        } catch (RuntimeException ignored) {
            // A broken listener must not undo or fail a committed change.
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
                "INSERT INTO ledger(ts,uuid,delta,balance_after,type,counterparty,reason,tx_id) "
                        + "VALUES(?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, uuid.toString());
            ps.setLong(3, delta);
            ps.setLong(4, balanceAfter);
            ps.setString(5, type);
            ps.setString(6, counterparty == null ? null : counterparty.toString());
            ps.setString(7, reason);
            ps.setString(8, txId);
            ps.executeUpdate();
        }
        if (txPostings != null) {
            txPostings.add(new Posting(uuid, delta, balanceAfter, type, counterparty));
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        connection.close();
    }
}
