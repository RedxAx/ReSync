package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.protocol.RetraceSection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static restudio.resync.modules.RetraceBlocks.require;
import static restudio.resync.protocol.RetraceSection.CELLS;

final class RetraceDelta {
    private static final int PATCH = -9;
    private static final int SECTION = -1, LIGHT = -5;
    private static final int BLOCK_LIMIT = 96, LIGHT_LIMIT = 512;
    private static final int LIMIT = 4096;
    private static final ThreadLocal<ReBit.Writer> SCRATCH = ThreadLocal.withInitial(() -> new ReBit.Writer(LIMIT));

    record Anchor(Edit base, RetraceSection section, int uses) {
        Anchor next() { return new Anchor(base, section, uses + 1); }
        boolean usable(long floor) { return uses < 32 && base.seq() >= floor; }
    }

    static boolean patch(Edit row) {
        return row != null && row.cause() == PATCH && (row.action() == SECTION || row.action() == LIGHT)
            && row.dimension().startsWith("\0");
    }

    private static Edit revision(Edit row, long origin, int cause, byte[] data) {
        return new Edit(row.seq(), row.time(), row.world(), row.dimension(), row.x(), row.y(), row.z(), origin, row.action(),
            cause, row.transfer(), Content.owned(data));
    }

    static Edit encode(Edit row, Anchor anchor, RetraceSection current) {
        if (anchor == null) return null;
        var out = SCRATCH.get();
        out.reset();
        anchor.base.digest().write(out);
        if (row.action() == LIGHT) {
            byte[] previous = anchor.base.data(), next = row.data();
            int last = -1, count = 0;
            for (int i = 0; i < CELLS; i++) {
                int xor = (previous[i] ^ next[i]) & 255;
                if (xor == 0) continue;
                if (++count > LIGHT_LIMIT) return null;
                out.number(i - last);
                out.octet(xor);
                last = i;
            }
        } else {
            var previous = anchor.section;
            if (!previous.providers().equals(current.providers()) || !previous.tiles().equals(current.tiles())
                    || !previous.sameBiomes(current)) return null;
            var oldBlocks = previous.blocks();
            var newBlocks = current.blocks();
            int oldSize = oldBlocks.size(), newSize = newBlocks.size();
            if (newSize > 256 || oldSize > 256) return null;
            int[] oldToNew = new int[oldSize];
            Arrays.fill(oldToNew, -1);
            Map<String, Integer> oldIndex = oldSize > 12 ? new HashMap<>(oldSize * 2) : null;
            if (oldIndex != null) for (int i = 0; i < oldSize; i++) oldIndex.put(oldBlocks.get(i), i);
            out.number(newSize);
            for (int i = 0; i < newSize; i++) {
                String value = newBlocks.get(i);
                int index = oldIndex != null ? oldIndex.getOrDefault(value, -1) : oldBlocks.indexOf(value);
                if (index >= 0) oldToNew[index] = i;
                byte[] text = index < 0 ? value.getBytes(StandardCharsets.UTF_8) : null;
                if (out.size() + 4 + (text == null ? 0 : text.length) > LIMIT) return null;
                out.number(index + 1);
                if (text != null) {
                    out.number(text.length);
                    out.bytes(text);
                }
            }
            int last = -1, count = 0;
            for (int i = 0; i < CELLS; i++) {
                int before = previous.blockIndex(i), after = current.blockIndex(i);
                if (oldToNew[before] == after) continue;
                if (++count > BLOCK_LIMIT || out.size() + 6 > LIMIT) return null;
                out.number(i - last);
                out.number(before);
                out.number(after);
                last = i;
            }
        }
        if (out.size() == 32) return null;
        int estimated = row.action() == LIGHT ? CELLS : Math.max(128, anchor.base.data().length);
        if (out.size() + 24 >= estimated) return null;
        return revision(row, anchor.base.seq(), PATCH, out.toByteArray());
    }

    static Edit expand(Edit row, Edit base) throws IOException {
        if (base == null || base.seq() != row.actor() || base.seq() >= row.seq() || base.action() != row.action()
                || base.cause() != 0 || base.world() != row.world() || !base.dimension().equals(row.dimension())
                || base.x() != row.x() || base.y() != row.y() || base.z() != row.z() || base.transfer() > row.transfer())
            throw new IOException("Missing History Checkpoint");
        try {
            var in = new ReBit.Reader(row.data(), LIMIT);
            require(base.digest().equals(Digest.read(in)) && in.remaining() != 0);
            if (row.action() == LIGHT) {
                byte[] light = base.content().bytes();
                require(light.length == CELLS);
                int i = -1, count = 0;
                while (in.remaining() != 0) {
                    int step = in.size(CELLS);
                    i += step;
                    require(step > 0 && i < CELLS && ++count <= LIGHT_LIMIT);
                    light[i] ^= (byte) in.next();
                }
                return revision(row, 0, 0, light);
            }
            RetraceSection source = RetraceSection.decode(base.data());
            int[] states = source.states();
            int size = in.size(256);
            require(size > 0);
            var palette = new ArrayList<String>(size);
            var ids = new HashMap<String, Integer>();
            for (int i = 0; i < size; i++) {
                int old = in.size(source.blocks().size()) - 1;
                String value;
                if (old >= 0) value = source.blocks().get(old);
                else {
                    byte[] text = in.bytes(in.size(LIMIT));
                    boolean ascii = true;
                    for (byte b : text) {
                        if (b < 0) {
                            ascii = false;
                            break;
                        }
                    }
                    value = new String(text, StandardCharsets.UTF_8);
                    if (!ascii) require(Arrays.equals(text, value.getBytes(StandardCharsets.UTF_8)));
                }
                require(ids.put(value, i) == null);
                palette.add(value);
            }
            int index = -1, count = 0;
            while (in.remaining() != 0) {
                int step = in.size(CELLS);
                index += step;
                require(step > 0 && index < CELLS && ++count <= BLOCK_LIMIT && states[index] == in.size(source.blocks().size() - 1));
                states[index] = ~in.size(size - 1);
            }
            int[] remap = new int[source.blocks().size()];
            for (int i = 0; i < remap.length; i++) remap[i] = ids.getOrDefault(source.blocks().get(i), -1);
            for (int i = 0; i < CELLS; i++) {
                states[i] = states[i] < 0 ? ~states[i] : remap[states[i]];
                require(states[i] >= 0);
            }
            var result = new RetraceSection(palette, states, new byte[0], new byte[0],
                source.biomes(), source.biomeIndices(), source.providers(), source.tiles());
            return revision(row, 0, 0, result.rawWithoutLight());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw new IOException("Invalid History Mutation", invalid);
        }
    }
}
