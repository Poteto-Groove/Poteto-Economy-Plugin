package jp.poteto.economy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Non-player accounts, multi-party transfers, change notifications and the balance import. */
class EconomyStoreAccountsTest {
    static final long INITIAL = 100_000;

    @TempDir Path dir;
    private File dbFile;
    private EconomyStore store;
    private final List<EconomyStore.Transaction> seen = new ArrayList<>();

    private final UUID alice = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID bob = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private final UUID carol = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    @BeforeEach
    void open() throws Exception {
        dbFile = dir.resolve("economy.db").toFile();
        resetBackend();
        store = openStore();
        store.setListener(seen::add);
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    /** Empties the database the next {@link #openStore()} uses. The SQLite file is new each test. */
    protected void resetBackend() throws Exception {
    }

    /** A store on the database under test; overridden by the MariaDB variant. */
    protected EconomyStore openStore() throws Exception {
        return new EconomyStore(dbFile, INITIAL);
    }

    /** Tests about upgrading old SQLite files only make sense on SQLite. */
    protected boolean sqlite() {
        return true;
    }

    private static Map<UUID, Long> payouts(Object... pairs) {
        Map<UUID, Long> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((UUID) pairs[i], ((Number) pairs[i + 1]).longValue());
        return m;
    }

    @Test
    void openAccountIsIdempotentAndHiddenFromPlayerLists() throws Exception {
        EconomyStore.Account pool = store.openAccount("fund_pool", AccountKind.SYSTEM, "資金プール", null);
        assertEquals(0, pool.balance());
        assertEquals(EconomyStore.uuidForKey("fund_pool"), pool.uuid());
        assertEquals(AccountKind.SYSTEM, store.getAccount(pool.uuid()).kind());

        // Opening again returns the same account and keeps the original name.
        EconomyStore.Account again = store.openAccount("fund_pool", AccountKind.BUSINESS, "other", alice);
        assertEquals(pool.uuid(), again.uuid());
        assertEquals("資金プール", again.name());
        assertEquals(AccountKind.SYSTEM, again.kind());

        store.openAccount("shop:bakery", AccountKind.BUSINESS, "Bakery", alice);
        store.ensureAccount(alice, "Alice");
        store.deposit(pool.uuid(), 10 * INITIAL, "DEPOSIT", "seed");
        // A rich fund does not show up in baltop or name lookups.
        assertEquals(List.of(alice), store.topBalances(10, 0).stream().map(EconomyStore.Account::uuid).toList());
        assertTrue(store.findCurrentByName("資金プール").isEmpty());
        assertEquals(List.of("shop:bakery"),
                store.accountsWithKeyPrefix("shop:").stream().map(EconomyStore.Account::key).toList());
        assertEquals(alice, store.getAccountByKey("shop:bakery").owner());
    }

    @Test
    void openAccountRejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> store.openAccount("", AccountKind.SYSTEM, "x", null));
        assertThrows(IllegalArgumentException.class, () -> store.openAccount("a\nb", AccountKind.SYSTEM, "x", null));
        assertThrows(IllegalArgumentException.class, () -> store.openAccount("k".repeat(101), AccountKind.SYSTEM, "x", null));
        assertThrows(IllegalArgumentException.class, () -> store.openAccount("k", AccountKind.PLAYER, "x", null));
        assertThrows(IllegalArgumentException.class, () -> store.openAccount("k", AccountKind.SYSTEM, " ", null));
    }

    @Test
    void transferManyMovesEverythingOrNothing() throws Exception {
        store.ensureAccount(alice, "Alice");
        UUID pool = store.openAccount("fund_pool", AccountKind.SYSTEM, "Pool", null).uuid();
        UUID road = store.openAccount("road", AccountKind.SYSTEM, "Road", null).uuid();
        seen.clear();

        assertEquals(EconomyStore.Result.OK,
                store.transferMany(alice, payouts(pool, 30_000, road, 70_000), "SPLIT", "test"));
        assertEquals(0, store.getAccount(alice).balance());
        assertEquals(30_000, store.getAccount(pool).balance());
        assertEquals(70_000, store.getAccount(road).balance());

        // All four ledger rows share one transaction id, and listeners hear about it once.
        assertEquals(1, seen.size());
        EconomyStore.Transaction tx = seen.get(0);
        assertEquals("SPLIT", tx.type());
        assertEquals(4, tx.postings().size());
        String txId = store.history(pool, 1).get(0).txId();
        assertEquals(tx.txId(), txId);
        assertEquals(txId, store.history(road, 1).get(0).txId());
        assertTrue(store.history(alice, 2).stream().allMatch(e -> txId.equals(e.txId())));
        assertEquals("PAY_OUT", store.history(alice, 1).get(0).type());
        assertEquals("PAY_IN", store.history(road, 1).get(0).type());
    }

    @Test
    void transferManyFailuresChangeNothing() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.ensureAccount(bob, "Bob");
        seen.clear();

        // Zero parts (even to the sender) are skipped; the rest is more than alice has.
        assertEquals(EconomyStore.Result.INSUFFICIENT,
                store.transferMany(alice, payouts(bob, INITIAL + 1, carol, 0, alice, 0), "X", null));
        // carol has no account, so nothing moves even though bob's part alone would fit.
        assertEquals(EconomyStore.Result.NO_ACCOUNT,
                store.transferMany(alice, payouts(bob, 1, carol, 1), "X", null));
        assertEquals(EconomyStore.Result.SAME_ACCOUNT, store.transferMany(alice, payouts(alice, 1), "X", null));
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.transferMany(alice, payouts(bob, -1), "X", null));
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.transferMany(alice, payouts(bob, 0), "X", null));
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.transferMany(alice, payouts(), "X", null));
        assertEquals(EconomyStore.Result.OVERFLOW,
                store.transferMany(alice, payouts(bob, Long.MAX_VALUE, carol, 1), "X", null));
        assertEquals(EconomyStore.Result.NO_ACCOUNT, store.transferMany(carol, payouts(bob, 1), "X", null));
        store.setBalance(bob, Long.MAX_VALUE, "SET", null);
        seen.clear();
        assertEquals(EconomyStore.Result.OVERFLOW, store.transferMany(alice, payouts(bob, 1), "X", null));

        assertEquals(INITIAL, store.getAccount(alice).balance());
        assertEquals(Long.MAX_VALUE, store.getAccount(bob).balance());
        assertTrue(seen.isEmpty());
    }

    @Test
    void listenerSeesCommittedChangesOnly() throws Exception {
        store.ensureAccount(alice, "Alice");
        seen.clear();
        store.deposit(alice, 500, "DEPOSIT", "quest");
        assertEquals(1, seen.size());
        EconomyStore.Posting p = seen.get(0).postings().get(0);
        assertEquals(alice, p.account());
        assertEquals(500, p.delta());
        assertEquals(INITIAL + 500, p.balanceAfter());
        assertEquals("quest", seen.get(0).reason());

        seen.clear();
        store.withdraw(alice, 10 * INITIAL, "WITHDRAW", null); // fails
        store.setBalance(alice, INITIAL + 500, "SET", null); // no change
        assertTrue(seen.isEmpty());

        // A listener that throws does not undo the change.
        store.setListener(t -> { throw new IllegalStateException("boom"); });
        assertTrue(store.deposit(alice, 1, "DEPOSIT", null).ok());
        assertEquals(INITIAL + 501, store.getAccount(alice).balance());
    }

    @Test
    void closeAccountOnlyForEmptyNonPlayerAccounts() throws Exception {
        store.ensureAccount(alice, "Alice");
        UUID shop = store.openAccount("shop:bakery", AccountKind.BUSINESS, "Bakery", alice).uuid();
        store.deposit(shop, 100, "DEPOSIT", null);
        assertEquals(EconomyStore.Result.NOT_ALLOWED, store.closeAccount(shop, "close"));
        assertEquals(EconomyStore.Result.NOT_ALLOWED, store.closeAccount(alice, "close"));
        assertEquals(EconomyStore.Result.NO_ACCOUNT, store.closeAccount(carol, "close"));

        store.withdraw(shop, 100, "WITHDRAW", null);
        assertEquals(EconomyStore.Result.OK, store.closeAccount(shop, "close"));
        assertNull(store.getAccount(shop));
        assertNull(store.getAccountByKey("shop:bakery"));
        // The ledger keeps the account's history, ending with the close.
        assertEquals("CLOSE", store.history(shop, 1).get(0).type());
        // The key can be used again.
        assertNotNull(store.openAccount("shop:bakery", AccountKind.BUSINESS, "Bakery 2", alice));
    }

    @Test
    void createPlayerIfMissingDoesNotTakeAName() throws Exception {
        store.ensureAccount(alice, "Sam");
        EconomyStore.Account other = store.createPlayerIfMissing(bob, "Sam");
        assertEquals(INITIAL, other.balance());
        // "Sam" still means alice, the player who was seen online with it.
        assertEquals(List.of(alice), store.findCurrentByName("Sam").stream().map(EconomyStore.Account::uuid).toList());
        // An existing account is returned unchanged.
        store.deposit(bob, 5, "DEPOSIT", null);
        assertEquals(INITIAL + 5, store.createPlayerIfMissing(bob, "Whatever").balance());
    }

    @Test
    void importOnlyTouchesNewOrUntouchedAccounts() throws Exception {
        String reason = "essentials import";
        store.ensureAccount(alice, "Alice"); // initial balance only
        store.ensureAccount(bob, "Bob");
        store.deposit(bob, 1, "DEPOSIT", null); // has activity

        assertEquals(EconomyStore.ImportResult.CREATED, store.previewImport(carol));
        assertEquals(EconomyStore.ImportResult.UPDATED, store.previewImport(alice));
        assertEquals(EconomyStore.ImportResult.HAS_ACTIVITY, store.previewImport(bob));
        assertEquals(INITIAL, store.getAccount(alice).balance()); // preview changes nothing
        assertNull(store.getAccount(carol));

        assertEquals(EconomyStore.ImportResult.CREATED, store.importBalance(carol, "Carol", 777, reason));
        assertEquals(EconomyStore.ImportResult.UPDATED, store.importBalance(alice, "Alice", 0, reason));
        assertEquals(EconomyStore.ImportResult.HAS_ACTIVITY, store.importBalance(bob, "Bob", 999, reason));
        assertEquals(777, store.getAccount(carol).balance());
        assertEquals(0, store.getAccount(alice).balance());
        assertEquals(INITIAL + 1, store.getAccount(bob).balance());
        assertEquals(EconomyStore.IMPORT_TYPE, store.history(carol, 1).get(0).type());
        assertEquals(-INITIAL, store.history(alice, 1).get(0).delta());

        // Running the import again changes nothing.
        assertEquals(EconomyStore.ImportResult.ALREADY_IMPORTED, store.importBalance(carol, "Carol", 5, reason));
        assertEquals(EconomyStore.ImportResult.ALREADY_IMPORTED, store.importBalance(alice, "Alice", 5, reason));
        assertEquals(777, store.getAccount(carol).balance());
        assertEquals(List.of(carol), store.findCurrentByName("Carol").stream().map(EconomyStore.Account::uuid).toList());
    }

    @Test
    void oldDatabaseGetsNewColumns() throws Exception {
        assumeTrue(sqlite());
        store.close();
        File old = dir.resolve("old.db").toFile();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + old.getAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE accounts (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, "
                    + "balance INTEGER NOT NULL CHECK (balance >= 0), created_at INTEGER NOT NULL, "
                    + "updated_at INTEGER NOT NULL)");
            st.execute("CREATE TABLE ledger (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, "
                    + "uuid TEXT NOT NULL, delta INTEGER NOT NULL, balance_after INTEGER NOT NULL, "
                    + "type TEXT NOT NULL, counterparty TEXT, reason TEXT)");
            st.execute("INSERT INTO accounts VALUES('" + alice + "','Alice',5000,1,1)");
            st.execute("INSERT INTO ledger(ts,uuid,delta,balance_after,type) VALUES(1,'" + alice + "',5000,5000,'INITIAL')");
        }
        store = new EconomyStore(old, INITIAL);
        EconomyStore.Account a = store.getAccount(alice);
        assertEquals(AccountKind.PLAYER, a.kind());
        assertEquals(5000, a.balance());
        assertNull(store.history(alice, 1).get(0).txId());
        assertEquals(EconomyStore.ImportResult.UPDATED, store.previewImport(alice));
        assertNotNull(store.openAccount("fund_pool", AccountKind.SYSTEM, "Pool", null));
    }
}
