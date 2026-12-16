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
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Commands and the join listener never touch the database on the main (server tick) thread:
 * the work runs on a single "PotetoEconomy-DB" thread, in the order it was submitted, and the
 * replies are sent back on the main thread.
 */
public final class PotetoEconomyPlugin extends JavaPlugin implements Listener, EconomyApi {
    private static final NamedTextColor ERROR = NamedTextColor.RED;

    private EconomyStore store;
    private ExecutorService db;
    private Money money;
    private String currencyName;
    private long minimumPay;
    private int baltopPageSize;

    @FunctionalInterface
    private interface SqlCall<T> {
        T call() throws SQLException;
    }

    /** Result of looking a player up by the name typed in a command. */
    private record Lookup(EconomyStore.Account account, int matches) {
        boolean found() { return account != null; }
    }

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
        db = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "PotetoEconomy-DB");
            t.setDaemon(true);
            return t;
        });

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getServicesManager().register(EconomyApi.class, this, this, ServicePriority.Normal);
        getLogger().info("PotetoEconomy enabled (currency: " + currencyName + ")");
    }

    @Override
    public void onDisable() {
        if (db != null) {
            db.shutdown();
            try {
                if (!db.awaitTermination(10, TimeUnit.SECONDS)) {
                    getLogger().warning("Economy database tasks did not finish within 10 seconds.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (store != null) {
            try { store.close(); } catch (SQLException ignored) {}
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        try {
            db.execute(() -> {
                try {
                    store.ensureAccount(uuid, name);
                } catch (SQLException e) {
                    getLogger().warning("Failed to create account for " + name + ": " + e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            getLogger().warning("Economy is shutting down; skipped account check for " + name);
        }
    }

    // ---------- threading helpers ----------

    /** Runs {@code work} on the DB thread, then {@code onMain} with its result on the main thread. */
    private <T> void runDb(CommandSender sender, SqlCall<T> work, Consumer<T> onMain) {
        CompletableFuture<T> future;
        try {
            future = CompletableFuture.supplyAsync(() -> {
                try {
                    return work.call();
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            }, db);
        } catch (RejectedExecutionException e) {
            sender.sendMessage(Component.text("経済プラグインが停止中です。", ERROR));
            return;
        }
        future.whenComplete((value, error) -> runOnMain(() -> {
            if (error != null) {
                Throwable cause = error instanceof CompletionException && error.getCause() != null
                        ? error.getCause() : error;
                sender.sendMessage(Component.text("データベースエラーが発生しました。", ERROR));
                getLogger().log(Level.WARNING, "Command error: " + cause.getMessage(), cause);
                return;
            }
            onMain.accept(value);
        }));
    }

    private void runOnMain(Runnable task) {
        if (!isEnabled()) return;
        try {
            getServer().getScheduler().runTask(this, task);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin was disabled between the check and the call.
        }
    }

    private <T> CompletableFuture<T> submitApi(java.util.function.Supplier<T> call, T onRejected) {
        try {
            return CompletableFuture.supplyAsync(call, db);
        } catch (RejectedExecutionException e) {
            return CompletableFuture.completedFuture(onRejected);
        }
    }

    /**
     * Finds the account for a name typed in a command. Must run on the DB thread.
     * An online player with that exact name always wins (and claims the name). Otherwise only
     * the account that most recently joined with that name counts; if old data still has
     * several such accounts, nothing is picked.
     */
    private Lookup lookup(UUID onlineUuid, String onlineName, String typed) throws SQLException {
        if (onlineUuid != null) {
            return new Lookup(store.ensureAccount(onlineUuid, onlineName), 1);
        }
        List<EconomyStore.Account> matches = store.findCurrentByName(typed);
        return new Lookup(matches.size() == 1 ? matches.get(0) : null, matches.size());
    }

    private void sendLookupFailure(CommandSender sender, String typed, Lookup lookup, String notFoundHint) {
        if (lookup.matches() > 1) {
            sender.sendMessage(Component.text("「" + typed + "」という名前の口座が複数あります。"
                    + "名前を変えたプレイヤーがいる可能性があるため、本人がログインしてからやり直してください。",
                    ERROR));
        } else {
            sender.sendMessage(Component.text("口座が見つかりません: " + typed + notFoundHint, ERROR));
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
        return b >= 0 && b >= amount;
    }

    @Override
    public long deposit(UUID uuid, String name, long amount, String reason) {
        if (amount <= 0) return -1;
        try {
            if (store.getAccount(uuid) == null) {
                if (name == null) return -1;
                store.ensureAccount(uuid, name);
            }
            EconomyStore.Change change = store.deposit(uuid, amount, "DEPOSIT", reason);
            return change.ok() ? change.balance() : -1;
        } catch (SQLException e) { return -1; }
    }

    @Override
    public long withdraw(UUID uuid, long amount, String reason) {
        try {
            EconomyStore.Change change = store.withdraw(uuid, amount, "WITHDRAW", reason);
            return change.ok() ? change.balance() : -1;
        } catch (SQLException e) { return -1; }
    }

    @Override
    public boolean transfer(UUID from, UUID to, long amount, String reason) {
        try {
            return store.transfer(from, to, amount, reason) == EconomyStore.Result.OK;
        } catch (SQLException e) { return false; }
    }

    @Override
    public CompletableFuture<Long> balanceAsync(UUID uuid) {
        return submitApi(() -> balance(uuid), -1L);
    }

    @Override
    public CompletableFuture<Long> depositAsync(UUID uuid, String name, long amount, String reason) {
        return submitApi(() -> deposit(uuid, name, amount, reason), -1L);
    }

    @Override
    public CompletableFuture<Long> withdrawAsync(UUID uuid, long amount, String reason) {
        return submitApi(() -> withdraw(uuid, amount, reason), -1L);
    }

    @Override
    public CompletableFuture<Boolean> transferAsync(UUID from, UUID to, long amount, String reason) {
        return submitApi(() -> transfer(from, to, amount, reason), false);
    }

    // ---------- Commands ----------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return switch (command.getName().toLowerCase()) {
            case "balance" -> cmdBalance(sender, args);
            case "pay" -> cmdPay(sender, args);
            case "baltop" -> cmdBaltop(sender, args);
            case "history" -> cmdHistory(sender, args);
            case "eco" -> cmdEco(sender, args);
            default -> false;
        };
    }

    private boolean cmdBalance(CommandSender sender, String[] args) {
        if (args.length >= 1) {
            if (!sender.hasPermission("potetoeconomy.balance.others")) {
                sender.sendMessage(Component.text("他人の残高を見る権限がありません。", ERROR));
                return true;
            }
            String typed = args[0];
            Player online = Bukkit.getPlayerExact(typed);
            UUID onlineUuid = online == null ? null : online.getUniqueId();
            String onlineName = online == null ? null : online.getName();
            runDb(sender, () -> lookup(onlineUuid, onlineName, typed), lookup -> {
                if (!lookup.found()) {
                    sendLookupFailure(sender, typed, lookup, "");
                    return;
                }
                sendBalance(sender, lookup.account());
            });
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("コンソールからは /balance <player> を使ってください。");
            return true;
        }
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        runDb(sender, () -> store.ensureAccount(uuid, name), account -> sendBalance(sender, account));
        return true;
    }

    private void sendBalance(CommandSender sender, EconomyStore.Account account) {
        sender.sendMessage(Component.text(account.name() + " の残高: ", NamedTextColor.GRAY)
                .append(Component.text(money.format(account.balance()), NamedTextColor.GOLD)));
    }

    private record PayOutcome(Lookup target, boolean self, EconomyStore.Result result) {}

    private boolean cmdPay(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("コンソールからは送金できません。");
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(Component.text("使い方: /pay <player> <amount>", NamedTextColor.YELLOW));
            return true;
        }
        Long amount = money.parse(args[1]);
        if (amount == null || amount <= 0 || amount < minimumPay) {
            sender.sendMessage(Component.text("金額が不正です（最低 " + money.format(minimumPay) + "）。", ERROR));
            return true;
        }
        String typed = args[0];
        UUID senderUuid = player.getUniqueId();
        String senderName = player.getName();
        Player online = Bukkit.getPlayerExact(typed);
        UUID onlineUuid = online == null ? null : online.getUniqueId();
        String onlineName = online == null ? null : online.getName();
        long payAmount = amount;

        runDb(sender, () -> {
            Lookup target = lookup(onlineUuid, onlineName, typed);
            if (!target.found()) return new PayOutcome(target, false, null);
            if (target.account().uuid().equals(senderUuid)) return new PayOutcome(target, true, null);
            store.ensureAccount(senderUuid, senderName);
            return new PayOutcome(target, false,
                    store.transfer(senderUuid, target.account().uuid(), payAmount, "pay command"));
        }, outcome -> {
            if (!outcome.target().found()) {
                sendLookupFailure(sender, typed, outcome.target(), "（一度も参加していないプレイヤーには送れません）");
                return;
            }
            if (outcome.self()) {
                sender.sendMessage(Component.text("自分自身には送金できません。", ERROR));
                return;
            }
            EconomyStore.Account target = outcome.target().account();
            switch (outcome.result()) {
                case OK -> {
                    sender.sendMessage(Component.text(target.name() + " に " + money.format(payAmount)
                            + " を送金しました。", NamedTextColor.GREEN));
                    Player receiver = Bukkit.getPlayer(target.uuid());
                    if (receiver != null) {
                        receiver.sendMessage(Component.text(senderName + " から " + money.format(payAmount)
                                + " を受け取りました。", NamedTextColor.GREEN));
                    }
                }
                case INSUFFICIENT -> sender.sendMessage(Component.text("残高が不足しています。", ERROR));
                case NO_ACCOUNT -> sender.sendMessage(Component.text("口座が見つかりません。", ERROR));
                case SAME_ACCOUNT -> sender.sendMessage(Component.text("自分自身には送金できません。", ERROR));
                case OVERFLOW -> sender.sendMessage(Component.text("相手の残高が上限を超えるため送金できません。", ERROR));
                case INVALID_AMOUNT -> sender.sendMessage(Component.text("金額が不正です。", ERROR));
            }
        });
        return true;
    }

    private boolean cmdBaltop(CommandSender sender, String[] args) {
        int page = 1;
        if (args.length >= 1) {
            try { page = Math.max(1, Integer.parseInt(args[0])); }
            catch (NumberFormatException e) {
                sender.sendMessage(Component.text("ページ番号が不正です。", ERROR));
                return true;
            }
        }
        int shownPage = page;
        int offset = (int) Math.min(Integer.MAX_VALUE, (long) (page - 1) * baltopPageSize);
        runDb(sender, () -> store.topBalances(baltopPageSize, offset), top -> {
            sender.sendMessage(Component.text("--- 残高ランキング（" + shownPage + "ページ目） ---",
                    NamedTextColor.GOLD));
            if (top.isEmpty()) {
                sender.sendMessage(Component.text("表示する口座がありません。", NamedTextColor.GRAY));
                return;
            }
            int rank = offset + 1;
            for (EconomyStore.Account a : top) {
                sender.sendMessage(Component.text(rank++ + ". " + a.name() + " : ", NamedTextColor.GRAY)
                        .append(Component.text(money.format(a.balance()), NamedTextColor.GOLD)));
            }
        });
        return true;
    }

    private boolean cmdHistory(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("コンソールからは使えません。");
            return true;
        }
        int parsed = 10;
        if (args.length >= 1) {
            try { parsed = Math.max(1, Math.min(50, Integer.parseInt(args[0]))); }
            catch (NumberFormatException ignored) {}
        }
        int count = parsed;
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        runDb(sender, () -> {
            store.ensureAccount(uuid, name);
            return store.history(uuid, count);
        }, entries -> {
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("MM/dd HH:mm")
                    .withZone(ZoneId.systemDefault());
            sender.sendMessage(Component.text("--- 取引履歴（直近" + count + "件） ---", NamedTextColor.GOLD));
            for (EconomyStore.LedgerEntry e : entries) {
                String sign = e.delta() >= 0 ? "+" : "-";
                NamedTextColor color = e.delta() >= 0 ? NamedTextColor.GREEN : NamedTextColor.RED;
                sender.sendMessage(Component.text(
                        fmt.format(Instant.ofEpochMilli(e.timestamp())) + " " + e.type() + " ", NamedTextColor.GRAY)
                        .append(Component.text(sign + money.format(Math.abs(e.delta())), color))
                        .append(Component.text(" 残高 " + money.format(e.balanceAfter()), NamedTextColor.GRAY)));
            }
        });
        return true;
    }

    private record EcoOutcome(Lookup target, EconomyStore.Change change) {}

    private boolean cmdEco(CommandSender sender, String[] args) {
        if (!sender.hasPermission("potetoeconomy.admin")) {
            sender.sendMessage(Component.text("このコマンドを使う権限がありません。", ERROR));
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(Component.text("使い方: /eco <give|take|set|reset> <player> [amount]",
                    NamedTextColor.YELLOW));
            return true;
        }
        String action = args[0].toLowerCase();
        String typed = args[1];
        String by = "by " + sender.getName();
        long amount;
        switch (action) {
            case "give", "take", "set" -> {
                if (args.length < 3) {
                    sender.sendMessage(Component.text("金額を指定してください。", NamedTextColor.YELLOW));
                    return true;
                }
                Long parsed = money.parse(args[2]);
                if (parsed == null) {
                    sender.sendMessage(Component.text("金額が不正です。", ERROR));
                    return true;
                }
                amount = parsed;
            }
            case "reset" -> amount = money.fromMajor(getConfig().getDouble("initial-balance", 1000));
            default -> {
                sender.sendMessage(Component.text("使い方: /eco <give|take|set|reset> <player> [amount]",
                        NamedTextColor.YELLOW));
                return true;
            }
        }
        Player online = Bukkit.getPlayerExact(typed);
        UUID onlineUuid = online == null ? null : online.getUniqueId();
        String onlineName = online == null ? null : online.getName();

        runDb(sender, () -> {
            Lookup target = lookup(onlineUuid, onlineName, typed);
            if (!target.found()) return new EcoOutcome(target, null);
            UUID uuid = target.account().uuid();
            EconomyStore.Change change = switch (action) {
                case "give" -> store.adjust(uuid, amount, "ADMIN_GIVE", by);
                case "take" -> store.adjust(uuid, -amount, "ADMIN_TAKE", by);
                case "set" -> store.setBalance(uuid, amount, "ADMIN_SET", by);
                default -> store.setBalance(uuid, amount, "ADMIN_RESET", by);
            };
            return new EcoOutcome(target, change);
        }, outcome -> {
            if (!outcome.target().found()) {
                sendLookupFailure(sender, typed, outcome.target(), "");
                return;
            }
            EconomyStore.Change change = outcome.change();
            switch (change.result()) {
                case OK -> sender.sendMessage(Component.text(outcome.target().account().name()
                        + " の残高を " + money.format(change.balance()) + " にしました。", NamedTextColor.GREEN));
                case OVERFLOW -> sender.sendMessage(Component.text("残高が上限を超えるため変更できません。", ERROR));
                case NO_ACCOUNT -> sender.sendMessage(Component.text("口座が見つかりません。", ERROR));
                default -> sender.sendMessage(Component.text("金額が不正です。", ERROR));
            }
        });
        return true;
    }
}
