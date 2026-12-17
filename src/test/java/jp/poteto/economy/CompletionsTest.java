package jp.poteto.economy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CompletionsTest {
    private final List<String> online = List.of("bob", "Alice", "alex");
    private final Predicate<String> none = p -> false;
    private final Predicate<String> admin = Set.of("potetoeconomy.admin", "potetoeconomy.balance.others")::contains;

    private List<String> complete(String command, Predicate<String> perms, String... args) {
        return Completions.complete(command, args, online, "alex", perms);
    }

    @Test
    void payOffersOtherPlayersByPrefix() {
        assertEquals(List.of("Alice"), complete("pay", none, "a"));
        assertEquals(List.of("Alice", "bob"), complete("pay", none, ""));
        assertEquals(List.of(), complete("pay", none, "bob", ""));
    }

    @Test
    void balanceNamesNeedPermission() {
        assertEquals(List.of(), complete("balance", none, "a"));
        assertEquals(List.of("alex", "Alice"), complete("balance", admin, "A"));
    }

    @Test
    void historyOffersPageSizes() {
        assertEquals(List.of("10", "20", "50"), complete("history", none, ""));
        assertEquals(List.of("20"), complete("history", none, "2"));
    }

    @Test
    void ecoIsAdminOnly() {
        assertEquals(List.of(), complete("eco", none, ""));
        assertEquals(List.of("give"), complete("eco", admin, "g"));
        assertEquals(List.of("bob"), complete("eco", admin, "take", "b"));
        assertEquals(List.of(), complete("eco", admin, "nope", ""));
        assertEquals(List.of(), complete("eco", admin, "give", "bob", ""));
        assertEquals(List.of("essentials"), complete("eco", admin, "import", ""));
        assertEquals(List.of("confirm"), complete("eco", admin, "IMPORT", "essentials", "c"));
        assertEquals(List.of("migrate"), complete("eco", admin, "m"));
        assertEquals(List.of("sqlite"), complete("eco", admin, "migrate", ""));
        assertEquals(List.of("confirm"), complete("eco", admin, "migrate", "sqlite", ""));
        assertEquals(List.of(), complete("eco", admin, "migrate", "essentials", ""));
    }
}
