package jp.poteto.economy;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Public API for other plugins (shops, jobs, land, ...).
 * Amounts are integer minor units; use {@link #money()} to parse/format.
 * Obtain via Bukkit's ServicesManager: getRegistration(EconomyApi.class).
 *
 * <p>Threading: every method is thread-safe and each money change is atomic (the balance check
 * and the update happen together, so two plugins withdrawing at once can never overdraw an
 * account). The plain methods block until the database answers, so prefer calling them from an
 * async task, or use the {@code ...Async} variants. Async futures complete on the economy's
 * database thread: switch back to the main thread (BukkitScheduler#runTask) before touching
 * the Bukkit world or players.
 *
 * <p>Accounts: besides players, plugins can open SYSTEM accounts (owned by the server, e.g. a
 * fund pool) and BUSINESS accounts (e.g. a shop's wallet) with {@link #openAccount}. They are
 * addressed by UUID like players, so {@link #balance}, {@link #deposit}, {@link #withdraw} and
 * {@link #transfer} work on them too. They start at 0 and are not shown in /baltop.
 *
 * <p>Every committed change fires {@code jp.poteto.economy.event.EconomyTransactionEvent} on the
 * main thread.
 */
public interface EconomyApi {
    Money money();

    /** Balance in minor units, or -1 if the player has no account (or on error). */
    long balance(UUID uuid);

    /** True if the account exists and holds at least {@code amount}. Only a hint: always check
     *  the result of {@link #withdraw} instead of calling has() first. */
    boolean has(UUID uuid, long amount);

    /** Deposits (creates the account if needed; {@code name} is required only for a new
     *  account). Returns the new balance, or -1 on failure (amount &lt;= 0, overflow, DB error). */
    long deposit(UUID uuid, String name, long amount, String reason);

    /** Withdraws exactly {@code amount} if funds allow, atomically. Returns the new balance, or
     *  -1 if insufficient / no account / amount &lt;= 0 / DB error. Nothing is taken on -1. */
    long withdraw(UUID uuid, long amount, String reason);

    /** Atomic transfer. False if insufficient, no account, same account, amount &lt;= 0,
     *  overflow or DB error; nothing is moved on false. */
    boolean transfer(UUID from, UUID to, long amount, String reason);

    /**
     * Returns the UUID of the non-player account with this key, creating it (balance 0) if it
     * does not exist. An existing account keeps its name, kind and owner.
     *
     * @param key   unique id you choose, e.g. "fund_pool" or "myplugin:shop:42"; prefix keys with
     *              your plugin's name to avoid clashes; 1 to 100 characters
     * @param kind  {@link AccountKind#SYSTEM} or {@link AccountKind#BUSINESS}
     * @param name  name to show for the account
     * @param owner owning player, or null
     * @return the account UUID, or null on a database error
     * @throws IllegalArgumentException for a bad key, kind or name
     */
    UUID openAccount(String key, AccountKind kind, String name, UUID owner);

    /** The UUID of the non-player account with this key, if it exists. */
    Optional<UUID> findAccount(String key);

    /** Removes an empty non-player account (its ledger stays). False if it holds money, is a
     *  player account, does not exist, or on error. */
    boolean closeAccount(UUID account, String reason);

    /**
     * Pays several accounts from one, all or nothing: either every payout happens or none does.
     * Amounts are minor units; zero amounts are skipped, negative ones fail.
     *
     * @param type short label for listeners and the event, e.g. "SALES_SPLIT"
     */
    boolean transferMany(UUID from, Map<UUID, Long> payouts, String type, String reason);

    /**
     * Splits {@code total} by weights so that the parts add up to exactly {@code total}; see
     * {@link Splits#byWeights}. Pure calculation: moves no money. Combine with
     * {@link #transferMany} to pay out, e.g. {@code transferMany(pool, split(1000, Map.of(a, 30L,
     * b, 70L)), "SPLIT", "...")}. Use a LinkedHashMap for a stable order.
     */
    default Map<UUID, Long> split(long total, Map<UUID, Long> weights) {
        return Splits.byWeights(total, weights);
    }

    /** Async {@link #balance}. */
    CompletableFuture<Long> balanceAsync(UUID uuid);

    /** Async {@link #deposit}. */
    CompletableFuture<Long> depositAsync(UUID uuid, String name, long amount, String reason);

    /** Async {@link #withdraw}. */
    CompletableFuture<Long> withdrawAsync(UUID uuid, long amount, String reason);

    /** Async {@link #transfer}. */
    CompletableFuture<Boolean> transferAsync(UUID from, UUID to, long amount, String reason);

    /** Async {@link #transferMany}. */
    CompletableFuture<Boolean> transferManyAsync(UUID from, Map<UUID, Long> payouts, String type, String reason);
}
