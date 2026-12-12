package restudio.resync.flow.catalog;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.canonical.CanonicalLimits;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

public final class CatalogStartupIndex {
    public static final String DIRECTORY = "catalog-startup-index";
    static final String FILE_NAME = "snapshot.index";
    private static final String FORMAT = "catalog-startup-index-4";
    private static final String COMPACT_FORMAT = "catalog-startup-index-3";
    private static final String LEGACY_FORMAT = "catalog-startup-index-2";
    private static final int MAX_RECORD_BYTES = CanonicalLimits.catalog().canonicalBytes() + 1_024;
    private static final long MAX_RESIDENT_BYTES = 268_435_456L;
    private static final int MAX_RESIDENTS = 8;
    private static final Map<Key, Resident> MEMORY = new LinkedHashMap<>(8, 0.75f, true);
    private static long residentBytes;
    private static long epoch;

    private CatalogStartupIndex() {
    }

    public static CommittedSnapshot readCommitted(Path directory, CatalogBinding committedBinding) throws IOException {
        CatalogBinding binding = Objects.requireNonNull(committedBinding, "Committed catalog binding is required");
        Path root = MigrationPaths.requireDirectory(directory, "Committed catalog directory");
        Path file = root.resolve(FILE_NAME);
        MigrationPaths.requireNoSymlinkTraversal(root, file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Committed catalog snapshot is missing or exceeds its recovery bound");
        }
        byte[] bytes = readBytes(file);
        int first = -1;
        int second = -1;
        for (int index = 0; index < Math.min(bytes.length, 1_024); index++) {
            if (bytes[index] == '\n') {
                if (first < 0) {
                    first = index;
                } else {
                    second = index;
                    break;
                }
            }
        }
        if (first < 0 || second < 0 || bytes.length > MAX_RECORD_BYTES) {
            throw new IOException("Committed catalog snapshot header is invalid");
        }
        String fingerprint = new String(bytes, first + 1, second - first - 1, StandardCharsets.UTF_8);
        try {
            ContentHash.parseCanonicalText(fingerprint);
        } catch (RuntimeException exception) {
            throw new IOException("Committed catalog snapshot fingerprint is invalid", exception);
        }
        Record record = read(new Key(root, fingerprint), null, null, bytes, binding.generation());
        if (record == null || !binding.catalogChecksum().equals(record.snapshot().contentChecksum())
            || !binding.bindingManifestHash().equals(record.snapshot().bindingManifestHash())) {
            throw new IOException("Committed catalog snapshot differs from its activation record");
        }
        String canonical = CatalogCanonicalizer.rebaseSnapshotGeneration(record.snapshot().canonicalContent(), binding.generation());
        return new CommittedSnapshot(binding, canonical);
    }

    public static final class CommittedSnapshot {
        private final CatalogBinding binding;
        private final String canonicalContent;
        private final Map<String, Object> content;

        private CommittedSnapshot(CatalogBinding binding, String canonicalContent) {
            this.binding = binding;
            this.canonicalContent = canonicalContent;
            Object decoded = CanonicalJson.parseTree(canonicalContent, CanonicalLimits.catalog()).toJava();
            if (!(decoded instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException("Committed catalog content is not an object");
            }
            Map<String, Object> values = new LinkedHashMap<>();
            fields.forEach((key, value) -> values.put((String) key, value));
            this.content = Map.copyOf(values);
        }

        public CatalogBinding binding() {
            return binding;
        }

        public String canonicalContent() {
            return canonicalContent;
        }

        public Map<String, Object> content() {
            return content;
        }
    }

    public static String fingerprint(List<String> sourceIdentities, String bindingManifestHash, String contractVersion,
                                     int definitionCount) {
        if (definitionCount < 0) {
            throw new IllegalArgumentException("Catalog definition count must not be negative");
        }
        List<String> identities = new ArrayList<>(sourceIdentities == null ? List.of() : sourceIdentities);
        identities.sort(Comparator.naturalOrder());
        return CanonicalJson.sha256("catalog-startup-index.v2", Map.of(
            "sources", identities,
            "bindingManifestHash", Objects.requireNonNull(bindingManifestHash, "bindingManifestHash"),
            "contractVersion", Objects.requireNonNull(contractVersion, "contractVersion"),
            "definitionCount", definitionCount));
    }

    public static List<String> sourceIdentities(Collection<CatalogContribution> contributions) {
        List<String> identities = new ArrayList<>();
        for (CatalogContribution contribution : contributions == null ? List.<CatalogContribution>of() : contributions) {
            if (contribution != null) {
                identities.add(contribution.ownerId().canonicalText() + '\t' + contribution.startupContracts());
            }
        }
        return identities;
    }

    public static Optional<CatalogCanonicalizer.DerivedSnapshot> find(Path directory, String fingerprint, long generation) {
        return find(directory, fingerprint, generation, null, null);
    }

    static Optional<CatalogCanonicalizer.DerivedSnapshot> find(Path directory, String fingerprint, long generation,
                                                              Supplier<CatalogCanonicalizer.DerivedSnapshot> expected) {
        return find(directory, fingerprint, generation, expected, null);
    }

    static Optional<CatalogCanonicalizer.DerivedSnapshot> find(Path directory, String fingerprint, long generation,
                                                              Supplier<CatalogCanonicalizer.DerivedSnapshot> expected,
                                                              CatalogBinding committed) {
        if (generation < 1 || directory == null) {
            return Optional.empty();
        }
        Key key = new Key(directory.toAbsolutePath().normalize(), Objects.requireNonNull(fingerprint, "fingerprint"));
        Resident resident;
        long expectedEpoch;
        synchronized (MEMORY) {
            resident = MEMORY.get(key);
            expectedEpoch = epoch;
        }
        if (resident == null) {
            Record record = read(key, expected, committed, generation);
            if (record == null) {
                return Optional.empty();
            }
            resident = admit(key, record, expectedEpoch, expected != null);
            if (resident != null && expected != null && !record.current()) {
                write(key.directory(), record);
            }
        }
        if (resident == null) {
            return Optional.empty();
        }
        if (!resident.verify(expected)) {
            invalidate(key.directory());
            return Optional.empty();
        }
        CatalogCanonicalizer.DerivedSnapshot derived = resident.snapshot(generation);
        synchronized (MEMORY) {
            return epoch == expectedEpoch ? Optional.of(derived) : Optional.empty();
        }
    }

    public static void store(Path directory, String fingerprint, long generation, CatalogCanonicalizer.DerivedSnapshot derived) {
        store(directory, fingerprint, generation, derived, false);
    }

    static void store(Path directory, String fingerprint, long generation, CatalogCanonicalizer.DerivedSnapshot derived,
                      boolean verified) {
        if (generation < 1) {
            throw new IllegalArgumentException("Catalog generation must be positive");
        }
        if (directory == null) {
            return;
        }
        Key key = new Key(directory.toAbsolutePath().normalize(), Objects.requireNonNull(fingerprint, "fingerprint"));
        CatalogCanonicalizer.DerivedSnapshot snapshot = Objects.requireNonNull(derived, "derived");
        Record record = new Record(fingerprint, generation, snapshot, true);
        long expectedEpoch;
        synchronized (MEMORY) {
            expectedEpoch = epoch;
        }
        if (admit(key, record, expectedEpoch, verified) != null) {
            write(key.directory(), record);
        }
    }

    public static void invalidate(Path directory) {
        if (directory == null) {
            return;
        }
        Path root = directory.toAbsolutePath().normalize();
        synchronized (MEMORY) {
            epoch++;
            var entries = MEMORY.entrySet().iterator();
            while (entries.hasNext()) {
                Map.Entry<Key, Resident> entry = entries.next();
                if (entry.getKey().directory().equals(root)) {
                    residentBytes -= entry.getValue().bytes();
                    entries.remove();
                }
            }
        }
    }

    private static Resident admit(Key key, Record record, long expectedEpoch, boolean verified) {
        synchronized (MEMORY) {
            if (epoch != expectedEpoch) {
                return null;
            }
            Resident resident = MEMORY.get(key);
            if (resident != null && !verified) {
                return resident;
            }
            if (resident != null) {
                residentBytes -= resident.bytes();
            }
            resident = new Resident(record, verified);
            MEMORY.put(key, resident);
            residentBytes += resident.bytes();
            var entries = MEMORY.entrySet().iterator();
            while (MEMORY.size() > MAX_RESIDENTS || residentBytes > MAX_RESIDENT_BYTES) {
                residentBytes -= entries.next().getValue().bytes();
                entries.remove();
            }
            return resident;
        }
    }

    private static byte[] readBytes(Path file) throws IOException {
        long size = Files.size(file);
        if (size > MAX_RECORD_BYTES) {
            throw new IOException("Catalog snapshot exceeds its recovery bound");
        }
        byte[] bytes = new byte[(int) size];
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            if (input.readNBytes(bytes, 0, bytes.length) != bytes.length || input.read() != -1) {
                throw new IOException("Catalog snapshot changed while reading");
            }
        }
        return bytes;
    }

    private static Record read(Key key, Supplier<CatalogCanonicalizer.DerivedSnapshot> expected, CatalogBinding committed,
                               long requestedGeneration) {
        try {
            Path directory = MigrationPaths.requireDirectory(key.directory(), "Catalog startup index directory");
            Path file = directory.resolve(FILE_NAME);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return read(key, expected, committed, readBytes(file), requestedGeneration);
        } catch (IOException | RuntimeException exception) {
            return null;
        }
    }

    private static Record read(Key key, Supplier<CatalogCanonicalizer.DerivedSnapshot> expected, CatalogBinding committed,
                               byte[] bytes, long requestedGeneration) {
        try {
            int bodyStart = 0;
            int lines = 0;
            while (bodyStart < bytes.length && bodyStart < 1_024 && lines < 6) {
                if (bytes[bodyStart++] == '\n') {
                    lines++;
                }
            }
            if (lines != 6) {
                return null;
            }
            String[] fields = new String(bytes, 0, bodyStart - 1, StandardCharsets.UTF_8).split("\n", -1);
            if (fields.length != 6 || !(FORMAT.equals(fields[0]) || COMPACT_FORMAT.equals(fields[0])
                || LEGACY_FORMAT.equals(fields[0])) || !key.fingerprint().equals(fields[1])) {
                return null;
            }
            boolean current = FORMAT.equals(fields[0]);
            boolean compact = COMPACT_FORMAT.equals(fields[0]);
            long generation = Long.parseLong(fields[2]);
            ContentHash contentChecksum = ContentHash.parseCanonicalText(fields[3]);
            ContentHash bindingManifestHash = ContentHash.parseCanonicalText(fields[4]);
            if (generation < 1 || !Long.toString(generation).equals(fields[2])) {
                return null;
            }
            if (expected != null) {
                if (current && committed != null && contentChecksum.equals(committed.catalogChecksum())
                    && bindingManifestHash.equals(committed.bindingManifestHash())) {
                    byte[] body = Arrays.copyOfRange(bytes, bodyStart, bytes.length);
                    if (!fields[5].equals(CanonicalJson.genericCanonicalContentHash(body, CanonicalLimits.catalog()))) {
                        return null;
                    }
                    CatalogCanonicalizer.DerivedSnapshot verified = CatalogCanonicalizer.verifiedSnapshot(body, generation,
                        requestedGeneration, contentChecksum, bindingManifestHash);
                    if (verified != null) {
                        return new Record(key.fingerprint(), requestedGeneration, verified, true);
                    }
                }
                CatalogCanonicalizer.DerivedSnapshot authoritative = Objects.requireNonNull(expected.get(),
                    "Expected Catalog Snapshot Is Required");
                if (!contentChecksum.equals(authoritative.contentChecksum())
                    || !bindingManifestHash.equals(authoritative.bindingManifestHash())) {
                    return null;
                }
                String canonical = CatalogCanonicalizer.rebaseSnapshotGeneration(authoritative.canonicalContent(), generation);
                byte[] canonicalBytes = canonical.getBytes(StandardCharsets.UTF_8);
                byte[] storedBytes = compact
                    ? CatalogCanonicalizer.compactSnapshotContent(canonical).getBytes(StandardCharsets.UTF_8) : canonicalBytes;
                if (canonicalBytes.length > CanonicalLimits.catalog().canonicalBytes()
                    || !Arrays.equals(bytes, bodyStart, bytes.length, storedBytes, 0, storedBytes.length)
                    || !fields[5].equals(CanonicalJson.genericCanonicalContentHash(canonicalBytes))) {
                    return null;
                }
                return new Record(key.fingerprint(), generation, contentChecksum, bindingManifestHash, canonical, current);
            }
            byte[] storedBytes = Arrays.copyOfRange(bytes, bodyStart, bytes.length);
            Object parsed = CanonicalJson.parse(storedBytes, CanonicalLimits.catalog());
            String canonical = new String(storedBytes, StandardCharsets.UTF_8);
            if (!canonical.equals(CanonicalJson.canonicalize(parsed, CanonicalLimits.catalog()))) {
                return null;
            }
            if (compact) {
                if (!(parsed instanceof Map<?, ?> snapshot)) {
                    return null;
                }
                parsed = CatalogCanonicalizer.expandSnapshotContent(snapshot);
                canonical = CanonicalJson.canonicalize(parsed, CanonicalLimits.catalog());
            }
            byte[] canonicalBytes = compact ? canonical.getBytes(StandardCharsets.UTF_8) : storedBytes;
            if (!fields[5].equals(CanonicalJson.genericCanonicalContentHash(canonicalBytes))) {
                return null;
            }
            if (!(parsed instanceof Map<?, ?> snapshot) || !"snapshot".equals(snapshot.get("kind"))
                || !contentChecksum.canonicalText().equals(snapshot.get("contentChecksum"))
                || !bindingManifestHash.canonicalText().equals(snapshot.get("bindingManifestHash"))
                || !(snapshot.get("generation") instanceof BigDecimal value) || value.longValueExact() != generation
                || !contentChecksum.equals(CatalogCanonicalizer.checksumForParsedContent(parsed))) {
                return null;
            }
            return new Record(key.fingerprint(), generation, contentChecksum, bindingManifestHash, canonical, current);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static void write(Path directory, Record record) {
        try {
            byte[] canonicalBytes = record.snapshot().canonicalContent().getBytes(StandardCharsets.UTF_8);
            String header = FORMAT + "\n" + record.fingerprint() + "\n" + record.generation() + "\n"
                + record.snapshot().contentChecksum().canonicalText() + "\n" + record.snapshot().bindingManifestHash().canonicalText() + "\n"
                + CanonicalJson.genericCanonicalContentHash(canonicalBytes) + "\n";
            byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
            if (canonicalBytes.length > CanonicalLimits.catalog().canonicalBytes()) {
                return;
            }
            byte[] bytes = new byte[headerBytes.length + canonicalBytes.length];
            System.arraycopy(headerBytes, 0, bytes, 0, headerBytes.length);
            System.arraycopy(canonicalBytes, 0, bytes, headerBytes.length, canonicalBytes.length);
            AtomicFiles.write(directory.resolve(FILE_NAME), bytes);
        } catch (IOException | RuntimeException exception) {
            return;
        }
    }

    private record Key(Path directory, String fingerprint) {
    }

    private record Record(String fingerprint, long generation, CatalogCanonicalizer.DerivedSnapshot snapshot, boolean current) {
        private Record(String fingerprint, long generation, ContentHash contentChecksum, ContentHash bindingManifestHash,
                       String canonicalContent, boolean current) {
            this(fingerprint, generation, CatalogCanonicalizer.derivedSnapshot(contentChecksum, bindingManifestHash, canonicalContent), current);
        }
    }

    private static final class Resident {
        private final Record record;
        private final long bytes;
        private long generation;
        private CatalogCanonicalizer.DerivedSnapshot derived;
        private boolean verified;

        private Resident(Record record, boolean verified) {
            this.record = record;
            this.bytes = record.snapshot().residentBytes();
            this.generation = record.generation();
            this.derived = record.snapshot();
            this.verified = verified;
        }

        private long bytes() {
            return bytes;
        }

        private synchronized boolean verify(Supplier<CatalogCanonicalizer.DerivedSnapshot> expected) {
            if (expected == null || verified) {
                return true;
            }
            CatalogCanonicalizer.DerivedSnapshot authoritative = Objects.requireNonNull(expected.get(),
                "Expected Catalog Snapshot Is Required");
            verified = authoritative.contentChecksum().equals(record.snapshot().contentChecksum())
                && authoritative.bindingManifestHash().equals(record.snapshot().bindingManifestHash())
                && CatalogCanonicalizer.rebaseSnapshotGeneration(authoritative.canonicalContent(), record.generation())
                    .equals(record.snapshot().canonicalContent());
            return verified;
        }

        private synchronized CatalogCanonicalizer.DerivedSnapshot snapshot(long requestedGeneration) {
            if (generation != requestedGeneration) {
                String canonical = CatalogCanonicalizer.rebaseSnapshotGeneration(record.snapshot().canonicalContent(), requestedGeneration);
                derived = CatalogCanonicalizer.derivedSnapshot(record.snapshot().contentChecksum(), record.snapshot().bindingManifestHash(), canonical);
                generation = requestedGeneration;
            }
            return derived;
        }
    }
}
