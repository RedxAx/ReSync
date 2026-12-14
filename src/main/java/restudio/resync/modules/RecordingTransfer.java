package restudio.resync.modules;

import restudio.resync.migration.AtomicFiles;
import restudio.resync.modules.PlayerRecordingStore.Metadata;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReSyncCompression;
import restudio.resync.protocol.ReplayBundle;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bundle;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Part;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.function.Consumer;

final class RecordingTransfer {
    private static final long TIMEOUT = 120_000_000_000L;
    private final PlayerRecordingStore store;
    private final Path folder;
    private final Map<String, Transfer> transfers = new HashMap<>();
    private volatile boolean active;

    boolean active() { return active; }

    RecordingTransfer(PlayerRecordingStore store, Path folder) {
        this.store = store;
        this.folder = folder;
    }

    private abstract static class Transfer {
        final UUID id;
        int next;
        long last = System.nanoTime();

        Transfer(UUID id) { this.id = id; }
        abstract Bundle process(Bundle part) throws IOException;
        void close() throws IOException {}
    }

    long staged() {
        long bytes = 0;
        for (Transfer transfer : transfers.values()) if (transfer instanceof Restore upload) bytes += upload.length;
        return bytes;
    }

    boolean exporting(UUID id) {
        for (Transfer transfer : transfers.values()) if (transfer instanceof Export && transfer.id.equals(id)) return true;
        return false;
    }

    void cleanup() throws IOException {
        try (var files = Files.newDirectoryStream(folder, ".replay-*.upload")) {
            for (Path file : files) if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
        }
    }

    void expire(boolean all) throws IOException {
        var iterator = transfers.values().iterator();
        while (iterator.hasNext()) {
            Transfer transfer = iterator.next();
            if (all || System.nanoTime() - transfer.last > TIMEOUT) {
                iterator.remove();
                transfer.close();
            }
        }
        active = !transfers.isEmpty();
    }

    record Upload(Path path, UUID id, long length, Reply reply) {}

    Reply transfer(Request request, String session, Consumer<Upload> finish) throws IOException {
        expire(false);
        Bundle part = (Bundle) request.params();
        boolean exporting = request.action() == Action.EXPORT;
        Transfer transfer = transfers.get(session);
        if (part.part() == 0) {
            if (transfer != null) {
                transfers.remove(session);
                transfer.close();
            }
            if (transfers.size() >= (store.verifying() ? 1 : 2)) return Retrace.refuse(request, Status.BUSY, "Another Transfer Is Active");
            transfer = exporting ? new Export(store.exportInfo(part.recording())) : new Restore(part.recording());
            transfers.put(session, transfer);
            active = true;
        }
        if (transfer == null || !part.recording().equals(transfer.id) || transfer.next != part.part() || exporting != (transfer instanceof Export)) {
            return Retrace.refuse(request, Status.STALE, "Recording Transfer Changed");
        }
        boolean retain = false;
        try {
            Bundle result = transfer.process(part);
            transfer.next++;
            transfer.last = System.nanoTime();
            Reply reply = new Reply(request.action(), request.cut(), Status.OK, Coverage.COMPLETE, result.last() ? 0 : transfer.next, "",
                List.of(new Part(request.cut().tick(), result))).checked(request);
            retain = !result.last();
            if (result.last() && transfer instanceof Restore upload) {
                finish.accept(new Upload(upload.path, upload.id, upload.length, reply));
                transfers.remove(session);
                retain = true;
            }
            return reply;
        } finally {
            if (!retain) {
                transfers.remove(session);
                transfer.close();
            }
        }
    }

    private final class Export extends Transfer {
        private final ReplayBundle.Writer writer;
        private final Map<ReplayBundle.Ref, ReplayBundle.Ref> translated = new HashMap<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final Metadata info;
        private int index, offset;
        private byte[] data = new byte[0];

        Export(Metadata info) throws IOException {
            super(info.id());
            this.info = info;
            writer = new ReplayBundle.Writer(new ReplayBundle.Header(id, info.playerId(), info.name(), info.startedAt(), info.durationTicks(), info.pages()), output);
        }

        @Override Bundle process(Bundle part) throws IOException {
            if (!info.equals(store.exportInfo(id))) throw new IllegalArgumentException("Recording Changed");
            if (offset == data.length) {
                byte[] page = store.recordingPage(id, index);
                int length = ByteBuffer.wrap(page).getInt(4);
                byte[] directory = ReSyncCompression.deflate().decompress(Arrays.copyOfRange(page, 12 + length, page.length), 65536);
                try (var input = new DataInputStream(new ByteArrayInputStream(directory))) {
                    String world = input.readUTF();
                    int count = input.readInt();
                    if (count < 0 || count > 441) throw new IOException("Invalid Recording Index");
                    List<ReplayBundle.Ref> refs = new ArrayList<>(count);
                    Map<ReplayBundle.Ref, ReplayBundle.Ref> retained = new HashMap<>();
                    for (int i = 0; i < count; i++) {
                        var ref = new ReplayBundle.Ref(input.readInt(), input.readInt(), input.readInt(), input.readInt());
                        var mapped = translated.get(ref);
                        if (mapped == null && ref.length() == RecordingFacts.POINTER) throw new IOException("Missing Export Terrain Revision");
                        if (mapped != null) retained.put(ref, mapped);
                        refs.add(mapped == null ? ref : mapped);
                    }
                    PlayerRecordingStore.readTimes(input);
                    translated.clear();
                    translated.putAll(retained);
                    var buffer = store.exportPage(page, length, index, translated);
                    if (translated.size() > 441 + RecordingFacts.MAX_COUNT) throw new IOException("Recording Reference Limit Exceeded");
                    byte[] portable = new byte[buffer.remaining()];
                    buffer.get(portable);
                    writer.page(portable, world, refs);
                }
                if (++index == info.pages()) writer.finish();
                data = output.toByteArray();
                output.reset();
                offset = 0;
            }
            int start = offset;
            offset = Math.min(start + Retrace.MAX_PART, data.length);
            return new Bundle(id, next, index == info.pages() && offset == data.length, Arrays.copyOfRange(data, start, offset));
        }
    }

    private final class Restore extends Transfer {
        private final Path path;
        private long length;

        Restore(UUID id) throws IOException {
            super(id);
            store.requireAbsent(id);
            path = Files.createTempFile(folder, ".replay-", ".upload");
        }

        @Override Bundle process(Bundle part) throws IOException {
            byte[] data = part.bytes();
            if (data.length == 0 || data.length > store.available() || length + data.length > ReplayBundle.MAX_BYTES || next >= 8192) {
                throw new IllegalArgumentException("Invalid Recording Transfer");
            }
            try (FileChannel file = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                if (file.size() != length) throw new IOException("Upload Changed");
                file.position(length);
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) if (file.write(buffer) <= 0) throw new IOException("Cannot Write Upload");
                length += data.length;
            }
            return new Bundle(id, next, part.last(), new byte[0]);
        }

        @Override void close() throws IOException { Files.deleteIfExists(path); }
    }

    static long restorePages(ReplayBundle.Reader reader, Path stage, long maximum) throws IOException {
        long total = 0;
        for (int i = 0; i < reader.header().pages(); i++) {
            byte[] packed = reader.page(i);
            var index = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(index)) {
                out.writeUTF(reader.world(i));
                out.writeInt(reader.refs(i).size());
                for (var ref : reader.refs(i)) {
                    out.writeInt(ref.page());
                    out.writeInt(ref.offset());
                    out.writeInt(ref.length());
                    out.writeInt(ref.checksum());
                }
            }
            byte[] directory = ReSyncCompression.deflate().compress(index.toByteArray());
            int size = 12 + packed.length + directory.length;
            total += size;
            if (size > PlayerRecording.MAX_BYTES + 65536 || total > maximum) throw new IOException("Recording Storage Full");
            int duration = Math.min((i + 1) * PlayerRecording.PAGE_TICKS, reader.header().durationTicks());
            var crc = new CRC32();
            crc.update(packed);
            crc.update(directory);
            ByteBuffer file = ByteBuffer.allocate(size).putInt(duration).putInt(packed.length).putInt((int) crc.getValue()).put(packed).put(directory);
            AtomicFiles.writeNew(stage.resolve(i + ".bin"), file.array());
        }
        return total;
    }
}
