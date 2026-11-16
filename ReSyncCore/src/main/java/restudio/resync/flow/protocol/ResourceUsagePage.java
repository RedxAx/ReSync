package restudio.resync.flow.protocol;

import restudio.resync.flow.identity.ServerResourceLocator;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public record ResourceUsagePage(ServerResourceLocator resource, String stamp, List<Entry> usages, String cursor, int total) {
    public ResourceUsagePage {
        Objects.requireNonNull(resource, "Resource is required");
        Objects.requireNonNull(stamp, "Usage stamp is required");
        usages = List.copyOf(usages);
        cursor = cursor == null ? "" : cursor;
        if (stamp.isBlank() || usages.size() > 200 || total < usages.size()) throw new IllegalArgumentException("Invalid resource usages");
    }

    public record Entry(ServerResourceLocator source, String path, long revision, UUID mutationId) {
        public Entry {
            Objects.requireNonNull(source, "Usage source is required");
            Objects.requireNonNull(path, "Usage path is required");
            Objects.requireNonNull(mutationId, "Usage mutation is required");
            if (revision < 0L) throw new IllegalArgumentException("Invalid usage revision");
        }

        public Map<String, Object> value() {
            return Map.of("source", source.canonicalText(), "path", path, "revision", Long.toString(revision), "mutationId", mutationId.toString());
        }
    }

    public Map<String, Object> values() {
        return Map.of("resource", resource.canonicalText(), "indexStamp", stamp, "usages", usages.stream().map(Entry::value).toList(),
            "cursor", cursor, "total", total);
    }

    public static ResourceUsagePage decode(Map<String, Object> values) {
        if (!(values.get("usages") instanceof List<?> entries) || entries.size() > 200) throw new IllegalArgumentException("Invalid usage page");
        List<Entry> usages = entries.stream().map(value -> {
            if (!(value instanceof Map<?, ?> entry)) throw new IllegalArgumentException("Invalid usage entry");
            return new Entry(ServerResourceLocator.parseCanonicalText((String) entry.get("source")), (String) entry.get("path"),
                Long.parseLong((String) entry.get("revision")), UUID.fromString((String) entry.get("mutationId")));
        }).toList();
        return new ResourceUsagePage(ServerResourceLocator.parseCanonicalText((String) values.get("resource")),
            (String) values.get("indexStamp"), usages, (String) values.get("cursor"), new BigDecimal(values.get("total").toString()).intValueExact());
    }
}
