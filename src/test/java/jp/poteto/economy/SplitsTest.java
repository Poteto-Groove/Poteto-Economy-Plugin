package jp.poteto.economy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SplitsTest {
    private final UUID a = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID b = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private final UUID c = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    private static Map<UUID, Long> weights(Object... pairs) {
        Map<UUID, Long> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((UUID) pairs[i], ((Number) pairs[i + 1]).longValue());
        return m;
    }

    private static long sum(Map<UUID, Long> m) {
        return m.values().stream().mapToLong(Long::longValue).sum();
    }

    @Test
    void exactSplit() {
        Map<UUID, Long> out = Splits.byWeights(1000, weights(a, 30, b, 70));
        assertEquals(300, out.get(a));
        assertEquals(700, out.get(b));
    }

    @Test
    void remainderGoesToLargestFractionAndTotalIsKept() {
        // 100 / 3 = 33.33 each; one leftover unit goes to the first in order on a tie.
        Map<UUID, Long> out = Splits.byWeights(100, weights(a, 1, b, 1, c, 1));
        assertEquals(34, out.get(a));
        assertEquals(33, out.get(b));
        assertEquals(33, out.get(c));
        assertEquals(100, sum(out));

        // 10 split 1:2 -> 3.33 and 6.67: the larger fraction (b) gets the leftover unit.
        Map<UUID, Long> out2 = Splits.byWeights(10, weights(a, 1, b, 2));
        assertEquals(3, out2.get(a));
        assertEquals(7, out2.get(b));
    }

    @Test
    void zeroWeightGetsNothingAndHugeNumbersDoNotOverflow() {
        Map<UUID, Long> out = Splits.byWeights(Long.MAX_VALUE, weights(a, Long.MAX_VALUE, b, 0, c, Long.MAX_VALUE));
        assertEquals(0, out.get(b));
        assertEquals(Long.MAX_VALUE, out.get(a) + out.get(c));
        assertEquals(0, Splits.byWeights(0, weights(a, 1)).get(a));
    }

    @Test
    void rejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> Splits.byWeights(-1, weights(a, 1)));
        assertThrows(IllegalArgumentException.class, () -> Splits.byWeights(10, weights()));
        assertThrows(IllegalArgumentException.class, () -> Splits.byWeights(10, weights(a, -1, b, 2)));
        assertThrows(IllegalArgumentException.class, () -> Splits.byWeights(10, weights(a, 0, b, 0)));
    }
}
