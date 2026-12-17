package jp.poteto.economy.event;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EconomyTransactionEventTest {
    @Test
    void carriesTheTransaction() {
        UUID tx = UUID.randomUUID();
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        List<BalanceChange> changes = new ArrayList<>(List.of(
                new BalanceChange(from, -100, 900, "PAY_OUT", to),
                new BalanceChange(to, 100, 1100, "PAY_IN", from)));
        EconomyTransactionEvent event = new EconomyTransactionEvent(tx, 42L, "PAY", "lunch", changes);
        changes.clear(); // the event keeps its own copy

        assertEquals(tx, event.getTransactionId());
        assertEquals(42L, event.getTimestamp());
        assertEquals("PAY", event.getType());
        assertEquals("lunch", event.getReason());
        assertEquals(2, event.getChanges().size());
        assertTrue(event.involves(from));
        assertTrue(event.involves(to));
        assertFalse(event.involves(UUID.randomUUID()));
        assertThrows(UnsupportedOperationException.class, () -> event.getChanges().clear());
        assertSame(EconomyTransactionEvent.getHandlerList(), event.getHandlers());
    }
}
