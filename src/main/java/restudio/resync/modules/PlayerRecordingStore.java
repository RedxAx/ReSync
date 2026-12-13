package restudio.resync.modules;

import com.google.gson.Gson;
import restudio.resync.Log;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReSyncCompression;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.zip.CRC32;

final class PlayerRecordingStore {
    private static final long TOTAL_LIMIT = 2L << 30;
    private static final long RECORDING_LIMIT = 256L << 20;
    private static final int HEADER = 12;
    private static final int MAX_FILE = PlayerRecording.MAX_BYTES + 65536;
    private final Path folder;
    private final int partSize;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            Thread.ofPlatform().name("ReSync-Recording").factory());
    private final Gson gson = new Gson();
    private final Map<UUID, Entry> catalog = new HashMap<>();
    private boolean ready;
    private long bytes;
    private UUID cachedId;
    private int cachedPage;
    private boolean cachedBaseline, cachedPacked;
    private String cachedData;

    PlayerRecordingStore(Path folder, int maxPayload) {
        this.folder = folder;
        partSize = Math.min(160 * 1024, maxPayload - 2048);
        worker.allowCoreThreadTimeOut(true);
    }

    private record Header(UUID id, UUID playerId, String name, long startedAt) {}
    record Metadata(UUID id, UUID playerId, String name, long startedAt, int durationTicks, boolean active, int pages, long bytes) {}
    record Start(Metadata recording, boolean created) {}
    record Sample(int tick, Map<String, Object> event, String world, byte[] chunk) {}
    private record Tombstone(UUID id, UUID playerId, String mutationId, int pages) {}
    private record Reference(int page, int offset, int length, int checksum) {}
    private record Chunk(String world, int x, int z) {}

    private static final class Entry {
        Metadata info;
        final Map<Chunk, Reference> terrain = new LinkedHashMap<>();
        Entry(Metadata info) { this.info = info; }
    }

    <T> void submit(boolean write, Callable<T> operation, BiConsumer<T, String> callback) {
        if (!write && worker.getQueue().size() >= 16) {
            callback.accept(null, "Recording Server Busy");
            return;
        }
        try {
            worker.execute(() -> {
                T value;
                try {
                    initialize();
                    value = operation.call();
                } catch (Exception e) {
                    if (!(e instanceof IllegalArgumentException)) Log.warn("Player Recording Failed: " + e.getMessage());
                    callback.accept(null, e instanceof IllegalArgumentException && e.getMessage() != null ? e.getMessage() : "Recording Storage Failed");
                    return;
                }
                callback.accept(value, null);
            });
        } catch (RejectedExecutionException full) {
            callback.accept(null, "Recording Server Busy");
        }
    }

    void shutdown() { worker.shutdown(); }

    private void initialize() throws IOException {
        if (ready) return;
        Files.createDirectories(folder);
        MigrationPaths.requireDirectory(folder, "Recordings");
        catalog.clear();
        bytes = 0;
        try (var dirs = Files.newDirectoryStream(folder)) {
            for (Path dir : dirs) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                Path header = dir.resolve("player.json");
                Path tombstone = dir.resolve("deleted.json");
                try {
                    if (Files.exists(tombstone, LinkOption.NOFOLLOW_LINKS)) {
                        bytes += Files.size(tombstone);
                        if (Files.exists(header, LinkOption.NOFOLLOW_LINKS)) {
                            Tombstone deleted = readTombstone(tombstone);
                            removeFiles(deleted, false);
                        }
                        continue;
                    }
                    if (!Files.isRegularFile(header, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (Files.size(header) > 4096) throw new IOException("Invalid Recording Header");
                    Header stored = gson.fromJson(Files.readString(header), Header.class);
                    if (!stored.id.toString().equals(dir.getFileName().toString()) || stored.playerId == null) throw new IOException("Invalid Recording Identity");
                    long length = Files.size(header);
                    int pages = 0;
                    while (Files.isRegularFile(page(stored.id, pages), LinkOption.NOFOLLOW_LINKS)) {
                        length += Files.size(page(stored.id, pages++));
                    }
                    int duration = 0;
                    if (pages > 0) {
                        try (var input = new DataInputStream(Files.newInputStream(page(stored.id, pages - 1)))) {
                            duration = input.readInt();
                        }
                        if ((duration - 1) / PlayerRecording.PAGE_TICKS != pages - 1 || duration <= 0) throw new IOException("Invalid Recording Length");
                    }
                    Entry entry = new Entry(new Metadata(stored.id, stored.playerId, stored.name, stored.startedAt, duration, false, pages, length));
                    bytes += length;
                    catalog.put(stored.id, entry);
                } catch (Exception invalid) {
                    Log.warn("Cannot Open Player Recording " + dir.getFileName() + ": " + invalid.getMessage());
                }
            }
        }
        ready = true;
    }

    Start create(UUID id, UUID playerId, String name) throws IOException {
        Entry previous = catalog.get(id);
        if (previous != null) return new Start(require(id, playerId).info, false);
        if (Files.exists(folder.resolve(id.toString()).resolve("deleted.json"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Recording Deleted");
        }
        if (catalog.size() >= 1024 || bytes >= TOTAL_LIMIT) throw new IllegalArgumentException("Recording Storage Full");
        long startedAt = System.currentTimeMillis();
        byte[] header = gson.toJson(new Header(id, playerId, name, startedAt)).getBytes(StandardCharsets.UTF_8);
        Metadata info = new Metadata(id, playerId, name, startedAt, 0, true, 0, header.length);
        AtomicFiles.writeNew(folder.resolve(id.toString()).resolve("player.json"), header);
        Entry entry = new Entry(info);
        bytes += header.length;
        catalog.put(id, entry);
        return new Start(info, true);
    }

    Map<String, Object> delete(UUID id, UUID playerId, String mutationId) throws IOException {
        Path dir = folder.resolve(id.toString());
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Recording Not Found");
        MigrationPaths.requireDirectory(dir, "Recording");
        Path path = dir.resolve("deleted.json");
        Tombstone deletion;
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            deletion = readTombstone(path);
            if (!playerId.equals(deletion.playerId)) throw new IllegalArgumentException("Recording Not Found");
        } else {
            Entry entry = require(id, playerId);
            if (entry.info.active) throw new IllegalArgumentException("Stop Recording First");
            deletion = new Tombstone(id, playerId, mutationId, entry.info.pages);
            byte[] marker = gson.toJson(deletion).getBytes(StandardCharsets.UTF_8);
            AtomicFiles.writeNew(path, marker);
            bytes += marker.length;
        }
        catalog.remove(id);
        if (id.equals(cachedId)) {
            cachedId = null;
            cachedData = null;
        }
        removeFiles(deletion, true);
        return Map.of("recordingId", id.toString());
    }

    private Tombstone readTombstone(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 4096) throw new IOException("Invalid Recording Deletion");
        Tombstone deletion = gson.fromJson(Files.readString(path), Tombstone.class);
        if (deletion == null || deletion.id == null || !deletion.id.toString().equals(path.getParent().getFileName().toString())
                || deletion.playerId == null || deletion.mutationId == null || deletion.pages < 0
                || deletion.pages > PlayerRecordingCapture.LIMIT / PlayerRecording.PAGE_TICKS) throw new IOException("Invalid Recording Deletion");
        return deletion;
    }

    private void removeFiles(Tombstone deletion, boolean account) throws IOException {
        Path header = folder.resolve(deletion.id.toString()).resolve("player.json");
        if (Files.notExists(header, LinkOption.NOFOLLOW_LINKS)) return;
        for (int i = 0; i <= deletion.pages; i++) {
            Path path = i == deletion.pages ? header : page(deletion.id, i);
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid Recording File");
            long length = Files.size(path);
            Files.delete(path);
            if (account) bytes -= length;
        }
    }

    Map<String, Object> list(UUID playerId, int page, long since, String order) {
        Comparator<Metadata> newest = Comparator.comparingLong(Metadata::startedAt).reversed();
        Comparator<Metadata> sort = switch (order == null ? "newest" : order) {
            case "newest" -> newest;
            case "oldest" -> newest.reversed();
            case "longest" -> Comparator.comparingInt(Metadata::durationTicks).reversed().thenComparing(newest);
            case "largest" -> Comparator.comparingLong(Metadata::bytes).reversed().thenComparing(newest);
            default -> throw new IllegalArgumentException("Invalid Recording Order");
        };
        List<Metadata> items = new ArrayList<>();
        long size = 0;
        int ticks = 0;
        for (Entry entry : catalog.values()) {
            Metadata item = entry.info;
            if (!playerId.equals(item.playerId) || !item.active && item.startedAt < since) continue;
            items.add(item);
            size += item.bytes;
            ticks += item.durationTicks;
        }
        items.sort(Comparator.comparing(Metadata::active).reversed().thenComparing(sort).thenComparing(Metadata::id));
        int index = Math.min(page, Math.max(0, items.size() - 1) / 32);
        int from = index * 32, to = Math.min(items.size(), from + 32);
        return Map.of("recordings", items.subList(from, to), "page", index, "more", to < items.size(),
                "total", items.size(), "totalBytes", size, "totalTicks", ticks);
    }

    Metadata info(UUID id, UUID playerId) { return require(id, playerId).info; }

    private Entry require(UUID id, UUID playerId) {
        Entry entry = catalog.get(id);
        if (entry == null || !entry.info.playerId.equals(playerId)) throw new IllegalArgumentException("Recording Not Found");
        return entry;
    }

    private Path page(UUID id, int index) { return folder.resolve(id.toString()).resolve(index + ".bin"); }

    private static int checksum(byte[] bytes, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(bytes, offset, length);
        return (int) crc.getValue();
    }

    Metadata append(UUID id, int duration, boolean last, String world, int cx, int cz, List<Sample> samples) throws IOException {
        Entry entry = catalog.get(id);
        Metadata info = entry.info;
        if (!info.active) throw new IllegalArgumentException("Recording Stopped");
        try {
            if (duration > info.durationTicks) {
                if ((duration - 1) / PlayerRecording.PAGE_TICKS != info.pages) throw new IOException("Recording Page Out Of Order");
                entry.terrain.keySet().removeIf(key -> !key.world.equals(world) || Math.abs(key.x - cx) > 10 || Math.abs(key.z - cz) > 10);
                ByteArrayOutputStream index = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(index)) {
                    out.writeUTF(world);
                    out.writeInt(entry.terrain.size());
                    for (Reference ref : entry.terrain.values()) {
                        out.writeInt(ref.page);
                        out.writeInt(ref.offset);
                        out.writeInt(ref.length);
                        out.writeInt(ref.checksum);
                    }
                }
                PlayerRecording.Writer writer = new PlayerRecording.Writer();
                for (Sample sample : samples) {
                    if (sample.chunk == null) writer.event(sample.tick, gson.toJsonTree(sample.event).getAsJsonObject());
                    else {
                        ByteBuffer chunk = ByteBuffer.wrap(sample.chunk);
                        Chunk key = new Chunk(sample.world, chunk.getInt(), chunk.getInt());
                        int offset = writer.terrain(sample.tick, sample.world, sample.chunk);
                        entry.terrain.put(key, new Reference(info.pages, offset, sample.chunk.length, checksum(sample.chunk, 0, sample.chunk.length)));
                    }
                }
                byte[] data = writer.archive(RecordingArchive.INSTANCE);
                byte[] directory = ReSyncCompression.deflate().compress(index.toByteArray());
                int size = HEADER + data.length + directory.length;
                if (size > MAX_FILE || bytes + size > TOTAL_LIMIT || info.bytes + size > RECORDING_LIMIT) {
                    throw new IllegalArgumentException("Recording Storage Full");
                }
                ByteBuffer file = ByteBuffer.allocate(size);
                file.putInt(duration).putInt(data.length).putInt(0).put(data).put(directory);
                file.putInt(8, checksum(file.array(), HEADER, size - HEADER));
                AtomicFiles.writeNew(page(id, info.pages), file.array());
                bytes += size;
                info = new Metadata(id, info.playerId, info.name, info.startedAt, duration, true, info.pages + 1, info.bytes + size);
            }
            return entry.info = last ? stopped(info) : info;
        } catch (RuntimeException | IOException failure) {
            entry.info = stopped(info);
            throw failure;
        } finally {
            if (!entry.info.active) entry.terrain.clear();
        }
    }

    private static Metadata stopped(Metadata info) {
        return new Metadata(info.id, info.playerId, info.name, info.startedAt, info.durationTicks, false, info.pages, info.bytes);
    }

    Map<String, Object> read(UUID id, UUID playerId, int index, int part, boolean baseline, boolean packedTerrain) throws IOException {
        Metadata info = require(id, playerId).info;
        if (info.active || index >= info.pages || partSize < 1024) throw new IllegalArgumentException("Recording Page Unavailable");
        if (!id.equals(cachedId) || index != cachedPage || baseline != cachedBaseline || packedTerrain != cachedPacked) {
            Path path = page(id, index);
            if (Files.size(path) > MAX_FILE) throw new IOException("Recording Page Too Large");
            byte[] file = Files.readAllBytes(path);
            ByteBuffer data = ByteBuffer.wrap(file);
            int duration = data.getInt(), length = data.getInt(), checksum = data.getInt();
            if ((duration - 1) / PlayerRecording.PAGE_TICKS != index || length < 3 || length > data.remaining()
                    || checksum != checksum(file, HEADER, file.length - HEADER)) throw new IOException("Invalid Recording Page");
            String encoded = baseline ? baseline(id, index, file, HEADER + length, packedTerrain)
                    : new String(Base64.getEncoder().encode(PlayerRecording.transfer(file, HEADER, length, packedTerrain, RecordingArchive.INSTANCE)).array(), StandardCharsets.ISO_8859_1);
            if (encoded.length() > 128L * partSize) throw new IOException("Recording Page Too Large");
            cachedData = encoded;
            cachedId = id;
            cachedPage = index;
            cachedBaseline = baseline;
            cachedPacked = packedTerrain;
        }
        int start = part * partSize;
        if (start >= cachedData.length()) throw new IllegalArgumentException("Recording Part Unavailable");
        int end = Math.min(start + partSize, cachedData.length());
        return Map.of("data", cachedData.substring(start, end), "page", index, "part", part, "more", end < cachedData.length());
    }

    private static ByteBuffer read(FileChannel source, int offset, int length) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        source.position(offset);
        while (bytes.hasRemaining()) if (source.read(bytes) <= 0) throw new IOException("Truncated Recording Terrain");
        return bytes.flip();
    }

    private String baseline(UUID id, int index, byte[] file, int offset, boolean packedTerrain) throws IOException {
        PlayerRecording.Writer writer = new PlayerRecording.Writer();
        byte[] indexData = ReSyncCompression.deflate().decompress(Arrays.copyOfRange(file, offset, file.length), 65536);
        try (var input = new DataInputStream(new ByteArrayInputStream(indexData))) {
            String world = input.readUTF();
            int count = input.readInt();
            if (count < 0 || count > 441) throw new IOException("Invalid Recording Terrain Index");
            Map<Integer, List<Reference>> reads = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                Reference ref = new Reference(input.readInt(), input.readInt(), input.readInt(), input.readInt());
                if (ref.page < 0 || ref.page >= index || ref.offset < 3 || ref.length < 8 || ref.length > PlayerRecording.MAX_BYTES - ref.offset) {
                    throw new IOException("Invalid Recording Terrain Pointer");
                }
                reads.computeIfAbsent(ref.page, ignored -> new ArrayList<>()).add(ref);
            }
            for (var group : reads.entrySet()) {
                try (FileChannel source = FileChannel.open(page(id, group.getKey()), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    int packed = read(source, 4, 4).getInt();
                    if (packed < 8 || packed > PlayerRecording.MAX_PACKED) throw new IOException("Invalid Recording Size");
                    var directory = new PlayerRecording.Directory(read(source, HEADER, Math.min(packed, PlayerRecording.MAX_HEADER)), packed, RecordingArchive.INSTANCE);
                    int previous = -1;
                    byte[] segment = null;
                    group.getValue().sort(Comparator.comparingInt(Reference::offset));
                    for (Reference ref : group.getValue()) {
                        if (ref.offset + ref.length > directory.size()) throw new IOException("Invalid Recording Terrain Range");
                        byte[] chunk = new byte[ref.length];
                        for (int copied = 0; copied < ref.length;) {
                            int position = ref.offset + copied;
                            int block = position / directory.blockSize();
                            if (block != previous) {
                                int start = directory.offset(block);
                                byte[] bytes = read(source, HEADER + start, directory.offset(block + 1) - start).array();
                                segment = directory.expand(block, bytes);
                                previous = block;
                            }
                            int start = position % directory.blockSize();
                            int length = Math.min(ref.length - copied, segment.length - start);
                            System.arraycopy(segment, start, chunk, copied, length);
                            copied += length;
                        }
                        if (checksum(chunk, 0, ref.length) != ref.checksum) throw new IOException("Invalid Recording Terrain");
                        writer.terrain(index * PlayerRecording.PAGE_TICKS, world, chunk);
                    }
                }
            }
        }
        return Base64.getEncoder().encodeToString(writer.finish(packedTerrain));
    }
}
