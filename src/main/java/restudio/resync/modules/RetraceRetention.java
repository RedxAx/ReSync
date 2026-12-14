package restudio.resync.modules;

import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceManifest.Range;
import restudio.resync.modules.RetraceStore.Cut;
import restudio.resync.modules.RetraceStore.Edit;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

final class RetraceRetention {
    private final List<Range> pins;
    private final long floor;
    private final ArrayList<Range> ranges;
    private final HashSet<Digest> retained = new HashSet<>();
    private final HashSet<Digest> seen = new HashSet<>();
    private final ArrayDeque<Digest> pending = new ArrayDeque<>();
    private int cursor;

    private RetraceRetention(List<Range> pins, long floor) {
        this.pins = pins;
        this.floor = floor;
        ranges = new ArrayList<>(pins);
    }

    private boolean retained(long first, long last) {
        if (last >= floor) return true;
        while (cursor < pins.size() && pins.get(cursor).last() < first) cursor++;
        return cursor < pins.size() && pins.get(cursor).first() <= last;
    }

    private void root(Edit row) throws IOException {
        if (row.action() != -2 && row.action() != -4 && row.action() != -9) return;
        if (!retained(row.seq(), row.seq()) || !retained.add(row.digest())) return;
        if (TerrainRevision.linked(row.content())) dependencies(row);
    }

    private void dependencies(Edit row) throws IOException {
        for (Digest key : TerrainRevision.dependencies(row.content())) if (seen.add(key)) pending.addLast(key);
    }

    private static void yieldToWriter(Runnable cooperate) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Retrace Maintenance Interrupted");
        if (cooperate != null) cooperate.run();
    }

    static List<Range> retained(List<Range> pins, long floor, Cut source, RetraceReader reader, Path folder, Runnable cooperate) throws IOException {
        var scan = new RetraceRetention(pins, floor);
        var packs = source.manifest().packs();
        for (var pack : packs) {
            if (!scan.retained(pack.first(), pack.last())) continue;
            FileChannel file;
            try {
                file = FileChannel.open(folder.resolve(pack.file()), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                continue;
            }
            try (file) {
                for (var block : pack.blocks()) {
                    if (!scan.retained(block.first(), block.last())) continue;
                    yieldToWriter(cooperate);
                    var batch = reader.load(packs, file, block, null);
                    if (batch != null) for (Edit row : batch.rows()) scan.root(row);
                }
            }
        }
        for (var batch : source.tail()) {
            for (Edit row : batch.rows()) if (reader.available(source, batch, row)) scan.root(row);
        }
        while (!scan.pending.isEmpty()) {
            Digest key = scan.pending.removeFirst();
            if (scan.retained.contains(key)) continue;
            yieldToWriter(cooperate);
            Edit row = reader.find(packs, source.tail(), key);
            if (row == null || !key.equals(row.digest())) throw new IOException("Missing Retrace Terrain Dependency");
            if (row.seq() < floor) scan.ranges.add(new Range(row.seq(), row.seq()));
            scan.dependencies(row);
        }
        return RetraceManifest.union(scan.ranges);
    }
}
