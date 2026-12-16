package jp.poteto.economy.vault;

import jp.poteto.economy.AccountKind;
import jp.poteto.economy.EconomyStore;
import jp.poteto.economy.Money;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import net.milkbowl.vault.economy.EconomyResponse.ResponseType;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Vault economy provider, so plugins written for Vault (shops, jobs, land claims, ...) use
 * PotetoEconomy. Works with the original Vault and with VaultUnlocked, which serves plugins
 * written for the original Vault API.
 *
 * <p>Vault calls are synchronous and usually come from the main thread, so these methods read
 * and write the database directly (each call is one short SQLite transaction).
 *
 * <p>Worlds are ignored: there is one balance per account. Vault "banks" are BUSINESS accounts
 * with the key {@code bank:<lower-case name>}; the creating player is the owner and the only
 * member.
 *
 * <p>Load this class only when Vault is installed: it references Vault's classes.
 */
@SuppressWarnings("deprecation") // Vault keeps the old name-based methods for older plugins
public final class VaultEconomy implements Economy {
    private static final String BANK_PREFIX = "bank:";

    private final Plugin plugin;
    private final EconomyStore store;
    private final Money money;
    private final String currencyName;

    public VaultEconomy(Plugin plugin, EconomyStore store, Money money, String currencyName) {
        this.plugin = plugin;
        this.store = store;
        this.money = money;
        this.currencyName = currencyName;
    }

    /** Registers this provider with Bukkit's ServicesManager. */
    public static void register(Plugin plugin, EconomyStore store, Money money, String currencyName,
                                ServicePriority priority) {
        Bukkit.getServicesManager().register(Economy.class,
                new VaultEconomy(plugin, store, money, currencyName), plugin, priority);
    }

    // ---------- general ----------

    @Override public boolean isEnabled() { return plugin.isEnabled(); }

    @Override public String getName() { return plugin.getName(); }

    @Override public boolean hasBankSupport() { return true; }

    @Override public int fractionalDigits() { return money.decimals(); }

    @Override
    public String format(double amount) {
        if (Double.isNaN(amount) || Double.isInfinite(amount)) return String.valueOf(amount);
        Long minor = money.toMinor(Math.abs(amount));
        if (minor == null) return String.valueOf(amount);
        return (amount < 0 ? "-" : "") + money.format(minor);
    }

    @Override public String currencyNamePlural() { return currencyName; }

    @Override public String currencyNameSingular() { return currencyName; }

    // ---------- account lookup ----------

    /** Resolves a player name the same way the commands do. Null if unknown or ambiguous. */
    private UUID uuidForName(String name) {
        if (name == null) return null;
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online.getUniqueId();
        try {
            List<EconomyStore.Account> matches = store.findCurrentByName(name);
            return matches.size() == 1 ? matches.get(0).uuid() : null;
        } catch (SQLException e) {
            log(e);
            return null;
        }
    }

    private EconomyStore.Account account(UUID uuid) {
        if (uuid == null) return null;
        try {
            return store.getAccount(uuid);
        } catch (SQLException e) {
            log(e);
            return null;
        }
    }

    private void log(SQLException e) {
        plugin.getLogger().log(Level.WARNING, "Vault economy call failed: " + e.getMessage(), e);
    }

    private static EconomyResponse fail(double amount, double balance, String message) {
        return new EconomyResponse(amount, balance, ResponseType.FAILURE, message);
    }

    // ---------- has account / balance ----------

    @Override public boolean hasAccount(String playerName) { return account(uuidForName(playerName)) != null; }

    @Override public boolean hasAccount(OfflinePlayer player) { return account(player.getUniqueId()) != null; }

    @Override public boolean hasAccount(String playerName, String worldName) { return hasAccount(playerName); }

    @Override public boolean hasAccount(OfflinePlayer player, String worldName) { return hasAccount(player); }

    private double balanceOf(UUID uuid) {
        EconomyStore.Account a = account(uuid);
        return a == null ? 0 : money.toMajor(a.balance());
    }

    @Override public double getBalance(String playerName) { return balanceOf(uuidForName(playerName)); }

    @Override public double getBalance(OfflinePlayer player) { return balanceOf(player.getUniqueId()); }

    @Override public double getBalance(String playerName, String world) { return getBalance(playerName); }

    @Override public double getBalance(OfflinePlayer player, String world) { return getBalance(player); }

    private boolean hasAmount(UUID uuid, double amount) {
        Long minor = money.toMinor(amount);
        EconomyStore.Account a = account(uuid);
        return minor != null && a != null && a.balance() >= minor;
    }

    @Override public boolean has(String playerName, double amount) { return hasAmount(uuidForName(playerName), amount); }

    @Override public boolean has(OfflinePlayer player, double amount) { return hasAmount(player.getUniqueId(), amount); }

    @Override public boolean has(String playerName, String worldName, double amount) { return has(playerName, amount); }

    @Override public boolean has(OfflinePlayer player, String worldName, double amount) { return has(player, amount); }

    // ---------- withdraw / deposit ----------

    private EconomyResponse withdrawFrom(UUID uuid, double amount, String type) {
        if (uuid == null) return fail(amount, 0, "口座が見つかりません。");
        Long minor = money.toMinor(amount);
        if (minor == null) return fail(amount, balanceOf(uuid), "金額が不正です。");
        if (minor == 0) return new EconomyResponse(0, balanceOf(uuid), ResponseType.SUCCESS, null);
        try {
            EconomyStore.Change change = store.withdraw(uuid, minor, type, "vault");
            return switch (change.result()) {
                case OK -> new EconomyResponse(money.toMajor(minor), money.toMajor(change.balance()),
                        ResponseType.SUCCESS, null);
                case INSUFFICIENT -> fail(amount, balanceOf(uuid), "残高が不足しています。");
                case NO_ACCOUNT -> fail(amount, 0, "口座が見つかりません。");
                default -> fail(amount, balanceOf(uuid), "金額が不正です。");
            };
        } catch (SQLException e) {
            log(e);
            return fail(amount, 0, "データベースエラーが発生しました。");
        }
    }

    private EconomyResponse depositTo(UUID uuid, String nameIfNew, double amount, String type) {
        if (uuid == null) return fail(amount, 0, "口座が見つかりません。");
        Long minor = money.toMinor(amount);
        if (minor == null) return fail(amount, balanceOf(uuid), "金額が不正です。");
        try {
            if (type.equals("DEPOSIT") && store.getAccount(uuid) == null) {
                store.createPlayerIfMissing(uuid, nameIfNew);
            }
            if (minor == 0) return new EconomyResponse(0, balanceOf(uuid), ResponseType.SUCCESS, null);
            EconomyStore.Change change = store.deposit(uuid, minor, type, "vault");
            return switch (change.result()) {
                case OK -> new EconomyResponse(money.toMajor(minor), money.toMajor(change.balance()),
                        ResponseType.SUCCESS, null);
                case OVERFLOW -> fail(amount, balanceOf(uuid), "残高の上限を超えます。");
                case NO_ACCOUNT -> fail(amount, 0, "口座が見つかりません。");
                default -> fail(amount, balanceOf(uuid), "金額が不正です。");
            };
        } catch (SQLException e) {
            log(e);
            return fail(amount, 0, "データベースエラーが発生しました。");
        }
    }

    @Override
    public EconomyResponse withdrawPlayer(String playerName, double amount) {
        return withdrawFrom(uuidForName(playerName), amount, "WITHDRAW");
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, double amount) {
        return withdrawFrom(player.getUniqueId(), amount, "WITHDRAW");
    }

    @Override
    public EconomyResponse withdrawPlayer(String playerName, String worldName, double amount) {
        return withdrawPlayer(playerName, amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, String worldName, double amount) {
        return withdrawPlayer(player, amount);
    }

    @Override
    public EconomyResponse depositPlayer(String playerName, double amount) {
        UUID uuid = uuidForName(playerName);
        return depositTo(uuid, playerName, amount, "DEPOSIT");
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, double amount) {
        return depositTo(player.getUniqueId(), player.getName(), amount, "DEPOSIT");
    }

    @Override
    public EconomyResponse depositPlayer(String playerName, String worldName, double amount) {
        return depositPlayer(playerName, amount);
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, String worldName, double amount) {
        return depositPlayer(player, amount);
    }

    // ---------- create account ----------

    @Override
    public boolean createPlayerAccount(String playerName) {
        // Vault gives only a name here; without a UUID we cannot create a safe account.
        return hasAccount(playerName);
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player) {
        try {
            store.createPlayerIfMissing(player.getUniqueId(), player.getName());
            return true;
        } catch (SQLException e) {
            log(e);
            return false;
        }
    }

    @Override
    public boolean createPlayerAccount(String playerName, String worldName) { return createPlayerAccount(playerName); }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player, String worldName) { return createPlayerAccount(player); }

    // ---------- banks ----------

    private static String bankKey(String name) {
        return BANK_PREFIX + name.toLowerCase(Locale.ROOT);
    }

    private EconomyStore.Account bank(String name) {
        if (name == null) return null;
        try {
            return store.getAccountByKey(bankKey(name));
        } catch (SQLException e) {
            log(e);
            return null;
        }
    }

    private EconomyResponse bankResponse(EconomyStore.Account bank) {
        return new EconomyResponse(0, money.toMajor(bank.balance()), ResponseType.SUCCESS, null);
    }

    @Override
    public EconomyResponse createBank(String name, String player) {
        UUID owner = uuidForName(player);
        if (owner == null) return fail(0, 0, "プレイヤーが見つかりません: " + player);
        return createBankFor(name, owner);
    }

    @Override
    public EconomyResponse createBank(String name, OfflinePlayer player) {
        return createBankFor(name, player.getUniqueId());
    }

    private EconomyResponse createBankFor(String name, UUID owner) {
        if (name == null || name.isBlank()) return fail(0, 0, "銀行名が不正です。");
        if (bank(name) != null) return fail(0, 0, "同じ名前の銀行がすでにあります。");
        try {
            EconomyStore.Account bank = store.openAccount(bankKey(name), AccountKind.BUSINESS, name, owner);
            return bankResponse(bank);
        } catch (SQLException e) {
            log(e);
            return fail(0, 0, "データベースエラーが発生しました。");
        } catch (IllegalArgumentException e) {
            return fail(0, 0, "銀行名が不正です。");
        }
    }

    @Override
    public EconomyResponse deleteBank(String name) {
        EconomyStore.Account bank = bank(name);
        if (bank == null) return fail(0, 0, "銀行が見つかりません。");
        try {
            EconomyStore.Result result = store.closeAccount(bank.uuid(), "vault deleteBank");
            return result == EconomyStore.Result.OK
                    ? new EconomyResponse(0, 0, ResponseType.SUCCESS, null)
                    : fail(0, money.toMajor(bank.balance()), "残高が残っている銀行は削除できません。");
        } catch (SQLException e) {
            log(e);
            return fail(0, 0, "データベースエラーが発生しました。");
        }
    }

    @Override
    public EconomyResponse bankBalance(String name) {
        EconomyStore.Account bank = bank(name);
        return bank == null ? fail(0, 0, "銀行が見つかりません。") : bankResponse(bank);
    }

    @Override
    public EconomyResponse bankHas(String name, double amount) {
        EconomyStore.Account bank = bank(name);
        if (bank == null) return fail(amount, 0, "銀行が見つかりません。");
        return hasAmount(bank.uuid(), amount)
                ? new EconomyResponse(amount, money.toMajor(bank.balance()), ResponseType.SUCCESS, null)
                : fail(amount, money.toMajor(bank.balance()), "残高が不足しています。");
    }

    @Override
    public EconomyResponse bankWithdraw(String name, double amount) {
        EconomyStore.Account bank = bank(name);
        if (bank == null) return fail(amount, 0, "銀行が見つかりません。");
        return withdrawFrom(bank.uuid(), amount, "BANK_WITHDRAW");
    }

    @Override
    public EconomyResponse bankDeposit(String name, double amount) {
        EconomyStore.Account bank = bank(name);
        if (bank == null) return fail(amount, 0, "銀行が見つかりません。");
        return depositTo(bank.uuid(), null, amount, "BANK_DEPOSIT");
    }

    private EconomyResponse ownerCheck(String name, UUID player) {
        EconomyStore.Account bank = bank(name);
        if (bank == null) return fail(0, 0, "銀行が見つかりません。");
        return player != null && player.equals(bank.owner())
                ? bankResponse(bank)
                : fail(0, money.toMajor(bank.balance()), "所有者ではありません。");
    }

    @Override
    public EconomyResponse isBankOwner(String name, String playerName) { return ownerCheck(name, uuidForName(playerName)); }

    @Override
    public EconomyResponse isBankOwner(String name, OfflinePlayer player) { return ownerCheck(name, player.getUniqueId()); }

    @Override
    public EconomyResponse isBankMember(String name, String playerName) { return isBankOwner(name, playerName); }

    @Override
    public EconomyResponse isBankMember(String name, OfflinePlayer player) { return isBankOwner(name, player); }

    @Override
    public List<String> getBanks() {
        List<String> out = new ArrayList<>();
        try {
            for (EconomyStore.Account a : store.accountsWithKeyPrefix(BANK_PREFIX)) out.add(a.name());
        } catch (SQLException e) {
            log(e);
        }
        return out;
    }
}
