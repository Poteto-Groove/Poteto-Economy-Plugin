package jp.poteto.economy;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Splits an amount of minor units between accounts by weight, without losing or creating
 * money: the parts always add up to the total exactly.
 *
 * <p>Each account first gets {@code floor(total * weight / sumOfWeights)}. The units left over
 * from rounding (fewer than the number of accounts) go one each to the accounts with the
 * largest remainders; ties go to the account listed first. The result is deterministic.
 */
public final class Splits {
    private Splits() {}

    /**
     * @param total   amount to split, zero or more
     * @param weights account to weight, in priority order for ties; weights must be zero or more
     *                and at least one must be positive
     * @return account to amount, in the same order; accounts whose share is 0 are kept with 0
     */
    public static Map<UUID, Long> byWeights(long total, Map<UUID, Long> weights) {
        if (total < 0) throw new IllegalArgumentException("total must be zero or more");
        if (weights.isEmpty()) throw new IllegalArgumentException("no accounts to split between");
        BigInteger sum = BigInteger.ZERO;
        for (Map.Entry<UUID, Long> e : weights.entrySet()) {
            if (e.getKey() == null) throw new IllegalArgumentException("account must not be null");
            if (e.getValue() == null || e.getValue() < 0) {
                throw new IllegalArgumentException("weights must be zero or more");
            }
            sum = sum.add(BigInteger.valueOf(e.getValue()));
        }
        if (sum.signum() == 0) throw new IllegalArgumentException("at least one weight must be positive");

        record Part(int index, UUID account, long floor, BigInteger remainder) {}
        List<Part> parts = new ArrayList<>();
        BigInteger bigTotal = BigInteger.valueOf(total);
        long assigned = 0;
        int index = 0;
        for (Map.Entry<UUID, Long> e : weights.entrySet()) {
            BigInteger[] qr = bigTotal.multiply(BigInteger.valueOf(e.getValue())).divideAndRemainder(sum);
            long floor = qr[0].longValueExact();
            parts.add(new Part(index++, e.getKey(), floor, qr[1]));
            assigned += floor;
        }
        long leftover = total - assigned;
        List<Part> byRemainder = new ArrayList<>(parts);
        byRemainder.sort(Comparator.comparing(Part::remainder).reversed().thenComparingInt(Part::index));
        long[] extra = new long[parts.size()];
        for (int i = 0; i < leftover; i++) {
            extra[byRemainder.get(i).index()]++;
        }
        Map<UUID, Long> out = new LinkedHashMap<>();
        for (Part p : parts) out.put(p.account(), p.floor() + extra[p.index()]);
        return out;
    }
}
