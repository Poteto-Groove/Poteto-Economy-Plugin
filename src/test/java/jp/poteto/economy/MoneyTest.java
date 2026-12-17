package jp.poteto.economy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MoneyTest {
    private final Money money = new Money(2, "¥");

    @Test
    void parsesIntoMinorUnits() {
        assertEquals(10_000L, money.parse("100"));
        assertEquals(10_050L, money.parse("100.5"));
        assertEquals(1L, money.parse(" 0.01 "));
    }

    @Test
    void rejectsBadInput() {
        assertNull(money.parse("-1"));
        assertNull(money.parse("0.001"));
        assertNull(money.parse("abc"));
        assertNull(money.parse("1e30"));
    }

    @Test
    void formats() {
        assertEquals("¥1,234.50", money.format(123_450));
        assertEquals("¥0.00", money.format(0));
    }

    @Test
    void convertsVaultDoubles() {
        assertEquals(1234L, money.toMinor(12.34));
        assertEquals(10L, money.toMinor(0.1)); // no binary floating-point drift
        assertEquals(1L, money.toMinor(0.005)); // nearest minor unit
        assertEquals(0L, money.toMinor(0.0));
        assertNull(money.toMinor(-0.01));
        assertNull(money.toMinor(Double.NaN));
        assertNull(money.toMinor(Double.POSITIVE_INFINITY));
        assertNull(money.toMinor(1e30));
        assertEquals(12.34, money.toMajor(1234));
    }
}
