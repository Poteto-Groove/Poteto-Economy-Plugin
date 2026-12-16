package jp.poteto.economy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/** Tab completion for the plugin's commands. Pure logic, so it can be tested without a server. */
public final class Completions {
    static final List<String> ECO_ACTIONS = List.of("give", "take", "set", "reset", "import");

    private Completions() {}

    /**
     * @param command       command name as in plugin.yml (aliases already resolved)
     * @param args          arguments typed so far; the last one is the one being completed
     * @param onlinePlayers names of players the sender can see
     * @param selfName      the sender's name, or null for the console
     * @param hasPermission permission check for the sender
     */
    public static List<String> complete(String command, String[] args, Collection<String> onlinePlayers,
                                        String selfName, Predicate<String> hasPermission) {
        if (args.length == 0) return List.of();
        String current = args[args.length - 1];
        return switch (command.toLowerCase(Locale.ROOT)) {
            case "balance" -> args.length == 1 && hasPermission.test("potetoeconomy.balance.others")
                    ? matching(onlinePlayers, current, null) : List.of();
            case "pay" -> args.length == 1 ? matching(onlinePlayers, current, selfName) : List.of();
            case "history" -> args.length == 1 ? matching(List.of("10", "20", "50"), current, null) : List.of();
            case "eco" -> {
                if (!hasPermission.test("potetoeconomy.admin")) yield List.of();
                if (args.length == 1) yield matching(ECO_ACTIONS, current, null);
                boolean importing = args[0].equalsIgnoreCase("import");
                if (args.length == 2) {
                    yield importing ? matching(List.of("essentials"), current, null)
                            : ECO_ACTIONS.contains(args[0].toLowerCase(Locale.ROOT))
                            ? matching(onlinePlayers, current, null) : List.of();
                }
                if (args.length == 3 && importing && args[1].equalsIgnoreCase("essentials")) {
                    yield matching(List.of("confirm"), current, null);
                }
                yield List.of();
            }
            default -> List.of();
        };
    }

    private static List<String> matching(Collection<String> options, String prefix, String exclude) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String option : options) {
            if (exclude != null && option.equalsIgnoreCase(exclude)) continue;
            if (option.toLowerCase(Locale.ROOT).startsWith(lower)) out.add(option);
        }
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }
}
