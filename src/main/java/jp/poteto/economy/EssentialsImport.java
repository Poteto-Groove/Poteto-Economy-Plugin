package jp.poteto.economy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.UUID;

/**
 * Reads balances from EssentialsX userdata files ({@code plugins/Essentials/userdata/<uuid>.yml}).
 * Pure logic: the plugin loads each YAML file and passes its top-level values here.
 */
public final class EssentialsImport {
    private EssentialsImport() {}

    public record Entry(UUID uuid, String name, BigDecimal money) {}

    public enum Skip {
        /** The file name is not {@code <uuid>.yml}. */
        NOT_A_PLAYER_FILE,
        /** An NPC account that another plugin created in Essentials, not a player. */
        NPC,
        /** The file has no {@code money} value. */
        NO_MONEY,
        /** The {@code money} value is not a number. */
        BAD_MONEY
    }

    /** Exactly one of {@code entry} and {@code skip} is set. */
    public record Parsed(Entry entry, Skip skip) {}

    /** How a balance converts to this plugin's minor units. */
    public record Amount(long minor, boolean roundedDown, boolean wasNegative, boolean tooLarge) {}

    public static Parsed parse(String fileName, Map<String, Object> values) {
        if (!fileName.endsWith(".yml")) return new Parsed(null, Skip.NOT_A_PLAYER_FILE);
        UUID uuid;
        try {
            uuid = UUID.fromString(fileName.substring(0, fileName.length() - ".yml".length()));
        } catch (IllegalArgumentException e) {
            return new Parsed(null, Skip.NOT_A_PLAYER_FILE);
        }
        if (Boolean.TRUE.equals(values.get("npc")) || "true".equalsIgnoreCase(String.valueOf(values.get("npc")))) {
            return new Parsed(null, Skip.NPC);
        }
        Object money = values.get("money");
        if (money == null) return new Parsed(null, Skip.NO_MONEY);
        BigDecimal amount;
        try {
            amount = new BigDecimal(money.toString().trim());
        } catch (NumberFormatException e) {
            return new Parsed(null, Skip.BAD_MONEY);
        }
        Object name = values.get("last-account-name");
        if (name == null) name = values.get("lastAccountName");
        return new Parsed(new Entry(uuid, name == null ? null : name.toString(), amount), null);
    }

    /**
     * Converts an Essentials balance to minor units. Negative balances become 0, digits beyond
     * this plugin's decimals are cut (never rounded up, so no money is created), and amounts too
     * large for a long are reported as {@code tooLarge} with minor 0.
     */
    public static Amount toMinor(BigDecimal money, int decimals) {
        if (money.signum() < 0) return new Amount(0, false, true, false);
        BigDecimal shifted = money.movePointRight(decimals);
        BigDecimal floored = shifted.setScale(0, RoundingMode.DOWN);
        try {
            return new Amount(floored.longValueExact(), floored.compareTo(shifted) != 0, false, false);
        } catch (ArithmeticException e) {
            return new Amount(0, false, false, true);
        }
    }
}
