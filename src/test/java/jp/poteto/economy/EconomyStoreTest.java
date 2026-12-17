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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EconomyStoreTest {
    static final long INITIAL = 100_000; // ¥1,000.00 with 2 decimals

    @TempDir Path dir;
    private File dbFile;
    private EconomyStore store;

    private final UUID alice = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID bob = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private final UUID carol = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    @BeforeEach
    void open() throws Exception {
        dbFile = dir.resolve("economy.db").toFile();
        resetBackend();
        store = openStore();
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

    @Test
    void newAccountGetsInitialBalanceAndLedgerRow() throws Exception {
        EconomyStore.Account a = store.ensureAccount(alice, "Alice");
        assertEquals(INITIAL, a.balance());
        assertEquals(INITIAL, store.getAccount(alice).balance());
        List<EconomyStore.LedgerEntry> h = store.history(alice, 10);
        assertEquals(1, h.size());
        assertEquals("INITIAL", h.get(0).type());
        // Joining again does not add money.
        store.ensureAccount(alice, "Alice");
        assertEquals(INITIAL, store.getAccount(alice).balance());
        assertEquals(1, store.history(alice, 10).size());
    }

    // ---------- 1. names ----------

    @Test
    void nameTakenByAnotherPlayerPointsToTheNewHolder() throws Exception {
        store.ensureAccount(alice, "Steve");
        // Alice renamed to "Alex" on Mojang's side but hasn't joined since.
        // Bob now owns "Steve" and joins.
        store.ensureAccount(bob, "Steve");

        List<EconomyStore.Account> found = store.findCurrentByName("steve");
        assertEquals(1, found.size());
        assertEquals(bob, found.get(0).uuid());
        // Alice's stored name is unchanged (history/baltop still show it), but it is stale.
        assertEquals("Steve", store.getAccount(alice).name());

        // When Alice joins with her new name she is found under it.
        store.ensureAccount(alice, "Alex");
        assertEquals(alice, store.findCurrentByName("ALEX").get(0).uuid());
        assertEquals(bob, store.findCurrentByName("Steve").get(0).uuid());
    }

    @Test
    void renameKeepsBalance() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.deposit(alice, 500, "DEPOSIT", "t");
        EconomyStore.Account renamed = store.ensureAccount(alice, "Alicia");
        assertEquals("Alicia", renamed.name());
        assertEquals(INITIAL + 500, renamed.balance());
        assertTrue(store.findCurrentByName("Alice").isEmpty());
    }

    @Test
    void duplicateNamesFromOldDatabaseAreReportedAsAmbiguous() throws Exception {
        assumeTrue(sqlite());
        store.close();
        // Recreate the MVP schema (no name_current column) with two rows sharing a name.
        File legacy = dir.resolve("legacy.db").toFile();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + legacy.getAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE accounts (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, "
                    + "balance INTEGER NOT NULL CHECK (balance >= 0), created_at INTEGER NOT NULL, "
                    + "updated_at INTEGER NOT NULL)");
            st.execute("INSERT INTO accounts VALUES('" + alice + "','Steve',10,0,0)");
            st.execute("INSERT INTO accounts VALUES('" + bob + "','steve',20,0,0)");
        }
        store = new EconomyStore(legacy, INITIAL);

        assertEquals(2, store.findCurrentByName("Steve").size());
        assertEquals(10, store.getAccount(alice).balance());

        // Once one of them joins, the name is no longer ambiguous.
        store.ensureAccount(bob, "Steve");
        List<EconomyStore.Account> found = store.findCurrentByName("Steve");
        assertEquals(1, found.size());
        assertEquals(bob, found.get(0).uuid());
        assertEquals(20, found.get(0).balance());
    }

    @Test
    void reopeningMigratedDatabaseIsHarmless() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.close();
        store = openStore();
        assertEquals(alice, store.findCurrentByName("alice").get(0).uuid());
    }

    // ---------- 2. atomic withdraw / transfer ----------

    @Test
    void withdrawTakesExactAmountOrNothing() throws Exception {
        store.ensureAccount(alice, "Alice");
        EconomyStore.Change ok = store.withdraw(alice, 40_000, "WITHDRAW", "shop");
        assertEquals(EconomyStore.Result.OK, ok.result());
        assertEquals(60_000, ok.balance());

        EconomyStore.Change tooMuch = store.withdraw(alice, 60_001, "WITHDRAW", "shop");
        assertEquals(EconomyStore.Result.INSUFFICIENT, tooMuch.result());
        assertEquals(-1, tooMuch.balance());
        assertEquals(60_000, store.getAccount(alice).balance());
        assertEquals(2, store.history(alice, 10).size(), "failed withdraw must not write the ledger");

        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.withdraw(alice, 0, "WITHDRAW", "x").result());
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.withdraw(alice, -5, "WITHDRAW", "x").result());
        assertEquals(EconomyStore.Result.NO_ACCOUNT, store.withdraw(bob, 1, "WITHDRAW", "x").result());
    }

    @Test
    void concurrentWithdrawalsNeverOverdraw() throws Exception {
        store.ensureAccount(alice, "Alice"); // 100,000
        int threads = 16;
        int perThread = 50;
        long each = 1_000; // 800 attempts × 1,000 = 800,000 requested, only 100 can succeed
        AtomicInteger successes = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> jobs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                jobs.add(() -> {
                    for (int i = 0; i < perThread; i++) {
                        if (store.withdraw(alice, each, "WITHDRAW", "race").ok()) successes.incrementAndGet();
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(jobs)) f.get();
        } finally {
            pool.shutdown();
        }
        assertEquals(100, successes.get());
        assertEquals(0, store.getAccount(alice).balance());
        long ledgerSum = store.history(alice, 1000).stream().mapToLong(EconomyStore.LedgerEntry::delta).sum();
        assertEquals(0, ledgerSum, "ledger must add up to the balance");
    }

    @Test
    void transferMovesMoneyAndWritesBothLedgerRows() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.ensureAccount(bob, "Bob");
        assertEquals(EconomyStore.Result.OK, store.transfer(alice, bob, 2_500, "pay"));
        assertEquals(INITIAL - 2_500, store.getAccount(alice).balance());
        assertEquals(INITIAL + 2_500, store.getAccount(bob).balance());
        EconomyStore.LedgerEntry out = store.history(alice, 1).get(0);
        EconomyStore.LedgerEntry in = store.history(bob, 1).get(0);
        assertEquals("PAY_OUT", out.type());
        assertEquals(-2_500, out.delta());
        assertEquals(bob, out.counterparty());
        assertEquals("PAY_IN", in.type());
        assertEquals(alice, in.counterparty());
    }

    @Test
    void transferRejectsBadInputWithoutChangingAnything() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.ensureAccount(bob, "Bob");
        assertEquals(EconomyStore.Result.SAME_ACCOUNT, store.transfer(alice, alice, 1, "x"));
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.transfer(alice, bob, 0, "x"));
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.transfer(alice, bob, -1, "x"));
        assertEquals(EconomyStore.Result.INSUFFICIENT, store.transfer(alice, bob, INITIAL + 1, "x"));
        assertEquals(EconomyStore.Result.NO_ACCOUNT, store.transfer(alice, carol, 1, "x"));
        assertEquals(INITIAL, store.getAccount(alice).balance());
        assertEquals(INITIAL, store.getAccount(bob).balance());
        assertEquals(1, store.history(alice, 10).size());
    }

    @Test
    void overflowIsRefusedInsteadOfWrapping() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.ensureAccount(bob, "Bob");
        assertTrue(store.setBalance(bob, Long.MAX_VALUE - 10, "ADMIN_SET", "t").ok());

        assertEquals(EconomyStore.Result.OVERFLOW, store.deposit(bob, 11, "DEPOSIT", "t").result());
        assertEquals(EconomyStore.Result.OVERFLOW, store.adjust(bob, 11, "ADMIN_GIVE", "t").result());
        assertEquals(EconomyStore.Result.OVERFLOW, store.transfer(alice, bob, 11, "t"));
        assertEquals(Long.MAX_VALUE - 10, store.getAccount(bob).balance());
        assertEquals(INITIAL, store.getAccount(alice).balance());

        assertTrue(store.deposit(bob, 10, "DEPOSIT", "t").ok());
        assertEquals(Long.MAX_VALUE, store.getAccount(bob).balance());
    }

    // ---------- admin ----------

    @Test
    void adminTakeClampsAtZeroAndRecordsWhatWasTaken() throws Exception {
        store.ensureAccount(alice, "Alice");
        EconomyStore.Change c = store.adjust(alice, -(INITIAL + 5_000), "ADMIN_TAKE", "by admin");
        assertTrue(c.ok());
        assertEquals(0, c.balance());
        assertEquals(-INITIAL, store.history(alice, 1).get(0).delta());
    }

    @Test
    void setBalance() throws Exception {
        store.ensureAccount(alice, "Alice");
        assertEquals(1234, store.setBalance(alice, 1234, "ADMIN_SET", "t").balance());
        assertEquals(1234, store.getAccount(alice).balance());
        assertEquals(EconomyStore.Result.INVALID_AMOUNT, store.setBalance(alice, -1, "ADMIN_SET", "t").result());
        assertEquals(EconomyStore.Result.NO_ACCOUNT, store.setBalance(bob, 1, "ADMIN_SET", "t").result());
    }

    @Test
    void depositNeedsAnAccount() throws Exception {
        assertEquals(EconomyStore.Result.NO_ACCOUNT, store.deposit(alice, 1, "DEPOSIT", "t").result());
        assertNull(store.getAccount(alice));
    }

    @Test
    void topBalancesOrdersByBalance() throws Exception {
        store.ensureAccount(alice, "Alice");
        store.ensureAccount(bob, "Bob");
        store.ensureAccount(carol, "Carol");
        store.deposit(bob, 10, "DEPOSIT", "t");
        store.withdraw(carol, 10, "WITHDRAW", "t");
        List<EconomyStore.Account> top = store.topBalances(2, 0);
        assertEquals(List.of(bob, alice), top.stream().map(EconomyStore.Account::uuid).toList());
        assertEquals(carol, store.topBalances(2, 2).get(0).uuid());
        assertFalse(store.topBalances(2, 3).iterator().hasNext());
    }
}
