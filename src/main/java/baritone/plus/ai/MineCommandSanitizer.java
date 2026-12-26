package baritone.plus.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure helper that normalizes Baritone #mine commands (cobblestone, logs, deepslate ore variants).
 */
final class MineCommandSanitizer {

    private static final Map<String, String> DEEPSLATE_ORES = Map.of(
            "iron_ore", "deepslate_iron_ore",
            "coal_ore", "deepslate_coal_ore",
            "diamond_ore", "deepslate_diamond_ore",
            "gold_ore", "deepslate_gold_ore",
            "redstone_ore", "deepslate_redstone_ore",
            "lapis_ore", "deepslate_lapis_ore"
    );

    private static final String ALL_LOGS =
            "oak_log birch_log spruce_log jungle_log acacia_log dark_oak_log mangrove_log cherry_log";

    private MineCommandSanitizer() {}

    static String expandMineCommand(String rawClean) {
        String clean = rawClean == null ? "" : rawClean.trim();
        if (clean.startsWith("#")) clean = clean.substring(1).trim();
        String[] tokens = clean.split("\\s+");
        if (tokens.length == 0 || !tokens[0].equalsIgnoreCase("mine")) {
            return clean;
        }
        return expandMineCommand(clean, tokens);
    }

    static String expandMineCommand(String clean, String[] tokens) {
        StringBuilder sb = new StringBuilder("mine");
        List<String> extras = new ArrayList<>();
        String lowerClean = clean.toLowerCase(Locale.ROOT);
        for (int i = 1; i < tokens.length; i++) {
            String t = tokens[i];
            String lower = t.toLowerCase(Locale.ROOT);
            if ("cobblestone".equals(lower)) {
                sb.append(" stone deepslate");
            } else if ("log".equals(lower) || "logs".equals(lower)) {
                sb.append(" ").append(ALL_LOGS);
            } else {
                sb.append(" ").append(t);
                String deepslate = DEEPSLATE_ORES.get(lower);
                if (deepslate != null && !lowerClean.contains(deepslate)) {
                    extras.add(deepslate);
                }
            }
        }
        for (String extra : extras) {
            sb.append(" ").append(extra);
        }
        return sb.toString();
    }
}
