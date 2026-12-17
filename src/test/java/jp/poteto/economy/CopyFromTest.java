package jp.poteto.economy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Copying a SQLite database into a new one (here SQLite; MariaDB in the subclass). */
class CopyFromTest {
    static final long INITIAL = 100_000;

    @TempDir Path dir;
    private EconomyStore source;
    private EconomyStore target;

    private final UUID alice = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID bob = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @BeforeEach
    void open() throws Exception {
        source = new EconomyStore(dir.resolve("economy.db").toFile(), INITIAL);
        resetTarget();
        target = openTarget();
    }

    @AfterEach
    void close() throws Exception {
        source.close();
        target.close();
    }

    protected void resetTarget() throws Exception {
    }

    protected EconomyStore openTarget() throws Exception {
        return new EconomyStore(dir.resolve("target.db").toFile(), INITIAL);
    }

    private void fillSource() throws Exception {
        source.ensureAccount(alice, "Alice");
        source.ensureAccount(bob, "Bob");
        source.ensureAccount(bob, "Bobby"); // rename
        EconomyStore.Account shop = source.openAccount("shop_alice", AccountKind.BUSINESS, "Alice's shop", alice);
        source.transfer(alice, bob, 2_500, "lunch");
        source.transfer(bob, shop.uuid(), 700, "bread");
        source.withdraw(alice, 1_000, "WITHDRAW", "tax");
    }

    @Test
    void dryRunChangesNothing() throws Exception {
        fillSource();
        EconomyStore.CopyReport r = target.copyFrom(source, false, "test");
        assertEquals(EconomyStore.CopyReport.Status.READY, r.status());
        assertEquals(3, r.sourceAccounts());
        assertEquals(source.counts()[1], r.sourceLedgerRows());
        assertEquals(0, target.counts()[0]);
        assertEquals(0, target.counts()[1]);
        assertNull(target.getAccount(alice));
    }

    @Test
    void copyKeepsAccountsAndHistoryAndOnlyRunsOnce() throws Exception {
        fillSource();
        EconomyStore.CopyReport r = target.copyFrom(source, true, "test");
        assertEquals(EconomyStore.CopyReport.Status.COPIED, r.status());

        for (UUID u : List.of(alice, bob, source.getAccountByKey("shop_alice").uuid())) {
            assertEquals(source.getAccount(u), target.getAccount(u));
            List<EconomyStore.LedgerEntry> before = source.history(u, 100);
            List<EconomyStore.LedgerEntry> after = target.history(u, 100);
            assertEquals(before.size(), after.size());
            for (int i = 0; i < before.size(); i++) {
                EconomyStore.LedgerEntry a = before.get(i);
                EconomyStore.LedgerEntry b = after.get(i);
                assertEquals(List.of(a.timestamp(), a.delta(), a.balanceAfter(), a.type()),
                        List.of(b.timestamp(), b.delta(), b.balanceAfter(), b.type()));
                assertEquals(a.counterparty(), b.counterparty());
                assertEquals(a.reason(), b.reason());
                assertEquals(a.txId(), b.txId());
            }
        }
        assertEquals(bob, target.findCurrentByName("bobby").get(0).uuid());
        assertEquals(0, target.findCurrentByName("bob").size());

        // The copy is a normal database afterwards.
        assertEquals(EconomyStore.Result.OK, target.transfer(alice, bob, 1, "after"));
        assertEquals("after", target.history(alice, 1).get(0).reason());

        EconomyStore.CopyReport again = target.copyFrom(source, true, "test");
        assertEquals(EconomyStore.CopyReport.Status.ALREADY_COPIED, again.status());
        assertNotNull(again.previousCopy());
    }

    @Test
    void refusesATargetThatAlreadyHasData() throws Exception {
        fillSource();
        target.ensureAccount(UUID.randomUUID(), "Someone");
        long[] before = target.counts();
        EconomyStore.CopyReport r = target.copyFrom(source, true, "test");
        assertEquals(EconomyStore.CopyReport.Status.TARGET_NOT_EMPTY, r.status());
        assertEquals(before[0], target.counts()[0]);
        assertEquals(before[1], target.counts()[1]);
        assertNull(target.getAccount(alice));
    }

    @Test
    void refusesToCopyIntoItself() {
        assertThrows(IllegalArgumentException.class, () -> source.copyFrom(source, true, "self"));
    }
}
