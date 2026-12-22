package restudio.resync.protocol;

import restudio.rescreen.rebit.ReBit;
import restudio.rescreen.rebit.References;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public final class PlayerSections {
    public static final int VERSION = 1;
    private static final int PALETTE = 1, BLOCKS = 2, BIOMES = 4, SKY = 8, LIGHT = 16, FULL = 31;
    private static final int MAX_BYTES = 512 * 1024, MAX_SECTIONS = 100, MAX_OPEN = 4096;
    private static final int DICTIONARY = 1024, TEXT = 4096;
    private final int sequence;
    private final boolean sky;
    private final float reach;
    private final List<Position> open;
    private final List<Section> sections;
    private final Section[] grid;

    public record Position(int x, int y, int z) {}

    public record State(String name, int flags, int emission, int level) {
        public boolean air() { return (flags & 1) != 0; }
        public boolean opaque() { return (flags & 8) != 0; }
        public boolean collision() { return (flags & 16) != 0; }
        public boolean solid() { return (flags & 32) != 0; }
        public boolean waterlogged() { return (flags & 64) != 0; }
    }

    public static final class Section {
        private final int x, y, z;
        private final State[] palette;
        private final short[] ids;
        private final String[] biomes;
        private final byte[] sky, block;

        private Section(int x, int y, int z, ReBit.Reader in, References.Decoder text, Section old, int mask) {
            this.x = x;
            this.y = y;
            this.z = z;
            require(mask <= FULL && (old != null || mask == FULL));
            if ((mask & PALETTE) != 0) {
                palette = new State[in.size(4096)];
                require(palette.length != 0);
                for (int i = 0; i < palette.length; i++) {
                    String name = string(in, text);
                    int flags = in.next(), emission = in.size(15), level = in.size(256) - 1;
                    palette[i] = new State(name, flags, emission, level);
                }
            } else palette = old.palette;
            if ((mask & BLOCKS) != 0) {
                int bits = in.size(12);
                ids = bits == 0 ? null : new short[4096];
                if (bits != 0) {
                    int per = 64 / bits;
                    for (int i = 0; i < ids.length; i += per) {
                        long word = in.fixed64();
                        for (int j = i; j < i + per && j < ids.length; j++, word >>>= bits) {
                            int id = (int) word & ((1 << bits) - 1);
                            require(id < palette.length);
                            ids[j] = (short) id;
                        }
                    }
                }
            } else {
                ids = old.ids;
                require(palette.length >= old.palette.length);
            }
            if ((mask & BIOMES) != 0) {
                biomes = new String[in.size(1) == 0 ? 1 : 64];
                for (int i = 0; i < biomes.length; i++) biomes[i] = string(in, text);
            } else biomes = old.biomes;
            sky = (mask & SKY) != 0 ? lightBytes(in) : old.sky;
            block = (mask & LIGHT) != 0 ? lightBytes(in) : old.block;
        }

        public int x() { return x; }
        public int y() { return y; }
        public int z() { return z; }
        public State state(int index) { return palette[ids == null ? 0 : ids[index]]; }
        public String biome(int index) {
            return biomes[biomes.length == 1 ? 0 : (index >> 10) << 4 | (index >> 4 & 12) | (index >> 2 & 3)];
        }
        public int light(int index) { return nibble(sky, index) << 4 | nibble(block, index); }

        private static int nibble(byte[] values, int index) {
            return values[values.length == 1 ? 0 : index >> 1] >> ((index & 1) << 2) & 15;
        }

        private static byte[] lightBytes(ReBit.Reader in) { return in.bytes(in.size(1) == 0 ? 1 : 2048); }

        private static String string(ReBit.Reader in, References.Decoder text) {
            String result = text.read(in);
            require(result != null);
            return result;
        }
    }

    public static PlayerSections read(PlayerSections previous, String encoded) {
        require(encoded != null && encoded.length() <= (MAX_BYTES + 2) / 3 * 4);
        return new PlayerSections(previous, new ReBit.Reader(Base64.getDecoder().decode(encoded), MAX_BYTES));
    }

    private PlayerSections(PlayerSections previous, ReBit.Reader in) {
        require(in.next() == VERSION);
        sequence = in.size(Integer.MAX_VALUE);
        require(sequence == (previous == null ? 0 : previous.sequence + 1));
        sky = in.size(1) != 0;
        reach = in.size(10 * PlayerSceneView.SCALE) / (float) PlayerSceneView.SCALE;
        int n = in.size(MAX_OPEN);
        var lids = new ArrayList<Position>(n);
        for (int i = 0; i < n; i++) lids.add(new Position(coordinate(in), coordinate(in), coordinate(in)));
        open = List.copyOf(lids);
        grid = previous == null ? new Section[512] : previous.grid.clone();
        var text = new References.Decoder(DICTIONARY, TEXT, DICTIONARY);
        int changes = 0;
        while (in.remaining() != 0) {
            require(++changes <= 2 * MAX_SECTIONS);
            int x = coordinate(in), y = coordinate(in), z = coordinate(in);
            int mask = in.next();
            int slot = slot(x, y, z);
            Section old = section(x, y, z);
            require(grid[slot] == old);
            if (mask == 0) {
                require(old != null);
                grid[slot] = null;
            } else grid[slot] = new Section(x, y, z, in, text, old, mask);
        }
        List<Section> entries = new ArrayList<>();
        for (Section section : grid) if (section != null) entries.add(section);
        require(entries.size() <= MAX_SECTIONS);
        sections = List.copyOf(entries);
    }

    public boolean sky() { return sky; }
    public float reach() { return reach; }
    public List<Section> sections() { return sections; }
    public List<Position> open() { return open; }

    public Section section(int x, int y, int z) {
        Section s = grid[slot(x, y, z)];
        return s != null && s.x == x && s.y == y && s.z == z ? s : null;
    }

    private static int slot(int x, int y, int z) { return (x & 7) << 6 | (y & 7) << 3 | (z & 7); }
    private static int coordinate(ReBit.Reader in) { return Math.toIntExact(in.signed()); }

    public static final class Writer {
        private final ReBit.Writer out = new ReBit.Writer(MAX_BYTES);
        private final References.Encoder text = new References.Encoder(DICTIONARY, TEXT);

        public Writer(int sequence, boolean sky, int reach, List<Position> open) {
            require(open.size() <= MAX_OPEN);
            out.octet(VERSION);
            out.number(sequence);
            out.octet(sky ? 1 : 0);
            out.number(reach);
            out.number(open.size());
            for (var lid : open) position(lid.x, lid.y, lid.z);
        }

        private void position(int x, int y, int z) {
            out.signed(x);
            out.signed(y);
            out.signed(z);
        }

        public void remove(int x, int y, int z) {
            position(x, y, z);
            out.octet(0);
        }

        public void section(int x, int y, int z, State[] palette, int bits, long[] words, String[] biomes, byte[] sky, byte[] block) {
            int mask = (palette != null ? PALETTE : 0) | (words != null ? BLOCKS : 0) | (biomes != null ? BIOMES : 0)
                    | (sky != null ? SKY : 0) | (block != null ? LIGHT : 0);
            require(mask != 0);
            position(x, y, z);
            out.octet(mask);
            if (palette != null) {
                out.number(palette.length);
                for (State state : palette) {
                    text.write(out, state.name);
                    out.octet(state.flags);
                    out.number(state.emission);
                    out.number(state.level + 1);
                }
            }
            if (words != null) {
                out.number(bits);
                for (long word : words) out.fixed64(word);
            }
            if (biomes != null) {
                out.octet(biomes.length == 1 ? 0 : 1);
                for (String biome : biomes) text.write(out, biome);
            }
            if (sky != null) light(sky);
            if (block != null) light(block);
        }

        private void light(byte[] levels) {
            out.octet(levels.length == 1 ? 0 : 1);
            out.bytes(levels);
        }

        public int size() { return out.size(); }
        public String finish() { return Base64.getEncoder().encodeToString(out.toByteArray()); }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Player Sections");
    }
}
