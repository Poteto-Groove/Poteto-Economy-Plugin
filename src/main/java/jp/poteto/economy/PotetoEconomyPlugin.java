package jp.poteto.economy;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import jp.poteto.economy.event.BalanceChange;
import jp.poteto.economy.event.EconomyTransactionEvent;
import jp.poteto.economy.storage.Dialect;
import jp.poteto.economy.storage.MariaDbDatabase;

import java.io.File;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
    private static final String ECO_USAGE = "使い方: /eco <give|take|set|reset> <player> [amount]"
            + " ／ /eco import essentials [confirm] ／ /eco migrate sqlite [confirm]";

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

    /**
     * Opens the database and registers the Vault provider while plugins are still loading, so
     * plugins that look for a Vault economy when they are enabled find this one, whichever of
     * them is enabled first.
     */
    @Override
    public void onLoad() {
        saveDefaultConfig();
        currencyName = getConfig().getString("currency.name", "円");
        money = new Money(getConfig().getInt("currency.decimals", 2),
                getConfig().getString("currency.symbol", "¥"));
        long initial = money.fromMajor(getConfig().getDouble("initial-balance", 1000));
        minimumPay = money.fromMajor(getConfig().getDouble("minimum-pay", 1));
        baltopPageSize = Math.max(1, getConfig().getInt("baltop-page-size", 10));

        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            store = openStore(initial);
        } catch (SQLException | RuntimeException e) {
            // RuntimeException: the connection pool throws one when MariaDB cannot be reached.
            getLogger().severe("Failed to open economy database: " + e.getMessage());
            store = null;
            return;
        }
        getLogger().info("Economy database: " + store.describe());
        hookVault();
    }

    @Override
    public void onEnable() {
        if (store == null) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        db = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "PotetoEconomy-DB");
            t.setDaemon(true);
            return t;
        });

        store.setListener(this::fireTransactionEvent);

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getServicesManager().register(EconomyApi.class, this, this, ServicePriority.Normal);
        getLogger().info("PotetoEconomy enabled (currency: " + currencyName + ")");
    }

    private File sqliteFile() {
        return new File(getDataFolder(), "economy.db");
    }

    /**
     * storage.type: "sqlite" (default, one file per server) or "mariadb" (one database shared by
     * every server that points at it).
     */
    private EconomyStore openStore(long initial) throws SQLException {
        String type = getConfig().getString("storage.type", "sqlite").strip().toLowerCase(Locale.ROOT);
        switch (type) {
            case "sqlite" -> {
                return new EconomyStore(sqliteFile(), initial);
            }
            case "mariadb" -> {
                String password = getConfig().getString("storage.mariadb.password", "");
                if (password == null || password.isEmpty()) {
                    throw new SQLException("storage.mariadb.password is empty in config.yml");
                }
                MariaDbDatabase.Settings settings = new MariaDbDatabase.Settings(
                        getConfig().getString("storage.mariadb.host", "localhost").strip(),
                        getConfig().getInt("storage.mariadb.port", 3306),
                        getConfig().getString("storage.mariadb.database", "poteto_economy").strip(),
                        getConfig().getString("storage.mariadb.username", "economy").strip(),
                        password,
                        getConfig().getInt("storage.mariadb.pool-size", 4),
                        getConfig().getString("storage.mariadb.options", ""));
                return new EconomyStore(new MariaDbDatabase(settings), initial);
            }
            default -> throw new SQLException("storage.type must be sqlite or mariadb, not \"" + type + "\"");
        }
    }

    /** Registers the Vault economy provider when Vault or VaultUnlocked is installed. */
    private void hookVault() {
        if (!getConfig().getBoolean("vault.enabled", true)) return;
        var pm = getServer().getPluginManager();
        if (pm.getPlugin("Vault") == null && pm.getPlugin("VaultUnlocked") == null) return;
        ServicePriority priority;
        try {
            priority = ServicePriority.valueOf(getConfig().getString("vault.priority", "High"));
        } catch (IllegalArgumentException e) {
            getLogger().warning("vault.priority must be Lowest, Low, Normal, High or Highest; using High.");
            priority = ServicePriority.High;
        }
        try {
            jp.poteto.economy.vault.VaultEconomy.register(this, store, money, currencyName, priority);
            getLogger().info("Registered as the Vault economy provider (priority " + priority + ").");
        } catch (NoClassDefFoundError e) {
            getLogger().warning("Vault is installed but its economy API was not found; Vault support is off.");
        }
    }

    /** Store listener: runs on whichever thread changed money; the event fires on the main thread. */
    private void fireTransactionEvent(EconomyStore.Transaction tx) {
        List<BalanceChange> changes = new ArrayList<>(tx.postings().size());
        for (EconomyStore.Posting p : tx.postings()) {
            changes.add(new BalanceChange(p.account(), p.delta(), p.balanceAfter(), p.entryType(), p.counterparty()));
        }
        EconomyTransactionEvent event = new EconomyTransactionEvent(
                UUID.fromString(tx.txId()), tx.timestamp(), tx.type(), tx.reason(), changes);
        runOnMain(() -> getServer().getPluginManager().callEvent(event));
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
                store.createPlayerIfMissing(uuid, name);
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

    @Override
    public UUID openAccount(String key, AccountKind kind, String name, UUID owner) {
        try {
            return store.openAccount(key, kind, name, owner).uuid();
        } catch (SQLException e) { return null; }
    }

    @Override
    public Optional<UUID> findAccount(String key) {
        try {
            EconomyStore.Account a = store.getAccountByKey(key);
            return a == null ? Optional.empty() : Optional.of(a.uuid());
        } catch (SQLException e) { return Optional.empty(); }
    }

    @Override
    public boolean closeAccount(UUID account, String reason) {
        try {
            return store.closeAccount(account, reason) == EconomyStore.Result.OK;
        } catch (SQLException e) { return false; }
    }

    @Override
    public boolean transferMany(UUID from, Map<UUID, Long> payouts, String type, String reason) {
        try {
            return store.transferMany(from, payouts, type == null ? "TRANSFER_MANY" : type, reason)
                    == EconomyStore.Result.OK;
        } catch (SQLException e) { return false; }
    }

    @Override
    public CompletableFuture<Boolean> transferManyAsync(UUID from, Map<UUID, Long> payouts, String type,
                                                        String reason) {
        Map<UUID, Long> copy = new java.util.LinkedHashMap<>(payouts);
        return submitApi(() -> transferMany(from, copy, type, reason), false);
    }

    // ---------- Commands ----------

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        Collection<String> online = new ArrayList<>();
        Player self = sender instanceof Player p ? p : null;
        for (Player p : getServer().getOnlinePlayers()) {
            if (self == null || self.canSee(p)) online.add(p.getName());
        }
        return Completions.complete(command.getName(), args, online,
                self == null ? null : self.getName(), sender::hasPermission);
    }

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
            sender.sendMessage(Component.text(ECO_USAGE, NamedTextColor.YELLOW));
            return true;
        }
        String action = args[0].toLowerCase(Locale.ROOT);
        if (action.equals("import")) {
            return cmdEcoImport(sender, args);
        }
        if (action.equals("migrate")) {
            return cmdEcoMigrate(sender, args);
        }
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
                sender.sendMessage(Component.text(ECO_USAGE, NamedTextColor.YELLOW));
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

    /** Counts for /eco import essentials. */
    private static final class ImportTally {
        int files, created, updated, alreadyImported, hasActivity;
        int npc, noMoney, badMoney, notPlayerFile, negative, roundedDown, tooLarge;
        long total;
    }

    /**
     * /eco import essentials [confirm]: copies balances from EssentialsX userdata. Without
     * "confirm" it only reports what would happen. Accounts that already have activity here are
     * left alone, and an account is never imported twice, so running it again is harmless.
     */
    private boolean cmdEcoImport(CommandSender sender, String[] args) {
        if (args.length < 2 || !args[1].equalsIgnoreCase("essentials")) {
            sender.sendMessage(Component.text("使い方: /eco import essentials [confirm]", NamedTextColor.YELLOW));
            return true;
        }
        boolean confirm = args.length >= 3 && args[2].equalsIgnoreCase("confirm");
        File folder = new File(getDataFolder().getParentFile(), "Essentials" + File.separator + "userdata");
        if (!folder.isDirectory()) {
            sender.sendMessage(Component.text("EssentialsX のデータが見つかりません: " + folder.getPath(), ERROR));
            return true;
        }
        int decimals = money.decimals();
        String reason = "essentials import by " + sender.getName();
        sender.sendMessage(Component.text(confirm ? "EssentialsX の残高を取り込んでいます…"
                : "EssentialsX の残高を確認しています（まだ何も変えません）…", NamedTextColor.GRAY));
        runDb(sender, () -> {
            ImportTally t = new ImportTally();
            File[] files = folder.listFiles((dir, name) -> name.endsWith(".yml"));
            if (files == null) files = new File[0];
            for (File file : files) {
                t.files++;
                EssentialsImport.Parsed parsed = EssentialsImport.parse(file.getName(),
                        YamlConfiguration.loadConfiguration(file).getValues(false));
                if (parsed.skip() != null) {
                    switch (parsed.skip()) {
                        case NPC -> t.npc++;
                        case NO_MONEY -> t.noMoney++;
                        case BAD_MONEY -> t.badMoney++;
                        case NOT_A_PLAYER_FILE -> t.notPlayerFile++;
                    }
                    continue;
                }
                EssentialsImport.Entry entry = parsed.entry();
                EssentialsImport.Amount amount = EssentialsImport.toMinor(entry.money(), decimals);
                if (amount.tooLarge()) { t.tooLarge++; continue; }
                if (amount.wasNegative()) t.negative++;
                if (amount.roundedDown()) t.roundedDown++;
                EconomyStore.ImportResult result = confirm
                        ? store.importBalance(entry.uuid(), entry.name(), amount.minor(), reason)
                        : store.previewImport(entry.uuid());
                switch (result) {
                    case CREATED -> { t.created++; t.total += amount.minor(); }
                    case UPDATED -> { t.updated++; t.total += amount.minor(); }
                    case ALREADY_IMPORTED -> t.alreadyImported++;
                    case HAS_ACTIVITY -> t.hasActivity++;
                }
            }
            return t;
        }, t -> {
            String verb = confirm ? "取り込みました" : "取り込めます";
            sender.sendMessage(Component.text("--- EssentialsX 残高の取り込み"
                    + (confirm ? "（実行）" : "（確認のみ）") + " ---", NamedTextColor.GOLD));
            sender.sendMessage(Component.text("ファイル " + t.files + " 件のうち、新規口座 " + t.created
                    + " 件・初期残高のままの口座 " + t.updated + " 件を" + verb + "（合計 "
                    + money.format(t.total) + "）。", NamedTextColor.GREEN));
            if (t.hasActivity > 0) {
                sender.sendMessage(Component.text("すでにこちらで取引がある口座 " + t.hasActivity
                        + " 件はそのままにしました。必要なら /eco set で直してください。", NamedTextColor.YELLOW));
            }
            if (t.alreadyImported > 0) {
                sender.sendMessage(Component.text("取り込み済みの口座 " + t.alreadyImported + " 件は飛ばしました。",
                        NamedTextColor.GRAY));
            }
            int skipped = t.npc + t.noMoney + t.badMoney + t.notPlayerFile + t.tooLarge;
            if (skipped > 0) {
                sender.sendMessage(Component.text("対象外 " + skipped + " 件（NPC " + t.npc + "・残高なし "
                        + t.noMoney + "・読めない残高 " + t.badMoney + "・プレイヤー以外のファイル "
                        + t.notPlayerFile + "・大きすぎる残高 " + t.tooLarge + "）。", NamedTextColor.GRAY));
            }
            if (t.negative > 0 || t.roundedDown > 0) {
                sender.sendMessage(Component.text("マイナス残高を 0 にした口座 " + t.negative + " 件、小数点以下 "
                        + decimals + " 桁より細かい分を切り捨てた口座 " + t.roundedDown + " 件。", NamedTextColor.GRAY));
            }
            if (!confirm) {
                sender.sendMessage(Component.text("実行するには /eco import essentials confirm", NamedTextColor.YELLOW));
            }
        });
        return true;
    }

    /**
     * /eco migrate sqlite [confirm]: copies this server's economy.db (accounts and the whole
     * ledger) into the MariaDB it now uses. Without "confirm" it only reports what would happen.
     * Runs only into an empty database and only once; economy.db itself is left as it is.
     */
    private boolean cmdEcoMigrate(CommandSender sender, String[] args) {
        if (args.length < 2 || !args[1].equalsIgnoreCase("sqlite")) {
            sender.sendMessage(Component.text("使い方: /eco migrate sqlite [confirm]", NamedTextColor.YELLOW));
            return true;
        }
        if (store.dialect() != Dialect.MARIADB) {
            sender.sendMessage(Component.text("config.yml の storage.type を mariadb にして再起動してから使ってください。",
                    ERROR));
            return true;
        }
        File file = sqliteFile();
        if (!file.isFile()) {
            sender.sendMessage(Component.text("移行元の SQLite ファイルが見つかりません: " + file.getPath(), ERROR));
            return true;
        }
        boolean confirm = args.length >= 3 && args[2].equalsIgnoreCase("confirm");
        long initial = money.fromMajor(getConfig().getDouble("initial-balance", 1000));
        String label = "sqlite " + file.getName() + " by " + sender.getName();
        sender.sendMessage(Component.text(confirm ? "SQLite から MariaDB へコピーしています…"
                : "SQLite から MariaDB へ移せるか確認しています（まだ何も変えません）…", NamedTextColor.GRAY));
        runDb(sender, () -> {
            try (EconomyStore source = new EconomyStore(file, initial)) {
                return store.copyFrom(source, confirm, label);
            }
        }, r -> {
            String counts = "口座 " + r.sourceAccounts() + " 件・台帳 " + r.sourceLedgerRows() + " 行";
            switch (r.status()) {
                case READY -> {
                    sender.sendMessage(Component.text("移行できます: " + counts + " を " + store.describe()
                            + " にコピーします。", NamedTextColor.GREEN));
                    sender.sendMessage(Component.text("実行するには /eco migrate sqlite confirm", NamedTextColor.YELLOW));
                }
                case COPIED -> {
                    sender.sendMessage(Component.text("コピーしました: " + counts + "。", NamedTextColor.GREEN));
                    sender.sendMessage(Component.text("元の " + file.getName() + " はそのまま残してあります。",
                            NamedTextColor.GRAY));
                }
                case ALREADY_COPIED -> sender.sendMessage(Component.text("このデータベースには移行済みです（"
                        + r.previousCopy() + "）。何も変えていません。", NamedTextColor.YELLOW));
                case TARGET_NOT_EMPTY -> sender.sendMessage(Component.text("移行先にすでに口座 " + r.targetAccounts()
                        + " 件・台帳 " + r.targetLedgerRows() + " 行があるため、移行しませんでした。"
                        + "プレイヤーが入る前（ホワイトリスト中など）に実行してください。", ERROR));
            }
        });
        return true;
    }
}
