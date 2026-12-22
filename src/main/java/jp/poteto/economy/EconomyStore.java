package jp.poteto.economy;

import jp.poteto.economy.storage.Database;
import jp.poteto.economy.storage.Dialect;
import jp.poteto.economy.storage.SqliteDatabase;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Account + ledger storage on SQLite (one server) or MariaDB (shared by several servers).
 * Every balance change is written to the ledger in the same transaction, so the ledger is the
 * audit trail for all money movement.
 *
 * <p>The database is the only source of truth: nothing is cached in memory, so every server
 * sharing a MariaDB database always sees the same balances. Each change locks the accounts it
 * touches (in UUID order, so two servers cannot deadlock each other on a pair of transfers; a
 * deadlock that InnoDB reports anyway is retried), then checks and updates them in one
 * transaction.
 *
 * <p>All public methods are {@code synchronized} on this store, so each one is atomic with
 * respect to every other call on this server, from any thread. Balance checks and the matching
 * update always happen inside a single call; callers must not split a "check then change" across
 * two calls.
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

    /** Outcome of {@link #copyFrom}. Counts are rows in each database before the copy. */
    public record CopyReport(Status status, long sourceAccounts, long sourceLedgerRows,
                             long targetAccounts, long targetLedgerRows, String previousCopy) {
        public enum Status {
            /** Nothing was changed; the copy would succeed. */
            READY,
            /** Everything was copied. */
            COPIED,
            /** This database already received a copy (see {@code previousCopy}). Nothing was changed. */
            ALREADY_COPIED,
            /** This database already has accounts or ledger rows. Nothing was changed. */
            TARGET_NOT_EMPTY
        }
    }

    static final String COPY_MARKER = "copied_from";

    @FunctionalInterface
    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    private static final int MAX_KEY_LENGTH = 100;
    private static final int MAX_NAME_LENGTH = 64;
    private static final Pattern TYPE = Pattern.compile("[A-Za-z0-9_]{1,32}");
    private static final int MAX_ATTEMPTS = 4;

    private final Database database;
    private final Dialect dialect;
    private final long initialBalance;
    private volatile Consumer<Transaction> listener;

    // The connection in use and the transaction in progress; only touched while holding this
    // store's lock.
    private Connection current;
    private boolean inTx;
    private String txId;
    private String txType;
    private String txReason;
    private List<Posting> txPostings;

    /** A store on the SQLite file {@code dbFile} (created if missing). */
    public EconomyStore(File dbFile, long initialBalance) throws SQLException {
        this(new SqliteDatabase(dbFile), initialBalance);
    }

    /** A store on {@code database}; creates the tables if missing. Closing the store closes it. */
    public EconomyStore(Database database, long initialBalance) throws SQLException {
        this.database = database;
        this.dialect = database.dialect();
        this.initialBalance = initialBalance;
        try {
            createSchema();
        } catch (SQLException | RuntimeException e) {
            try {
                database.close();
            } catch (SQLException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    private synchronized void createSchema() throws SQLException {
        read(() -> {
            try (Statement st = current.createStatement()) {
                for (String sql : dialect.createTables()) st.execute(sql);
                if (dialect == Dialect.SQLITE) {
                    // Columns added after the MVP. Existing rows get the defaults.
                    if (!hasColumn(st, "accounts", "name_current")) {
                        // If two existing rows share a name, lookups report it as ambiguous until
                        // one of the players joins again.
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
                    st.execute("CREATE INDEX IF NOT EXISTS idx_ledger_uuid ON ledger(uuid, id DESC)");
                    st.execute("CREATE INDEX IF NOT EXISTS idx_accounts_name ON accounts(name COLLATE NOCASE)");
                    st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_accounts_key ON accounts(account_key)");
                    st.execute("CREATE INDEX IF NOT EXISTS idx_ledger_tx ON ledger(tx_id)");
                }
            }
            return null;
        });
    }

    private static boolean hasColumn(Statement st, String table, String column) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return true;
            }
        }
        return false;
    }

    /** Which database this store uses, for logs. */
    public String describe() {
        return database.describe();
    }

    public Dialect dialect() {
        return dialect;
    }

    /**
     * Called after each committed change made through this store, on the thread that made the
     * change, while this store's lock is held: keep it short and hand the work to another thread.
     * Changes made by other servers sharing the database are not reported.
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
            long now = System.currentTimeMillis();
            if (insertPlayer(uuid, name, initialBalance, true, now)) {
                insertLedger(uuid, initialBalance, initialBalance, "INITIAL", null, "initial balance");
            } else {
                try (PreparedStatement ps = current.prepareStatement(
                        "UPDATE accounts SET name=?, name_current=1, updated_at=? "
                                + "WHERE uuid=? AND kind='PLAYER' AND (" + dialect.nameDiffersExactly()
                                + " OR name_current<>1)")) {
                    ps.setString(1, name);
                    ps.setLong(2, now);
                    ps.setString(3, uuid.toString());
                    ps.setString(4, name);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = current.prepareStatement(
                    "UPDATE accounts SET name_current=0 WHERE " + dialect.nameEquals() + " AND uuid<>? "
                            + "AND kind='PLAYER' AND name_current=1")) {
                ps.setString(1, name);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
            return getAccount(uuid);
        });
    }

    /**
     * Creates a player account with the initial balance if it is missing, without taking the
     * name away from anyone: use it when the player may not be online (for example a plugin
     * paying an offline player). Returns the existing or new account.
     */
    public synchronized Account createPlayerIfMissing(UUID uuid, String name) throws SQLException {
        return inTransaction("OPEN", null, () -> {
            String stored = name == null ? uuid.toString() : name;
            if (insertPlayer(uuid, stored, initialBalance, !nameHasCurrentHolder(stored), System.currentTimeMillis())) {
                insertLedger(uuid, initialBalance, initialBalance, "INITIAL", null, "initial balance");
            }
            return getAccount(uuid);
        });
    }

    private boolean nameHasCurrentHolder(String name) throws SQLException {
        try (PreparedStatement ps = current.prepareStatement(
                "SELECT 1 FROM accounts WHERE " + dialect.nameEquals()
                        + " AND kind='PLAYER' AND name_current=1 LIMIT 1")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Inserts a player row unless the UUID exists (here or on another server). True if inserted. */
    private boolean insertPlayer(UUID uuid, String name, long balance, boolean nameCurrent, long now) throws SQLException {
        try (PreparedStatement ps = current.prepareStatement(
                "INSERT INTO accounts(uuid,name,balance,created_at,updated_at,name_current,kind) "
                        + "VALUES(?,?,?,?,?,?,'PLAYER')")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, name);
            ps.setLong(3, balance);
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.setInt(6, nameCurrent ? 1 : 0);
            return insertUnlessExists(ps);
        }
    }

    /**
     * Runs an INSERT; false if the row already exists (for example another server created the
     * account a moment ago). The failed statement does not end the transaction.
     */
    private boolean insertUnlessExists(PreparedStatement ps) throws SQLException {
        try {
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            if (dialect.isDuplicateKey(e)) return false;
            throw e;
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
        return read(() -> {
            try (PreparedStatement ps = current.prepareStatement(
                    "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE uuid=?")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? readAccount(rs) : null;
                }
            }
        });
    }

    /**
     * Player accounts that currently hold {@code name} (case-insensitive). Normally zero or one;
     * more than one means the name is ambiguous (old data from before name tracking) and callers
     * must not pick one of them.
     */
    public synchronized List<Account> findCurrentByName(String name) throws SQLException {
        return read(() -> {
            List<Account> out = new ArrayList<>();
            try (PreparedStatement ps = current.prepareStatement(
                    "SELECT " + ACCOUNT_COLUMNS + " FROM accounts "
                            + "WHERE " + dialect.nameEquals() + " AND kind='PLAYER' AND name_current=1")) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(readAccount(rs));
                }
            }
            return out;
        });
    }

    // ---------- non-player accounts ----------

    /**
     * Returns the non-player account with this key, creating it with a balance of 0 if missing.
     * An existing account keeps its name, kind and owner.
     *
     * @param key   unique, case-sensitive id chosen by the caller, e.g. {@code "fund_pool"} or
     *              {@code "shop:steves_bakery"}; 1 to 100 characters, no control characters
     * @param kind  SYSTEM or BUSINESS
     * @param name  name to show for the account, 1 to 64 characters
     * @param owner owning player, or null
     */
    public synchronized Account openAccount(String key, AccountKind kind, String name, UUID owner)
            throws SQLException {
        validateKey(key);
        if (kind == null || kind == AccountKind.PLAYER) {
            throw new IllegalArgumentException("kind must be SYSTEM or BUSINESS");
        }
        if (name == null || name.isBlank() || name.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("name must be 1 to " + MAX_NAME_LENGTH + " characters");
        }
        return inTransaction("OPEN", null, () -> {
            UUID uuid = uuidForKey(key);
            long now = System.currentTimeMillis();
            boolean inserted;
            try (PreparedStatement ps = current.prepareStatement(
                    "INSERT INTO accounts(uuid,name,balance,created_at,updated_at,name_current,kind,account_key,owner) "
                            + "VALUES(?,?,0,?,?,0,?,?,?)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, name);
                ps.setLong(3, now);
                ps.setLong(4, now);
                ps.setString(5, kind.name());
                ps.setString(6, key);
                ps.setString(7, owner == null ? null : owner.toString());
                inserted = insertUnlessExists(ps);
            }
            if (inserted) {
                insertLedger(uuid, 0, 0, "OPEN", owner, "opened " + kind.name().toLowerCase() + " account");
            }
            return getAccountByKey(key);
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

    private static void validateType(String type) {
        if (type == null || !TYPE.matcher(type).matches()) {
            throw new IllegalArgumentException("type must be 1 to 32 letters, digits or underscores");
        }
    }

    public synchronized Account getAccountByKey(String key) throws SQLException {
        return read(() -> {
            try (PreparedStatement ps = current.prepareStatement(
                    "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE account_key=?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? readAccount(rs) : null;
                }
            }
        });
    }

    /** Non-player accounts whose key starts with {@code prefix} (may be empty), ordered by key. */
    public synchronized List<Account> accountsWithKeyPrefix(String prefix) throws SQLException {
        return read(() -> {
            List<Account> out = new ArrayList<>();
            try (PreparedStatement ps = current.prepareStatement(
                    "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE account_key IS NOT NULL "
                            + "AND substr(account_key, 1, ?) = ? ORDER BY account_key")) {
                ps.setInt(1, prefix.length());
                ps.setString(2, prefix);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(readAccount(rs));
                }
            }
            return out;
        });
    }

    /**
     * Removes an empty non-player account. Its ledger rows stay. Returns NOT_ALLOWED for a
     * player account or one that still holds money.
     */
    public synchronized Result closeAccount(UUID uuid, String reason) throws SQLException {
        return inTransaction("CLOSE", reason, () -> {
            lock(List.of(uuid));
            Account account = getAccount(uuid);
            if (account == null) return Result.NO_ACCOUNT;
            if (account.kind() == AccountKind.PLAYER || account.balance() != 0) return Result.NOT_ALLOWED;
            insertLedger(uuid, 0, 0, "CLOSE", null, reason);
            try (PreparedStatement ps = current.prepareStatement("DELETE FROM accounts WHERE uuid=?")) {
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
     *                (1 to 32 letters, digits or underscores)
     */
    public synchronized Result transferMany(UUID from, Map<UUID, Long> payouts, String type, String reason)
            throws SQLException {
        validateType(type);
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
            List<UUID> involved = new ArrayList<>();
            involved.add(from);
            for (Map.Entry<UUID, Long> e : payouts.entrySet()) {
                if (e.getValue() != 0) involved.add(e.getKey());
            }
            lock(involved);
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
        validateType(type);
        if (amount <= 0) return Change.fail(Result.INVALID_AMOUNT);
        return inTransaction(type, reason, () -> {
            lock(List.of(uuid));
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
     * low. The check and the update happen in one transaction with the account locked, so
     * concurrent withdrawals, on this server or another, can never take more than it holds.
     */
    public synchronized Change withdraw(UUID uuid, long amount, String type, String reason)
            throws SQLException {
        validateType(type);
        if (amount <= 0) return Change.fail(Result.INVALID_AMOUNT);
        return inTransaction(type, reason, () -> {
            lock(List.of(uuid));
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
        validateType(type);
        return inTransaction(type, reason, () -> {
            lock(List.of(uuid));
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
        validateType(type);
        if (target < 0) return Change.fail(Result.INVALID_AMOUNT);
        return inTransaction(type, reason, () -> {
            lock(List.of(uuid));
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
            lock(List.of(uuid));
            ImportResult plan = previewImport(uuid);
            long now = System.currentTimeMillis();
            if (plan == ImportResult.CREATED) {
                String stored = name == null ? uuid.toString() : name;
                if (insertPlayer(uuid, stored, amount, !nameHasCurrentHolder(stored), now)) {
                    insertLedger(uuid, amount, amount, IMPORT_TYPE, null, reason);
                    return plan;
                }
                // The player joined another server in the meantime: treat it as an existing account.
                lock(List.of(uuid));
                plan = previewImport(uuid);
            }
            if (plan == ImportResult.UPDATED) {
                Account account = getAccount(uuid);
                updateBalance(uuid, amount, now);
                insertLedger(uuid, amount - account.balance(), amount, IMPORT_TYPE, null, reason);
            }
            return plan;
        });
    }

    /** What {@link #importBalance} would do for this account, without changing anything. */
    public synchronized ImportResult previewImport(UUID uuid) throws SQLException {
        return read(() -> {
            Account account = getAccount(uuid);
            if (account == null) return ImportResult.CREATED;
            boolean imported = false;
            boolean otherActivity = false;
            try (PreparedStatement ps = current.prepareStatement("SELECT type FROM ledger WHERE uuid=?")) {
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
        });
    }

    // ---------- queries ----------

    /** Richest player accounts (non-player accounts such as fund pools are left out). */
    public synchronized List<Account> topBalances(int limit, int offset) throws SQLException {
        return read(() -> {
            List<Account> out = new ArrayList<>();
            try (PreparedStatement ps = current.prepareStatement(
                    "SELECT " + ACCOUNT_COLUMNS + " FROM accounts WHERE kind='PLAYER' "
                            + "ORDER BY balance DESC, name ASC LIMIT ? OFFSET ?")) {
                ps.setInt(1, limit);
                ps.setInt(2, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(readAccount(rs));
                }
            }
            return out;
        });
    }

    public synchronized List<LedgerEntry> history(UUID uuid, int limit) throws SQLException {
        return read(() -> {
            List<LedgerEntry> out = new ArrayList<>();
            try (PreparedStatement ps = current.prepareStatement(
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
        });
    }

    // ---------- copying a whole database ----------

    /**
     * Copies every account and ledger row from {@code source} into this store, all or nothing,
     * keeping balances, names, timestamps and transaction ids (ledger rows get new ids, in the
     * same order). Only allowed once, into a database that has no accounts and no ledger rows;
     * a second call reports ALREADY_COPIED. No listener events are fired.
     *
     * @param apply false to only report what would happen
     * @param label recorded in this database to show where the copy came from
     */
    public synchronized CopyReport copyFrom(EconomyStore source, boolean apply, String label) throws SQLException {
        if (source == this) throw new IllegalArgumentException("source must be another store");
        long[] sourceCounts = source.counts();
        return inTransaction("COPY", label, () -> {
            String previous = metaValue(COPY_MARKER);
            long[] targetCounts = countsHere();
            CopyReport.Status status;
            if (previous != null) {
                status = CopyReport.Status.ALREADY_COPIED;
            } else if (targetCounts[0] > 0 || targetCounts[1] > 0) {
                status = CopyReport.Status.TARGET_NOT_EMPTY;
            } else if (!apply) {
                status = CopyReport.Status.READY;
            } else {
                // Claim the copy first: a second server running the same copy fails here.
                try (PreparedStatement ps = current.prepareStatement("INSERT INTO meta(k, v) VALUES(?, ?)")) {
                    ps.setString(1, COPY_MARKER);
                    ps.setString(2, label + " at " + java.time.Instant.now());
                    ps.executeUpdate();
                }
                source.copyRowsInto(this);
                status = CopyReport.Status.COPIED;
            }
            return new CopyReport(status, sourceCounts[0], sourceCounts[1], targetCounts[0], targetCounts[1], previous);
        });
    }

    /** Rows in this store: {accounts, ledger}. */
    synchronized long[] counts() throws SQLException {
        return read(this::countsHere);
    }

    private long[] countsHere() throws SQLException {
        long[] out = new long[2];
        try (Statement st = current.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM accounts")) {
                rs.next();
                out[0] = rs.getLong(1);
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ledger")) {
                rs.next();
                out[1] = rs.getLong(1);
            }
        }
        return out;
    }

    private String metaValue(String key) throws SQLException {
        try (PreparedStatement ps = current.prepareStatement("SELECT v FROM meta WHERE k=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Streams this store's rows into {@code target}'s open transaction. */
    private synchronized void copyRowsInto(EconomyStore target) throws SQLException {
        read(() -> {
            try (Statement st = current.createStatement();
                 ResultSet rs = st.executeQuery("SELECT uuid, name, balance, created_at, updated_at, "
                         + "name_current, kind, account_key, owner FROM accounts ORDER BY created_at, uuid");
                 PreparedStatement ins = target.current.prepareStatement(
                         "INSERT INTO accounts(uuid,name,balance,created_at,updated_at,name_current,kind,account_key,owner) "
                                 + "VALUES(?,?,?,?,?,?,?,?,?)")) {
                int batched = 0;
                while (rs.next()) {
                    ins.setString(1, rs.getString(1));
                    ins.setString(2, rs.getString(2));
                    ins.setLong(3, rs.getLong(3));
                    ins.setLong(4, rs.getLong(4));
                    ins.setLong(5, rs.getLong(5));
                    ins.setInt(6, rs.getInt(6));
                    ins.setString(7, rs.getString(7));
                    ins.setString(8, rs.getString(8));
                    ins.setString(9, rs.getString(9));
                    ins.addBatch();
                    if (++batched % 500 == 0) ins.executeBatch();
                }
                ins.executeBatch();
            }
            try (Statement st = current.createStatement();
                 ResultSet rs = st.executeQuery("SELECT ts, uuid, delta, balance_after, type, counterparty, "
                         + "reason, tx_id FROM ledger ORDER BY id");
                 PreparedStatement ins = target.current.prepareStatement(
                         "INSERT INTO ledger(ts,uuid,delta,balance_after,type,counterparty,reason,tx_id) "
                                 + "VALUES(?,?,?,?,?,?,?,?)")) {
                int batched = 0;
                while (rs.next()) {
                    ins.setLong(1, rs.getLong(1));
                    ins.setString(2, rs.getString(2));
                    ins.setLong(3, rs.getLong(3));
                    ins.setLong(4, rs.getLong(4));
                    ins.setString(5, rs.getString(5));
                    ins.setString(6, rs.getString(6));
                    ins.setString(7, rs.getString(7));
                    ins.setString(8, rs.getString(8));
                    ins.addBatch();
                    if (++batched % 500 == 0) ins.executeBatch();
                }
                ins.executeBatch();
            }
            return null;
        });
    }

    // ---------- internals ----------

    /**
     * Runs {@code work} with a connection: the one of the transaction in progress if any,
     * otherwise one taken from the database for this call only.
     */
    private <T> T read(SqlWork<T> work) throws SQLException {
        if (current != null) return work.run();
        Connection c = database.acquire();
        current = c;
        try {
            return work.run();
        } finally {
            current = null;
            database.release(c);
        }
    }

    /**
     * Runs {@code work} in one transaction. Nested calls (e.g. setBalance -> adjust) join the
     * outer transaction. Rolls back on SQLException or RuntimeException; a deadlock reported by
     * the database is retried a few times (the work reads everything again). After a commit
     * that changed balances, the listener gets one {@link Transaction}.
     */
    private <T> T inTransaction(String type, String reason, SqlWork<T> work) throws SQLException {
        if (inTx) return work.run();
        if (current != null) throw new IllegalStateException("transaction started inside a read");
        for (int attempt = 1; ; attempt++) {
            Connection c = database.acquire();
            current = c;
            inTx = true;
            txId = UUID.randomUUID().toString();
            txType = type;
            txReason = reason;
            txPostings = new ArrayList<>();
            Transaction committed = null;
            try {
                c.setAutoCommit(false);
                T result = work.run();
                c.commit();
                List<Posting> moved = txPostings.stream().filter(p -> p.delta() != 0).toList();
                if (!moved.isEmpty()) {
                    committed = new Transaction(txId, System.currentTimeMillis(), txType, txReason, moved);
                }
                return result;
            } catch (SQLException e) {
                rollbackQuietly(c, e);
                if (attempt < MAX_ATTEMPTS && dialect.isRetryable(e)) {
                    backOff(attempt);
                    continue;
                }
                throw e;
            } catch (RuntimeException e) {
                rollbackQuietly(c, e);
                throw e;
            } finally {
                inTx = false;
                current = null;
                txId = null;
                txType = null;
                txReason = null;
                txPostings = null;
                try {
                    c.setAutoCommit(true);
                } catch (SQLException ignored) {
                    // A broken connection is dropped by the pool.
                }
                database.release(c);
                notifyListener(committed);
            }
        }
    }

    private static void rollbackQuietly(Connection c, Exception cause) {
        try {
            c.rollback();
        } catch (SQLException e) {
            cause.addSuppressed(e);
        }
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(10L * attempt + (long) (Math.random() * 20));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Locks these accounts until the transaction ends, in UUID order so that two transactions
     * locking the same accounts never wait on each other in a circle. Missing accounts are
     * skipped. A no-op on SQLite, where a write transaction already excludes all others.
     */
    private void lock(Collection<UUID> uuids) throws SQLException {
        if (dialect.forUpdate().isEmpty() || uuids.isEmpty()) return;
        TreeSet<String> sorted = new TreeSet<>();
        for (UUID u : uuids) sorted.add(u.toString());
        String marks = String.join(",", java.util.Collections.nCopies(sorted.size(), "?"));
        try (PreparedStatement ps = current.prepareStatement(
                "SELECT uuid FROM accounts WHERE uuid IN (" + marks + ") ORDER BY uuid" + dialect.forUpdate())) {
            int i = 1;
            for (String u : sorted) ps.setString(i++, u);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // reading the rows takes the locks
                }
            }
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
        try (PreparedStatement ps = current.prepareStatement(
                "UPDATE accounts SET balance=?, updated_at=? WHERE uuid=?")) {
            ps.setLong(1, balance);
            ps.setLong(2, now);
            ps.setString(3, uuid.toString());
            ps.executeUpdate();
        }
    }

    private void insertLedger(UUID uuid, long delta, long balanceAfter, String type,
                              UUID counterparty, String reason) throws SQLException {
        try (PreparedStatement ps = current.prepareStatement(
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
        database.close();
    }
}
