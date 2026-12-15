package jp.poteto.economy;

import java.util.UUID;

/**
 * Public API for other plugins (shops, jobs, land, ...).
 * Amounts are integer minor units; use {@link #money()} to parse/format.
 * Obtain via Bukkit's ServicesManager: getRegistration(EconomyApi.class).
 */
public interface EconomyApi {
    Money money();

    /** Balance in minor units, or -1 if the player has no account. */
    long balance(UUID uuid);

    boolean has(UUID uuid, long amount);

    /** Deposits (creates the account if needed). Returns the new balance, or -1 on failure. */
    long deposit(UUID uuid, String name, long amount, String reason);

    /** Withdraws if funds allow. Returns the new balance, or -1 if insufficient / no account. */
    long withdraw(UUID uuid, long amount, String reason);

    boolean transfer(UUID from, UUID to, long amount, String reason);
}
