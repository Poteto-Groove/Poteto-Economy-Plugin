package jp.poteto.economy;

/** What an account belongs to. */
public enum AccountKind {
    /** A Minecraft player, keyed by the player's UUID. */
    PLAYER,
    /** Owned by the server itself, e.g. a fund pool or a tax account. */
    SYSTEM,
    /** Owned by a player or group for a business, e.g. a shop wallet or a Vault "bank". */
    BUSINESS
}
