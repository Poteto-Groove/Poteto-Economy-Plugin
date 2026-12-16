package jp.poteto.economy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EssentialsImportTest {
    private static final String FILE = "0f8fad5b-d9cb-469f-a165-70867728950e.yml";

    @Test
    void readsPlayerFile() {
        EssentialsImport.Parsed p = EssentialsImport.parse(FILE,
                Map.of("money", "1234.56", "last-account-name", "Alice"));
        assertNull(p.skip());
        assertEquals(UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"), p.entry().uuid());
        assertEquals("Alice", p.entry().name());
        assertEquals(new BigDecimal("1234.56"), p.entry().money());

        // Older files use lastAccountName; YAML may hand over a number instead of a string.
        EssentialsImport.Parsed old = EssentialsImport.parse(FILE, Map.of("money", 5.0E7, "lastAccountName", "Bob"));
        assertEquals("Bob", old.entry().name());
        assertEquals(0, new BigDecimal("50000000").compareTo(old.entry().money()));
    }

    @Test
    void skipsWhatIsNotAPlayerBalance() {
        assertEquals(EssentialsImport.Skip.NOT_A_PLAYER_FILE, EssentialsImport.parse("notes.yml", Map.of()).skip());
        assertEquals(EssentialsImport.Skip.NOT_A_PLAYER_FILE, EssentialsImport.parse("x.txt", Map.of()).skip());
        assertEquals(EssentialsImport.Skip.NPC, EssentialsImport.parse(FILE, Map.of("npc", true, "money", "1")).skip());
        assertEquals(EssentialsImport.Skip.NO_MONEY, EssentialsImport.parse(FILE, Map.of("npc", false)).skip());
        assertEquals(EssentialsImport.Skip.BAD_MONEY, EssentialsImport.parse(FILE, Map.of("money", "lots")).skip());
    }

    @Test
    void convertsWithoutCreatingMoney() {
        EssentialsImport.Amount exact = EssentialsImport.toMinor(new BigDecimal("12.34"), 2);
        assertEquals(1234, exact.minor());
        assertFalse(exact.roundedDown());

        EssentialsImport.Amount cut = EssentialsImport.toMinor(new BigDecimal("12.349"), 2);
        assertEquals(1234, cut.minor());
        assertTrue(cut.roundedDown());

        EssentialsImport.Amount negative = EssentialsImport.toMinor(new BigDecimal("-5"), 2);
        assertEquals(0, negative.minor());
        assertTrue(negative.wasNegative());

        EssentialsImport.Amount huge = EssentialsImport.toMinor(new BigDecimal("1e30"), 2);
        assertTrue(huge.tooLarge());
        assertEquals(0, huge.minor());
    }
}
