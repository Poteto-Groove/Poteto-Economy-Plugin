package jp.poteto.economy;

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

    /** Async {@link #balance}. */
    CompletableFuture<Long> balanceAsync(UUID uuid);

    /** Async {@link #deposit}. */
    CompletableFuture<Long> depositAsync(UUID uuid, String name, long amount, String reason);

    /** Async {@link #withdraw}. */
    CompletableFuture<Long> withdrawAsync(UUID uuid, long amount, String reason);

    /** Async {@link #transfer}. */
    CompletableFuture<Boolean> transferAsync(UUID from, UUID to, long amount, String reason);
}
