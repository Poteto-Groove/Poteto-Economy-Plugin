package jp.poteto.economy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.Locale;

/** Amounts are stored as integer minor units (e.g. cents) to avoid floating point errors. */
public final class Money {
    private final int decimals;
    private final String symbol;

    public Money(int decimals, String symbol) {
        this.decimals = Math.max(0, Math.min(4, decimals));
        this.symbol = symbol;
    }

    public long scale() {
        long s = 1;
        for (int i = 0; i < decimals; i++) s *= 10;
        return s;
    }

    /** Parses a user input like "100", "100.5" into minor units. Returns null on invalid input. */
    public Long parse(String input) {
        try {
            BigDecimal value = new BigDecimal(input.trim());
            if (value.signum() < 0) return null;
            return value.movePointRight(decimals).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    public long fromMajor(double major) {
        return BigDecimal.valueOf(major).movePointRight(decimals)
                .setScale(0, RoundingMode.HALF_UP).longValue();
    }

    /**
     * Converts an amount given in major units as a double (as Vault does) to minor units,
     * rounding to the nearest minor unit. Returns null for NaN, infinity, a negative amount or
     * one too large for a long.
     */
    public Long toMinor(double major) {
        if (Double.isNaN(major) || Double.isInfinite(major) || major < 0) return null;
        try {
            return new BigDecimal(Double.toString(major)).movePointRight(decimals)
                    .setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    /** Minor units to major units as a double, for APIs that need one (e.g. Vault). */
    public double toMajor(long minor) {
        return BigDecimal.valueOf(minor).movePointLeft(decimals).doubleValue();
    }

    /** Minor units to major units as an exact BigDecimal. */
    public BigDecimal toMajorExact(long minor) {
        return BigDecimal.valueOf(minor).movePointLeft(decimals);
    }

    public int decimals() {
        return decimals;
    }

    public String format(long minor) {
        BigDecimal value = BigDecimal.valueOf(minor).movePointLeft(decimals);
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.JAPAN);
        nf.setMinimumFractionDigits(decimals);
        nf.setMaximumFractionDigits(decimals);
        return symbol + nf.format(value);
    }
}
