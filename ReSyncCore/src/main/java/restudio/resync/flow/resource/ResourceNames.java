package restudio.resync.flow.resource;

import restudio.resync.resource.ReSyncResourceKey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class ResourceNames {
    public record Entry(ReSyncResourceKey key, String name, String path) {
        public Entry {
            path = path == null ? "" : path.replace('\\', '/').strip();
            name = name == null ? "" : name.strip();
            if ((name.isEmpty() || name.equals(key.id()) || opaque(name)) && path.endsWith(".json")) {
                String file = path.substring(path.lastIndexOf('/') + 1);
                file = file.substring(0, file.length() - 5);
                if (!file.isBlank() && !file.equals(key.id())) name = file;
            }
            if (name.isEmpty() || opaque(name)) name = opaque(key.id()) ? "Unnamed Resource" : key.id();
        }

        public String address() {
            if (!path.isBlank() && !path.endsWith(".json")) return path + '/' + name;
            int slash = path.lastIndexOf('/');
            return slash < 0 ? name : path.substring(0, slash + 1) + name;
        }
    }

    private static final ResourceNames EMPTY = new ResourceNames("empty", List.of());
    private final Map<ReSyncResourceKey, Entry> entries;
    private final String stamp;
    private final Map<String, Map<String, List<ReSyncResourceKey>>> aliases;

    public ResourceNames(String stamp, Collection<Entry> values) {
        this.stamp = Objects.requireNonNull(stamp, "Resource name stamp is required");
        Map<ReSyncResourceKey, Entry> indexed = new LinkedHashMap<>();
        for (Entry entry : values) {
            if (indexed.putIfAbsent(entry.key(), entry) != null) {
                throw new IllegalArgumentException("Duplicate resource presentation: " + entry.key());
            }
        }
        entries = Map.copyOf(indexed);
        Map<String, Map<String, List<ReSyncResourceKey>>> byType = new HashMap<>();
        indexed.forEach((key, entry) -> {
            Map<String, List<ReSyncResourceKey>> names = byType.computeIfAbsent(key.type(), ignored -> new HashMap<>());
            for (String alias : List.of(entry.name(), entry.address())) {
                names.computeIfAbsent(fold(alias), ignored -> new ArrayList<>()).add(key);
            }
        });
        Map<String, Map<String, List<ReSyncResourceKey>>> frozen = new HashMap<>();
        byType.forEach((type, names) -> {
            Map<String, List<ReSyncResourceKey>> copy = new HashMap<>();
            names.forEach((name, keys) -> copy.put(name, keys.stream().distinct().toList()));
            frozen.put(type, Map.copyOf(copy));
        });
        aliases = Map.copyOf(frozen);
    }

    public String stamp() {
        return stamp;
    }

    public static ResourceNames empty() {
        return EMPTY;
    }

    public static ReSyncResourceKey key(String type, String id) {
        return new ReSyncResourceKey(type, id);
    }

    public boolean contains(ReSyncResourceKey key) {
        return entries.containsKey(key);
    }

    public Entry entry(ReSyncResourceKey key) {
        Entry entry = entries.get(key);
        return entry == null ? new Entry(key, "", "") : entry;
    }

    public String label(ReSyncResourceKey key) {
        Entry entry = entry(key);
        List<ReSyncResourceKey> matches = aliases.getOrDefault(key.type(), Map.of()).getOrDefault(fold(entry.name()), List.of());
        return matches.size() > 1 ? entry.address() : entry.name();
    }

    public String label(String type, String id) {
        return label(key(type, id));
    }

    public List<String> matches(String type, String value, Set<String> ids) {
        if (ids.contains(value)) return List.of(value);
        String resourceType = key(type, "resource").type();
        return aliases.getOrDefault(resourceType, Map.of()).getOrDefault(fold(value), List.of()).stream()
            .map(ReSyncResourceKey::id).filter(ids::contains).toList();
    }

    public List<String> labels(String type, Collection<String> ids) {
        return ids.stream().map(id -> label(type, id)).distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    public static boolean opaque(String value) {
        if (value == null) return false;
        int start = value.startsWith("r_") && value.length() == 34 ? 2 : 0;
        boolean uuid = value.length() == 36;
        if (start == 0 && !uuid && value.length() != 32) return false;
        for (int index = start; index < value.length(); index++) {
            char character = value.charAt(index);
            if (uuid && (index == 8 || index == 13 || index == 18 || index == 23)) {
                if (character != '-') return false;
            } else if (!(character >= '0' && character <= '9' || character >= 'a' && character <= 'f'
                || character >= 'A' && character <= 'F')) return false;
        }
        return true;
    }

    private static String fold(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }
}
