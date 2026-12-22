package jp.poteto.economy.event;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.List;
import java.util.UUID;

/**
 * Fired on the main thread after money moved and the change was saved. It cannot be cancelled:
 * use it to react (log, update a scoreboard, give an advancement, ...), not to block a payment.
 *
 * <p>It is fired on the next server tick after the change, whichever thread made the change, so
 * the balances it reports may already be older than what the economy shows by the time a
 * listener runs. Amounts are in minor units; format them with
 * {@code EconomyApi#money()}.
 */
public final class EconomyTransactionEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID transactionId;
    private final long timestamp;
    private final String type;
    private final String reason;
    private final List<BalanceChange> changes;

    public EconomyTransactionEvent(UUID transactionId, long timestamp, String type, String reason,
                                   List<BalanceChange> changes) {
        this.transactionId = transactionId;
        this.timestamp = timestamp;
        this.type = type;
        this.reason = reason;
        this.changes = List.copyOf(changes);
    }

    /** Same id as the {@code tx_id} column of the ledger rows. */
    public UUID getTransactionId() { return transactionId; }

    /** Epoch milliseconds when the change was saved. */
    public long getTimestamp() { return timestamp; }

    /** What kind of operation this was, e.g. PAY, DEPOSIT, WITHDRAW, ADMIN_GIVE, OPEN. */
    public String getType() { return type; }

    /** The reason given by the command or plugin, or null. */
    public String getReason() { return reason; }

    /** Every account whose balance changed, in ledger order. */
    public List<BalanceChange> getChanges() { return changes; }

    /** True if {@code account} is one of the accounts that changed. */
    public boolean involves(UUID account) {
        for (BalanceChange c : changes) {
            if (c.account().equals(account)) return true;
        }
        return false;
    }

    @Override
    public HandlerList getHandlers() { return HANDLERS; }

    public static HandlerList getHandlerList() { return HANDLERS; }
}
