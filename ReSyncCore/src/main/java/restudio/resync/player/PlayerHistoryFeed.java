package restudio.resync.player;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

public final class PlayerHistoryFeed {
    public static final int VERSION = 1;
    public static final int MAX_WATCHES = 16;
    private static final Pattern CATEGORY = Pattern.compile("[a-z][a-z0-9_.:-]{0,63}");

    public static Set<String> categories(Set<String> values) {
        if (values == null || values.isEmpty() || values.size() > 32) throw new IllegalArgumentException("Select History Categories");
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) throw new IllegalArgumentException("Invalid History Category");
            String category = value.strip().toLowerCase(Locale.ROOT);
            if (!category.equals("*") && !CATEGORY.matcher(category).matches()) throw new IllegalArgumentException("Invalid History Category");
            result.add(category);
        }
        return result.contains("*") ? Set.of("*") : Set.copyOf(result);
    }

    public static boolean includes(Set<String> categories, String category) {
        return categories.contains("*") || category != null && categories.contains(category.toLowerCase(Locale.ROOT));
    }

    public static String scope(UUID player) { return player == null ? "Global" : "Player"; }

    private PlayerHistoryFeed() {}
}
