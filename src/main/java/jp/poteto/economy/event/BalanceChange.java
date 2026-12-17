package jp.poteto.economy.event;

import java.util.UUID;

/**
 * One account's change inside a transaction.
 *
 * @param account      the account (a player UUID, or a non-player account's UUID)
 * @param delta        change in minor units; negative when money left the account
 * @param balanceAfter balance after this change, in minor units
 * @param entryType    the ledger row type, e.g. PAY_OUT, PAY_IN, DEPOSIT, WITHDRAW, ADMIN_GIVE
 * @param counterparty the other account for PAY_OUT / PAY_IN, else null
 */
public record BalanceChange(UUID account, long delta, long balanceAfter, String entryType, UUID counterparty) {}
