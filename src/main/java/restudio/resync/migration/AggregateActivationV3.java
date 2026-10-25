package restudio.resync.migration;

import restudio.resync.Log;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.server.SqliteProtocolResourceMutationAuthority;
import restudio.resync.storage.AssetTransactionCoordinator.EvidenceLimitException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AggregateActivationV3 implements ReSyncDataFix {
    public static final String ID = "aggregate-activation-v3";
    public static final String REPORT_FILE = ID + ".json";
    public static final int MAX_ITEMS = 16384;
    public static final long MAX_BYTES = 128L * 1024L * 1024L;
    public static final int MAX_REPORT_BYTES = 16 * 1024 * 1024;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public int sourceVersion() {
        return 2;
    }

    @Override
    public void apply(Context context) throws IOException {
        requireContext(context);
        Report report;
        try {
            report = SqliteProtocolResourceMutationAuthority.fixAggregateActivation(context);
        } catch (EvidenceLimitException limit) {
            Log.warn("Global activation history exceeds the staged recovery proof limit. The resource owner will reconcile verified inactive activation metadata during startup. " + limit.getMessage());
            return;
        }
        Path file = context.root().resolve(ReSyncDataFixer.VERSION_DIRECTORY).resolve(REPORT_FILE);
        MigrationPaths.requireNoSymlinkTraversal(context.root(), file);
        byte[] bytes = CanonicalJson.canonicalBytes(report.value());
        if (bytes.length > MAX_REPORT_BYTES) {
            throw new IOException("Aggregate activation report exceeds its recovery bound");
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            Report previous = readReport(file);
            if (previous.items().size() != report.items().size()) {
                throw new IOException("Aggregate activation report differs from staged evidence");
            }
            for (int index = 0; index < report.items().size(); index++) {
                Item before = previous.items().get(index);
                Item after = report.items().get(index);
                boolean repeated = before.outcome().equals("corrected") && after.outcome().equals("unchanged")
                    || before.outcome().equals("receipt_corrected") && after.outcome().equals("superseded");
                if (!before.equals(after) && !(repeated && before.withOutcome(after.outcome()).equals(after))) {
                    throw new IOException("Aggregate activation report differs from staged evidence");
                }
            }
            return;
        }
        AtomicFiles.writeNew(file, bytes);
        readReport(file);
    }

    public static void requireContext(Context context) throws IOException {
        Path root = MigrationPaths.requireDirectory(context.root(), "aggregate activation stage");
        int installed = ReSyncDataFixer.installedVersion(root).orElse(-1);
        if (context.sourceVersion() != 2 || context.targetVersion() != 3 || installed != 1 && installed != 2) {
            throw new IOException("Aggregate activation correction requires its staged version 2 to 3 data fix");
        }
    }

    public static Report readReport(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_REPORT_BYTES) {
            throw new IOException("Aggregate activation report is missing or exceeds its recovery bound");
        }
        try {
            byte[] bytes;
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_REPORT_BYTES + 1);
            }
            if (bytes.length > MAX_REPORT_BYTES || !(CanonicalJson.parse(bytes) instanceof Map<?, ?> value)
                || !value.keySet().equals(Set.of("format", "sourceVersion", "targetVersion", "items", "counts", "hash"))
                || !ID.equals(value.get("format")) || number(value.get("sourceVersion")) != 2
                || number(value.get("targetVersion")) != 3 || !(value.get("items") instanceof List<?> items)
                || items.size() > MAX_ITEMS) {
                throw new IllegalArgumentException("Invalid aggregate activation report");
            }
            List<Item> decoded = new ArrayList<>();
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> entry) || !entry.keySet().equals(Set.of("resource", "mutationId",
                    "revision", "payloadHash", "assetHash", "corePayloadHash", "outcome"))) {
                    throw new IllegalArgumentException("Invalid aggregate activation report item");
                }
                decoded.add(new Item((String) entry.get("resource"), UUID.fromString((String) entry.get("mutationId")),
                    number(entry.get("revision")), (String) entry.get("payloadHash"), (String) entry.get("assetHash"),
                    (String) entry.get("corePayloadHash"), (String) entry.get("outcome")));
            }
            Report report = new Report(decoded);
            if (!CanonicalJson.canonicalize(value).equals(CanonicalJson.canonicalize(report.value()))) {
                throw new IllegalArgumentException("Aggregate activation report evidence or hash differs");
            }
            return report;
        } catch (RuntimeException failure) {
            throw new IOException("Aggregate activation report is invalid", failure);
        }
    }

    private static long number(Object value) {
        return new BigDecimal(value.toString()).longValueExact();
    }

    public record Item(String resource, UUID mutationId, long revision, String payloadHash, String assetHash,
                       String corePayloadHash, String outcome) {
        public Item {
            ServerResourceLocator.parseCanonicalText(resource);
            if (resource.length() > 4096 || mutationId == null || revision < 1L
                || !Set.of("corrected", "receipt_corrected", "unchanged", "superseded").contains(outcome)) {
                throw new IllegalArgumentException("Invalid aggregate activation evidence");
            }
            new ContentHash(payloadHash);
            new ContentHash(assetHash);
            new ContentHash(corePayloadHash);
        }

        private Item withOutcome(String value) {
            return new Item(resource, mutationId, revision, payloadHash, assetHash, corePayloadHash, value);
        }

        private Map<String, Object> value() {
            return Map.of("resource", resource, "mutationId", mutationId.toString(), "revision", revision,
                "payloadHash", payloadHash, "assetHash", assetHash, "corePayloadHash", corePayloadHash, "outcome", outcome);
        }
    }

    public record Report(List<Item> items) {
        public Report {
            items = List.copyOf(items);
            if (items.size() > MAX_ITEMS || items.stream().map(Item::mutationId).distinct().count() != items.size()) {
                throw new IllegalArgumentException("Aggregate activation report inventory is invalid");
            }
            long maximumBytes = 1024L;
            for (Item item : items) {
                maximumBytes += 512L + 6L * item.resource().length();
                if (maximumBytes > MAX_REPORT_BYTES) {
                    throw new IllegalArgumentException("Aggregate activation report exceeds its recovery byte bound");
                }
            }
            items = items.stream().sorted(Comparator.comparing(Item::resource).thenComparingLong(Item::revision)
                .thenComparing(item -> item.mutationId().toString())).toList();
        }

        private Map<String, Object> value() {
            long corrected = items.stream().filter(item -> Set.of("corrected", "receipt_corrected").contains(item.outcome())).count();
            long superseded = items.stream().filter(item -> Set.of("superseded", "receipt_corrected").contains(item.outcome())).count();
            Map<String, Object> body = Map.of("format", ID, "sourceVersion", 2, "targetVersion", 3,
                "items", items.stream().map(Item::value).toList(), "counts", Map.of("normalized", corrected,
                    "unchanged", items.size() - corrected, "superseded", superseded, "moved", 0, "quarantined", 0, "rejected", 0));
            Map<String, Object> value = new LinkedHashMap<>(body);
            value.put("hash", CanonicalJson.sha256(ID, body));
            return Map.copyOf(value);
        }
    }
}
