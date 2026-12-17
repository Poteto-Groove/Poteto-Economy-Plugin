package jp.poteto.economy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several servers on one MariaDB: each {@link EconomyStore} here stands for one Minecraft
 * server with its own connection pool. Nothing is cached in memory, so they must agree.
 */
class SharedMariaDbTest {
    private static final long INITIAL = 100_000;
    private static final int SERVERS = 4;

    private final List<EconomyStore> servers = new ArrayList<>();

    @BeforeEach
    void open() throws Exception {
        MariaDbTestSupport.dropTables();
        for (int i = 0; i < SERVERS; i++) servers.add(MariaDbTestSupport.openStore(INITIAL));
    }

    @AfterEach
    void close() throws Exception {
        for (EconomyStore s : servers) s.close();
    }

    private static UUID player(int i) {
        return new UUID(0, i + 1);
    }

    @Test
    void transfersFromManyServersKeepEveryBalanceRight() throws Exception {
        int players = 6;
        for (int i = 0; i < players; i++) servers.get(i % SERVERS).ensureAccount(player(i), "P" + i);
        UUID pool = servers.get(0).openAccount("fund_pool", AccountKind.SYSTEM, "Pool", null).uuid();
        servers.get(0).deposit(pool, 50_000, "ADMIN_GIVE", "seed");

        ExecutorService exec = Executors.newFixedThreadPool(SERVERS * 2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Callable<Void>> jobs = new ArrayList<>();
            for (int t = 0; t < SERVERS * 2; t++) {
                EconomyStore server = servers.get(t % SERVERS);
                long seed = t;
                jobs.add(() -> {
                    Random r = new Random(seed);
                    start.await();
                    for (int i = 0; i < 150; i++) {
                        int a = r.nextInt(players);
                        int b = (a + 1 + r.nextInt(players - 1)) % players;
                        long amount = 1 + r.nextInt((int) INITIAL / 3);
                        switch (r.nextInt(4)) {
                            case 0, 1 -> server.transfer(player(a), player(b), amount, "race");
                            case 2 -> {
                                Map<UUID, Long> payouts = new LinkedHashMap<>();
                                payouts.put(player(b), amount / 2);
                                payouts.put(player((b + 1) % players), amount / 3);
                                payouts.put(pool, amount / 6);
                                server.transferMany(player(a), payouts, "SPLIT", "race");
                            }
                            default -> server.transfer(pool, player(a), 1 + r.nextInt(500), "payout");
                        }
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = new ArrayList<>();
            for (Callable<Void> job : jobs) futures.add(exec.submit(job));
            start.countDown();
            for (Future<Void> f : futures) f.get(); // a deadlock that was not retried fails here
        } finally {
            exec.shutdownNow();
        }

        EconomyStore reader = servers.get(SERVERS - 1);
        long total = 0;
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < players; i++) all.add(player(i));
        all.add(pool);
        for (UUID u : all) {
            long balance = reader.getAccount(u).balance();
            assertTrue(balance >= 0, "negative balance for " + u);
            long ledger = reader.history(u, 100_000).stream().mapToLong(EconomyStore.LedgerEntry::delta).sum();
            assertEquals(balance, ledger, "ledger of " + u + " must add up to its balance");
            total += balance;
        }
        assertEquals(players * INITIAL + 50_000, total, "money must neither appear nor vanish");
    }

    @Test
    void sameAccountCreatedOnTwoServersAtOnceExistsOnce() throws Exception {
        ExecutorService exec = Executors.newFixedThreadPool(SERVERS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (EconomyStore server : servers) {
                futures.add(exec.submit(() -> {
                    start.await();
                    for (int i = 0; i < 20; i++) {
                        server.ensureAccount(player(i), "P" + i);
                        server.openAccount("shop_" + i, AccountKind.BUSINESS, "Shop " + i, player(i));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get();
        } finally {
            exec.shutdownNow();
        }
        EconomyStore any = servers.get(1);
        Set<UUID> shops = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            assertEquals(INITIAL, any.getAccount(player(i)).balance());
            assertEquals(1, any.history(player(i), 10).size(), "starting money must be paid once");
            shops.add(any.getAccountByKey("shop_" + i).uuid());
        }
        assertEquals(20, shops.size());
    }

    @Test
    void aChangeOnOneServerIsSeenByTheOthersAtOnce() throws Exception {
        UUID alice = player(0);
        servers.get(0).ensureAccount(alice, "Alice");
        servers.get(1).withdraw(alice, 40_000, "WITHDRAW", "shop");
        assertEquals(INITIAL - 40_000, servers.get(2).getAccount(alice).balance());
        assertEquals(EconomyStore.Result.INSUFFICIENT,
                servers.get(3).withdraw(alice, INITIAL, "WITHDRAW", "too much").result());
        assertEquals(alice, servers.get(3).findCurrentByName("alice").get(0).uuid());
    }
}
