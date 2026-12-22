package jp.poteto.economy.vault;

import jp.poteto.economy.AccountKind;
import jp.poteto.economy.EconomyStore;
import jp.poteto.economy.Money;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Vault adapter, through the OfflinePlayer and bank methods (the name-based methods need a
 * running server to look players up).
 */
class VaultEconomyTest {
    private static final long INITIAL = 100_000; // 1,000.00

    @TempDir Path dir;
    private EconomyStore store;
    private VaultEconomy vault;

    private final UUID alice = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID bob = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @BeforeEach
    void open() throws Exception {
        store = new EconomyStore(dir.resolve("economy.db").toFile(), INITIAL);
        vault = new VaultEconomy(plugin(), store, new Money(2, "¥"), "円");
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    private static Plugin plugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "PotetoEconomy";
                    case "isEnabled" -> true;
                    case "getLogger" -> Logger.getLogger("test");
                    case "hashCode" -> 0;
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static OfflinePlayer player(UUID uuid, String name) {
        return (OfflinePlayer) Proxy.newProxyInstance(OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> name;
                    case "hashCode" -> uuid.hashCode();
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    @Test
    void describesItself() {
        assertEquals("PotetoEconomy", vault.getName());
        assertTrue(vault.isEnabled());
        assertEquals(2, vault.fractionalDigits());
        assertEquals("円", vault.currencyNamePlural());
        assertTrue(vault.format(1234.5).contains("1,234.50"));
    }

    @Test
    void playerBalanceWithdrawAndDeposit() throws Exception {
        OfflinePlayer a = player(alice, "Alice");
        assertFalse(vault.hasAccount(a));
        assertEquals(0.0, vault.getBalance(a));

        assertTrue(vault.createPlayerAccount(a));
        assertTrue(vault.hasAccount(a));
        assertEquals(1000.0, vault.getBalance(a));
        assertTrue(vault.has(a, 1000.0));
        assertFalse(vault.has(a, 1000.01));

        EconomyResponse w = vault.withdrawPlayer(a, 250.25);
        assertTrue(w.transactionSuccess());
        assertEquals(749.75, w.balance);
        assertEquals(74_975, store.getAccount(alice).balance());

        EconomyResponse tooMuch = vault.withdrawPlayer(a, 10_000);
        assertFalse(tooMuch.transactionSuccess());
        assertEquals(749.75, vault.getBalance(a));

        assertFalse(vault.withdrawPlayer(a, -1).transactionSuccess());
        assertFalse(vault.depositPlayer(a, Double.NaN).transactionSuccess());
        assertTrue(vault.depositPlayer(a, 0).transactionSuccess());

        EconomyResponse d = vault.depositPlayer(a, 0.25);
        assertTrue(d.transactionSuccess());
        assertEquals(750.0, vault.getBalance(a));
        assertEquals("WITHDRAW", store.history(alice, 2).get(1).type());
        assertEquals("DEPOSIT", store.history(alice, 1).get(0).type());
    }

    @Test
    void depositToUnknownPlayerOpensTheirAccount() throws Exception {
        assertTrue(vault.depositPlayer(player(bob, "Bob"), 5).transactionSuccess());
        assertEquals(INITIAL + 500, store.getAccount(bob).balance());
        assertFalse(vault.withdrawPlayer(player(alice, "Alice"), 1).transactionSuccess());
        assertNull(store.getAccount(alice));
    }

    @Test
    void banksAreBusinessAccounts() throws Exception {
        OfflinePlayer a = player(alice, "Alice");
        OfflinePlayer b = player(bob, "Bob");
        assertTrue(vault.createBank("Guild", a).transactionSuccess());
        assertFalse(vault.createBank("guild", b).transactionSuccess()); // names ignore case
        EconomyStore.Account bank = store.getAccountByKey("bank:guild");
        assertEquals(AccountKind.BUSINESS, bank.kind());
        assertEquals(alice, bank.owner());
        assertEquals(List.of("Guild"), vault.getBanks());

        assertTrue(vault.isBankOwner("Guild", a).transactionSuccess());
        assertFalse(vault.isBankOwner("Guild", b).transactionSuccess());
        assertTrue(vault.isBankMember("Guild", a).transactionSuccess());

        assertTrue(vault.bankDeposit("Guild", 10).transactionSuccess());
        assertEquals(10.0, vault.bankBalance("Guild").balance);
        assertTrue(vault.bankHas("Guild", 10).transactionSuccess());
        assertFalse(vault.bankHas("Guild", 10.01).transactionSuccess());
        assertFalse(vault.bankWithdraw("Guild", 11).transactionSuccess());

        assertFalse(vault.deleteBank("Guild").transactionSuccess()); // still holds money
        assertTrue(vault.bankWithdraw("Guild", 10).transactionSuccess());
        assertTrue(vault.deleteBank("Guild").transactionSuccess());
        assertTrue(vault.getBanks().isEmpty());
        assertFalse(vault.bankBalance("Guild").transactionSuccess());
    }
}
