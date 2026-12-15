package jp.poteto.economy;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

public final class PotetoEconomyPlugin extends JavaPlugin implements Listener, EconomyApi {
    private EconomyStore store;
    private Money money;
    private String currencyName;
    private long minimumPay;
    private int baltopPageSize;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        currencyName = getConfig().getString("currency.name", "円");
        money = new Money(getConfig().getInt("currency.decimals", 2),
                getConfig().getString("currency.symbol", "¥"));
        long initial = money.fromMajor(getConfig().getDouble("initial-balance", 1000));
        minimumPay = money.fromMajor(getConfig().getDouble("minimum-pay", 1));
        baltopPageSize = Math.max(1, getConfig().getInt("baltop-page-size", 10));

        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            store = new EconomyStore(new File(getDataFolder(), "economy.db"), initial);
        } catch (SQLException e) {
            getLogger().severe("Failed to open economy database: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getServicesManager().register(EconomyApi.class, this, this, ServicePriority.Normal);
        getLogger().info("PotetoEconomy enabled (currency: " + currencyName + ")");
    }

    @Override
    public void onDisable() {
        if (store != null) {
            try { store.close(); } catch (SQLException ignored) {}
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        try {
            store.ensureAccount(player.getUniqueId(), player.getName());
        } catch (SQLException e) {
            getLogger().warning("Failed to create account for " + player.getName() + ": " + e.getMessage());
        }
    }

    // ---------- EconomyApi ----------

    @Override public Money money() { return money; }

    @Override
    public long balance(UUID uuid) {
        try {
            EconomyStore.Account a = store.getAccount(uuid);
            return a == null ? -1 : a.balance();
        } catch (SQLException e) { return -1; }
    }

    @Override
    public boolean has(UUID uuid, long amount) {
        long b = balance(uuid);
        return b >= amount;
    }

    @Override
    public long deposit(UUID uuid, String name, long amount, String reason) {
        if (amount <= 0) return -1;
        try {
            store.ensureAccount(uuid, name);
            return store.adjust(uuid, amount, "DEPOSIT", reason);
        } catch (SQLException e) { return -1; }
    }

    @Override
    public long withdraw(UUID uuid, long amount, String reason) {
        if (amount <= 0 || !has(uuid, amount)) return -1;
        try {
            return store.adjust(uuid, -amount, "WITHDRAW", reason);
        } catch (SQLException e) { return -1; }
    }

    @Override
    public boolean transfer(UUID from, UUID to, long amount, String reason) {
        if (amount <= 0) return false;
        try {
            return store.transfer(from, to, amount, reason) == EconomyStore.TransferResult.OK;
        } catch (SQLException e) { return false; }
    }

    // ---------- Commands ----------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            return switch (command.getName().toLowerCase()) {
                case "balance" -> cmdBalance(sender, args);
                case "pay" -> cmdPay(sender, args);
                case "baltop" -> cmdBaltop(sender, args);
                case "history" -> cmdHistory(sender, args);
                case "eco" -> cmdEco(sender, args);
                default -> false;
            };
        } catch (SQLException e) {
            sender.sendMessage(Component.text("データベースエラーが発生しました。", NamedTextColor.RED));
            getLogger().warning("Command error: " + e.getMessage());
            return true;
        }
    }

    private boolean cmdBalance(CommandSender sender, String[] args) throws SQLException {
        EconomyStore.Account account;
        if (args.length >= 1) {
            if (!sender.hasPermission("potetoeconomy.balance.others")) {
                sender.sendMessage(Component.text("他人の残高を見る権限がありません。", NamedTextColor.RED));
                return true;
            }
            account = store.getAccountByName(args[0]);
            if (account == null) {
                sender.sendMessage(Component.text("口座が見つかりません: " + args[0], NamedTextColor.RED));
                return true;
            }
        } else {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("コンソールからは /balance <player> を使ってください。");
                return true;
            }
            account = store.ensureAccount(player.getUniqueId(), player.getName());
        }
        sender.sendMessage(Component.text(account.name() + " の残高: ", NamedTextColor.GRAY)
                .append(Component.text(money.format(account.balance()), NamedTextColor.GOLD)));
        return true;
    }

    private boolean cmdPay(CommandSender sender, String[] args) throws SQLException {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("コンソールからは送金できません。");
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(Component.text("使い方: /pay <player> <amount>", NamedTextColor.YELLOW));
            return true;
        }
        Long amount = money.parse(args[1]);
        if (amount == null || amount < minimumPay) {
            sender.sendMessage(Component.text("金額が不正です（最低 " + money.format(minimumPay) + "）。",
                    NamedTextColor.RED));
            return true;
        }
        EconomyStore.Account target = store.getAccountByName(args[0]);
        if (target == null) {
            sender.sendMessage(Component.text("口座が見つかりません: " + args[0]
                    + "（一度も参加していないプレイヤーには送れません）", NamedTextColor.RED));
            return true;
        }
        if (target.uuid().equals(player.getUniqueId())) {
            sender.sendMessage(Component.text("自分自身には送金できません。", NamedTextColor.RED));
            return true;
        }
        store.ensureAccount(player.getUniqueId(), player.getName());
        EconomyStore.TransferResult result =
                store.transfer(player.getUniqueId(), target.uuid(), amount, "pay command");
        switch (result) {
            case OK -> {
                sender.sendMessage(Component.text(target.name() + " に " + money.format(amount)
                        + " を送金しました。", NamedTextColor.GREEN));
                Player online = Bukkit.getPlayer(target.uuid());
                if (online != null) {
                    online.sendMessage(Component.text(player.getName() + " から " + money.format(amount)
                            + " を受け取りました。", NamedTextColor.GREEN));
                }
            }
            case INSUFFICIENT -> sender.sendMessage(
                    Component.text("残高が不足しています。", NamedTextColor.RED));
            case NO_ACCOUNT -> sender.sendMessage(
                    Component.text("口座が見つかりません。", NamedTextColor.RED));
        }
        return true;
    }

    private boolean cmdBaltop(CommandSender sender, String[] args) throws SQLException {
        int page = 1;
        if (args.length >= 1) {
            try { page = Math.max(1, Integer.parseInt(args[0])); }
            catch (NumberFormatException e) {
                sender.sendMessage(Component.text("ページ番号が不正です。", NamedTextColor.RED));
                return true;
            }
        }
        List<EconomyStore.Account> top =
                store.topBalances(baltopPageSize, (page - 1) * baltopPageSize);
        sender.sendMessage(Component.text("--- 残高ランキング（" + page + "ページ目） ---",
                NamedTextColor.GOLD));
        if (top.isEmpty()) {
            sender.sendMessage(Component.text("表示する口座がありません。", NamedTextColor.GRAY));
            return true;
        }
        int rank = (page - 1) * baltopPageSize + 1;
        for (EconomyStore.Account a : top) {
            sender.sendMessage(Component.text(rank++ + ". " + a.name() + " : ", NamedTextColor.GRAY)
                    .append(Component.text(money.format(a.balance()), NamedTextColor.GOLD)));
        }
        return true;
    }

    private boolean cmdHistory(CommandSender sender, String[] args) throws SQLException {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("コンソールからは使えません。");
            return true;
        }
        int count = 10;
        if (args.length >= 1) {
            try { count = Math.max(1, Math.min(50, Integer.parseInt(args[0]))); }
            catch (NumberFormatException ignored) {}
        }
        store.ensureAccount(player.getUniqueId(), player.getName());
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("MM/dd HH:mm")
                .withZone(ZoneId.systemDefault());
        sender.sendMessage(Component.text("--- 取引履歴（直近" + count + "件） ---", NamedTextColor.GOLD));
        for (EconomyStore.LedgerEntry e : store.history(player.getUniqueId(), count)) {
            String sign = e.delta() >= 0 ? "+" : "-";
            NamedTextColor color = e.delta() >= 0 ? NamedTextColor.GREEN : NamedTextColor.RED;
            sender.sendMessage(Component.text(
                    fmt.format(Instant.ofEpochMilli(e.timestamp())) + " " + e.type() + " ", NamedTextColor.GRAY)
                    .append(Component.text(sign + money.format(Math.abs(e.delta())), color))
                    .append(Component.text(" 残高 " + money.format(e.balanceAfter()), NamedTextColor.GRAY)));
        }
        return true;
    }

    private boolean cmdEco(CommandSender sender, String[] args) throws SQLException {
        if (args.length < 2) {
            sender.sendMessage(Component.text("使い方: /eco <give|take|set|reset> <player> [amount]",
                    NamedTextColor.YELLOW));
            return true;
        }
        String action = args[0].toLowerCase();
        EconomyStore.Account target = store.getAccountByName(args[1]);
        if (target == null) {
            sender.sendMessage(Component.text("口座が見つかりません: " + args[1], NamedTextColor.RED));
            return true;
        }
        long newBalance;
        switch (action) {
            case "give", "take", "set" -> {
                if (args.length < 3) {
                    sender.sendMessage(Component.text("金額を指定してください。", NamedTextColor.YELLOW));
                    return true;
                }
                Long amount = money.parse(args[2]);
                if (amount == null) {
                    sender.sendMessage(Component.text("金額が不正です。", NamedTextColor.RED));
                    return true;
                }
                newBalance = switch (action) {
                    case "give" -> store.adjust(target.uuid(), amount, "ADMIN_GIVE", "by " + sender.getName());
                    case "take" -> store.adjust(target.uuid(), -amount, "ADMIN_TAKE", "by " + sender.getName());
                    default -> store.setBalance(target.uuid(), amount, "ADMIN_SET", "by " + sender.getName());
                };
            }
            case "reset" -> newBalance = store.setBalance(target.uuid(),
                    money.fromMajor(getConfig().getDouble("initial-balance", 1000)),
                    "ADMIN_RESET", "by " + sender.getName());
            default -> {
                sender.sendMessage(Component.text("使い方: /eco <give|take|set|reset> <player> [amount]",
                        NamedTextColor.YELLOW));
                return true;
            }
        }
        sender.sendMessage(Component.text(target.name() + " の残高を " + money.format(newBalance)
                + " にしました。", NamedTextColor.GREEN));
        return true;
    }
}
