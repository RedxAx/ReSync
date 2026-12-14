package restudio.resync.modules;

import org.bukkit.HeightMap;
import org.bukkit.Material;
import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Content;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class TerrainRevision {
    private static final int MAGIC = 0x54524e01;
    static final int LINKED = 0x54524e02;
    private static final int PART = 0x54525302;
    private static final int GROUP = 6;
    private static final int MAX_DEPTH = 6;
    private static final int MAX_BRANCH = 12;
    private static final int MAX_GRAPH = 12 << 20;
    private static final int LIMIT = 1 << 20;
    private static final ThreadLocal<Encoder> ENCODER = ThreadLocal.withInitial(Encoder::new);
    private static final ThreadLocal<Dictionary> DICTIONARY = ThreadLocal.withInitial(Dictionary::new);
    private static final Parts PARTS = new Parts();
    private static final long[] SINGLE = {};
    static final int AIR = 1, TREE = 2, LEAVES = 4, OPAQUE = 8, COLLISION = 16, SOLID = 32, WATERLOGGED = 64, VARIANT = 128;
    static final byte[] DARK = {0}, FULL = {-1};

    record State(Material type, String key, String name, int emission, int defaultEmission, int level, int flags) {
        static final State EMPTY = new State(Material.AIR, "minecraft:air", "minecraft:air", 0, 0, -1, AIR);

        boolean air() { return (flags & AIR) != 0; }
        boolean tree() { return (flags & TREE) != 0; }
        boolean leaves() { return (flags & LEAVES) != 0; }
        boolean opaque() { return (flags & OPAQUE) != 0; }
        boolean collision() { return (flags & COLLISION) != 0; }
        boolean solid() { return (flags & SOLID) != 0; }
        boolean waterlogged() { return (flags & WATERLOGGED) != 0; }
        boolean variant() { return (flags & VARIANT) != 0; }
    }

    record Section(State[] palette, int bits, long[] words, String[] biomes, byte[] sky, byte[] block) {
        private static final int[] PER = new int[13], DIVISOR = new int[13];

        static {
            for (int i = 1; i < PER.length; i++) {
                PER[i] = 64 / i;
                DIVISOR[i] = ((1 << 20) + PER[i] - 1) / PER[i];
            }
        }

        int id(int index) {
            if (bits == 0) return 0;
            if (bits == 4) return (int) (words[index >> 4] >>> ((index & 15) << 2)) & 15;
            int word = index * DIVISOR[bits] >>> 20;
            return (int) (words[word] >>> ((index - word * PER[bits]) * bits)) & ((1 << bits) - 1);
        }

        State state(int index) { return palette[id(index)]; }

        static int nibble(byte[] data, int index) {
            return data[data.length == 1 ? 0 : index >> 1] >> ((index & 1) << 2) & 15;
        }

        int light(int index) { return nibble(sky, index) << 4 | nibble(block, index); }

        private boolean same(Section other, int side, boolean geometry) {
            if (this == other) return true;
            boolean samePalette = bits == other.bits && Arrays.equals(palette, other.palette);
            if (side < 0) {
                return samePalette && Arrays.equals(words, other.words) && (geometry || Arrays.equals(biomes, other.biomes)
                    && Arrays.equals(sky, other.sky) && Arrays.equals(block, other.block));
            }
            boolean compareState = !samePalette || words != other.words && bits != 0;
            boolean compareSky = !geometry && sky != other.sky;
            boolean compareBlock = !geometry && block != other.block;
            if (!compareState && !compareSky && !compareBlock) return true;
            int start = edgeIndex(side, 0), step = side < 2 ? 16 : 1;
            for (int base = start; base < 4096; base += 256) {
                for (int i = base; i < base + 16 * step; i += step) {
                    if (compareState && (samePalette ? id(i) != other.id(i) : !state(i).equals(other.state(i)))) return false;
                    if (compareSky && nibble(sky, i) != nibble(other.sky, i)) return false;
                    if (compareBlock && nibble(block, i) != nibble(other.block, i)) return false;
                }
            }
            return true;
        }

        static int length(int size, int bits) {
            return bits == 0 ? 0 : (size - 1) / (64 / bits) + 1;
        }

        static void put(long[] words, int bits, int index, int id) {
            int per = 64 / bits;
            words[index / per] |= (long) id << (index % per * bits);
        }
    }

    private static int edgeIndex(int side, int i) {
        return switch (side) {
            case 0 -> (i << 4) + 15;
            case 1 -> i << 4;
            case 2 -> 240 + i;
            default -> i;
        };
    }

    private static final class Group {
        private Content.Handle cached;
        private final Section[] decoded;

        Group() { decoded = null; }

        Group(Content value, Section[] decoded) {
            cached = new Content.Handle(value);
            this.decoded = decoded;
        }

        synchronized Content encode(Section[] sections, int start, boolean compact) {
            Content result = cached == null ? null : cached.content();
            if (result != null) return result;
            Encoder encoder = ENCODER.get();
            int end = Math.min(start + GROUP, sections.length);
            encoder.start(PART);
            encoder.out.number(end - start);
            encoder.sections(sections, start, end, -1, compact);
            while (encoder.out.size() < 65) encoder.out.octet(0);
            result = Content.owned(encoder.out.toByteArray());
            cached = new Content.Handle(result);
            return result;
        }
    }

    static final class Column {
        private final Section[] sections;
        private final short[] heights;
        private final int side;
        private final Group[] groups;
        private final int size;
        private Object counted;

        Column(Section[] sections, short[] heights, int side) {
            this(sections, heights, side, null);
        }

        Column(Section[] sections, short[] heights, int side, Column prior) {
            this(sections, heights, side, prior, null);
        }

        Column(Section[] sections, short[] heights, int side, Column prior, Group[] decoded) {
            this.sections = sections;
            this.heights = heights;
            this.side = side;
            groups = decoded != null ? decoded : side < 0 ? new Group[(sections.length + GROUP - 1) / GROUP] : null;
            if (groups != null && decoded == null) {
                for (int i = 0; i < groups.length; i++) {
                    int start = i * GROUP, end = Math.min(start + GROUP, sections.length);
                    boolean same = prior != null && prior.sections.length == sections.length;
                    for (int j = start; same && j < end; j++) same = sections[j] == prior.sections[j];
                    groups[i] = same ? prior.groups[i] : new Group();
                }
            }
            int bytes = 128 + heights.length * 2;
            for (Section section : sections) bytes += 160 + section.words.length * 8 + section.sky.length + section.block.length
                + section.palette.length * 16 + (section.biomes == null ? 0 : section.biomes.length * 8);
            size = bytes;
        }

        Section[] sections() { return sections; }
        short[] heights() { return heights; }
        int side() { return side; }
        int account(Object generation) {
            if (counted == generation) return 0;
            counted = generation;
            return size;
        }

        private boolean same(Column other, int edge, boolean geometry) {
            if (other == this) return true;
            if (other == null || sections.length != other.sections.length || side >= 0 || other.side >= 0) return false;
            if (heights != other.heights) {
                if (edge < 0) {
                    if (!Arrays.equals(heights, other.heights)) return false;
                } else for (int i = 0; i < 16; i++) {
                    int at = edgeIndex(edge, i);
                    if (heights[at] != other.heights[at] || heights[256 + at] != other.heights[256 + at]) return false;
                }
            }
            for (int i = 0; i < sections.length; i++) {
                if (!sections[i].same(other.sections[i], edge, geometry)) return false;
            }
            return true;
        }

        private int index(int x, int z) {
            if (side < 0) return (z & 15) << 4 | (x & 15);
            return side < 2 ? z & 15 : x & 15;
        }

        int cell(int x, int y, int z) {
            return (y & 15) * (side < 0 ? 256 : 16) + index(x, z);
        }

        int height(int x, int z, HeightMap map) {
            int layer = switch (map) {
                case WORLD_SURFACE -> 0;
                case OCEAN_FLOOR -> 1;
                case MOTION_BLOCKING_NO_LEAVES -> 2;
                default -> throw new IllegalArgumentException("Uncaptured Terrain Height");
            };
            return heights[layer * (side < 0 ? 256 : 16) + index(x, z)];
        }
    }

    static final class Edge {
        private volatile TerrainRevision source;
        private volatile short[] result;
        private final int depth, nodes, size;

        Edge(TerrainRevision source) {
            this.source = source;
            int levels = 1, count = 1, bytes = source.estimate;
            for (Edge seed : source.seeds) if (seed != null) {
                levels = Math.max(levels, seed.depth + 1);
                count += seed.nodes;
                bytes += seed.size;
            }
            boolean checkpoint = levels >= MAX_DEPTH || count > MAX_BRANCH || bytes > (MAX_GRAPH - LIMIT) / 4;
            depth = checkpoint ? 0 : levels;
            nodes = checkpoint ? 0 : count;
            size = checkpoint ? 0 : bytes;
        }

        Edge(short[] result) {
            this.result = result;
            depth = nodes = size = 0;
        }

        short[] resolve() {
            if (result != null) return result;
            var stack = new ArrayDeque<Edge>();
            stack.push(this);
            while (!stack.isEmpty()) {
                Edge edge = stack.peek();
                TerrainRevision value = edge.source;
                if (value != null && edge.result == null) {
                    for (Edge child : value.seeds) if (child != null && child.result == null) stack.push(child);
                    if (stack.peek() != edge) continue;
                    synchronized (edge) {
                        if (edge.result == null) edge.result = ChunkModule.boundary(value);
                        if (edge.depth == 0) edge.source = null;
                    }
                }
                stack.pop();
            }
            return result;
        }

        short[] known() { return result; }

        private boolean same(Edge other, int side) {
            if (this == other) return true;
            short[] a = result, b = other == null ? null : other.result;
            int start = (side ^ 1) * 16;
            return a != null && b != null && Arrays.equals(a, start, start + 16, b, start, start + 16);
        }
    }

    private static final Column[] NO_BORDERS = new Column[4];
    private static final Edge[] NO_SEEDS = new Edge[4];

    private final int x, z, minY, maxY;
    private final boolean skylight;
    private final Column center;
    private final Column[] borders;
    private final Edge[] seeds;
    private final Object token = new Object();
    private final int estimate;
    private WeakReference<byte[]> stored;
    private WeakReference<Bundle> linked;
    private byte[] projected;
    private Edge outgoing;
    private boolean restored;
    private Object counted;

    TerrainRevision(int x, int z, int minY, boolean skylight, Column center, Column[] borders, Edge[] seeds) {
        this.x = x;
        this.z = z;
        this.minY = minY;
        this.skylight = skylight;
        this.center = center;
        this.borders = borders;
        this.seeds = seeds;
        maxY = center == null ? minY : minY + center.sections.length * 16;
        int bytes = 4096;
        if (center != null) {
            for (var section : center.sections) bytes += 96 + section.words.length * 8 + section.sky.length + section.block.length + section.palette.length * 16;
            for (Column border : borders) if (border != null) bytes += center.sections.length * 320;
        }
        estimate = bytes;
    }

    static TerrainRevision camera(int x, int z, int minY, boolean skylight, Column center) {
        return new TerrainRevision(x, z, minY, skylight, center, NO_BORDERS, NO_SEEDS);
    }

    boolean sameCenter(TerrainRevision other) {
        return this == other || other != null && x == other.x && z == other.z && minY == other.minY && skylight == other.skylight
            && center != null && center.same(other.center, -1, false);
    }

    Object token() { return token; }
    int x() { return x; }
    int z() { return z; }
    int minY() { return minY; }
    int maxY() { return maxY; }
    boolean skylight() { return skylight; }
    int estimatedBytes() {
        if (center == null) return projected.length;
        int bytes = estimate;
        if (restored) for (Edge edge : seeds) if (edge != null) bytes += edge.size;
        return bytes;
    }
    boolean loaded(int side) { return borders[side] != null; }
    Column center() { return center; }
    Column border(int side) { return borders[side]; }

    long account(Object generation) {
        if (counted == generation) return 0;
        TerrainRevision current = this;
        ArrayDeque<TerrainRevision> more = null;
        long bytes = 0;
        do {
            if (current.counted != generation) {
                current.counted = generation;
                bytes += 768 + current.center.account(generation);
                for (Column border : current.borders) if (border != null) bytes += border.account(generation);
                for (int i = 0; i <= 4; i++) {
                    Edge edge = i == 4 ? current.outgoing : current.seeds[i];
                    TerrainRevision prior = edge == null ? null : edge.source;
                    if (prior == null || prior.counted == generation) continue;
                    if (more == null) more = new ArrayDeque<>();
                    more.push(prior);
                }
            }
            current = more == null ? null : more.poll();
        } while (current != null);
        return bytes;
    }

    Edge edge() {
        if (outgoing == null) outgoing = new Edge(this);
        return outgoing;
    }

    boolean matches(Column column, Column[] neighbors, Edge[] previous, boolean geometry) {
        for (int i = 0; i < 4; i++) {
            if (seeds[i] != previous[i] && (seeds[i] == null || !seeds[i].same(previous[i], i))) return false;
        }
        if (!center.same(column, -1, geometry)) return false;
        for (int i = 0; i < 4; i++) {
            if (borders[i] != neighbors[i] && (borders[i] == null || !borders[i].same(neighbors[i], i, geometry))) return false;
        }
        return true;
    }

    void reuseEdge(TerrainRevision previous) {
        Edge edge = previous.outgoing;
        if (edge != null && previous.matches(center, borders, seeds, true)) outgoing = edge;
    }

    short[][] seeds() {
        var result = new short[4][];
        for (int side = 0; side < 4; side++) if (seeds[side] != null) result[side] = seeds[side].resolve();
        return result;
    }

    Column column(int bx, int bz) {
        int dx = bx - (x << 4), dz = bz - (z << 4);
        if ((dx | dz) >= 0 && dx < 16 && dz < 16) return center;
        if (dz >= 0 && dz < 16 && (dx == -1 || dx == 16)) return borders[dx == -1 ? 0 : 1];
        if (dx >= 0 && dx < 16 && (dz == -1 || dz == 16)) return borders[dz == -1 ? 2 : 3];
        throw new IllegalArgumentException("Outside Terrain Revision");
    }

    int emptyFloor(int bx, int y, int bz) {
        Section[] sections = column(bx, bz).sections;
        int i = (y - minY) >> 4;
        while (i >= 0 && sections[i].palette.length == 1 && sections[i].palette[0].type == Material.AIR) i--;
        return Math.min(y, minY + ((i + 1) << 4));
    }

    State state(int bx, int y, int bz) {
        if (y < minY || y >= maxY) return State.EMPTY;
        Column column = column(bx, bz);
        return column.sections[(y - minY) >> 4].state(column.cell(bx, y, bz));
    }

    int light(int bx, int y, int bz) {
        if (y < minY || y >= maxY) return skylight && y >= maxY ? 240 : 0;
        Column column = column(bx, bz);
        return column.sections[(y - minY) >> 4].light(column.cell(bx, y, bz));
    }

    int height(int bx, int bz, HeightMap map) { return column(bx, bz).height(bx, bz, map); }

    String biome(int bx, int y, int bz) {
        String[] names = center.sections[(y - minY) >> 4].biomes;
        return names[names.length == 1 ? 0 : ((y & 15) >> 2) << 4 | ((bz & 15) >> 2) << 2 | ((bx & 15) >> 2)];
    }

    synchronized byte[] bytes() {
        if (projected == null) projected = ChunkModule.project(this);
        return projected;
    }

    static TerrainRevision projected(byte[] bytes) {
        ByteBuffer data = ByteBuffer.wrap(bytes);
        int x = data.getInt(), z = data.getInt();
        require(bytes.length >= 10 && valid(x) && valid(z));
        var revision = new TerrainRevision(x, z, 0, false, null, null, null);
        revision.projected = bytes;
        return revision;
    }

    static boolean frozen(byte[] data) {
        return data != null && data.length >= 4 && ByteBuffer.wrap(data).getInt() == MAGIC;
    }

    private static boolean valid(int value) { return value >= -1875000 && value < 1875000; }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Terrain Revision");
    }

    interface Sink {
        void put(Content value) throws IOException;
    }

    interface Source {
        Content get(Digest id) throws IOException;
    }

    record Bundle(Content root, List<Content> dependencies) {
        Content store(Sink sink) throws IOException {
            for (Content child : dependencies) sink.put(child);
            return root;
        }
    }

    Content store(Sink sink) throws IOException {
        return bundle().store(sink);
    }

    synchronized Bundle bundle() throws IOException {
        if (center == null) return new Bundle(Content.owned(projected), List.of());
        Bundle current = linked == null ? null : linked.get();
        if (current != null) return current;
        var children = new LinkedHashMap<Digest, Content>();
        Digest[] refs = new Digest[center.groups.length + 4];
        int n = 0;
        for (Group group : center.groups) {
            Content child = group.encode(center.sections, n * GROUP, !restored);
            refs[n++] = child.digest();
            children.putIfAbsent(child.digest(), child);
        }
        for (Edge edge : seeds) {
            if (edge == null) continue;
            if (edge.depth == 0) {
                edge.resolve();
                continue;
            }
            Bundle prior = edge.source.bundle();
            for (Content child : prior.dependencies) children.putIfAbsent(child.digest(), child);
            children.putIfAbsent(prior.root.digest(), prior.root);
            refs[n++] = prior.root.digest();
        }
        Encoder encoder = ENCODER.get();
        encoder.start(LINKED);
        ReBit.Writer out = encoder.out;
        out.octet(n);
        for (int i = 0; i < n; i++) refs[i].write(out);
        out.signed(x);
        out.signed(z);
        out.signed(minY);
        out.octet(skylight ? 1 : 0);
        out.number(center.sections.length);
        for (short level : center.heights) out.signed(level);
        for (int side = 0; side < 4; side++) {
            Column border = borders[side];
            Edge edge = seeds[side];
            out.octet(border == null ? 0 : edge == null ? 1 : edge.depth == 0 ? 2 : 3);
            if (border == null) continue;
            encoder.write(border, side, false);
            if (edge != null && edge.depth == 0) {
                short[] heights = edge.known();
                for (int i = 0; i < 16; i++) out.signed(heights[(side ^ 1) * 16 + i]);
            }
        }
        int bytes = out.size();
        for (Content child : children.values()) bytes += child.length();
        if (bytes > MAX_GRAPH) throw new IOException("Terrain Dependency Limit");
        current = new Bundle(Content.owned(out.toByteArray()), List.copyOf(children.values()));
        linked = new WeakReference<>(current);
        return current;
    }

    private static int magic(ReBit.Reader in) {
        return in.next() << 24 | in.next() << 16 | in.next() << 8 | in.next();
    }

    static boolean linked(Content value) {
        return value != null && value.length() >= 4 && magic(value.reader(value.length())) == LINKED;
    }

    static List<Digest> dependencies(Content value) throws IOException {
        if (!linked(value)) return List.of();
        try {
            ReBit.Reader in = value.reader(LIMIT);
            in.skip(4);
            return List.of(references(in));
        } catch (RuntimeException failure) {
            throw new IOException("Invalid Terrain Dependencies", failure);
        }
    }

    private static Digest[] references(ReBit.Reader in) {
        int count = in.next();
        require(count > 0 && count <= (256 + GROUP - 1) / GROUP + 4);
        Digest[] references = new Digest[count];
        for (int i = 0; i < count; i++) references[i] = Digest.read(in);
        return references;
    }

    static TerrainRevision restore(Content value, Source source) throws IOException {
        return new Decoder(source).restore(value);
    }

    private static final class Memo<T> {
        private final LinkedHashMap<Digest, WeakReference<T>> values = new LinkedHashMap<>(128, .75f, true);

        T get(Digest key) {
            WeakReference<T> ref = values.get(key);
            return ref == null ? null : ref.get();
        }

        void put(Digest key, T value) {
            values.put(key, new WeakReference<>(value));
            if (values.size() > 4096) values.pollFirstEntry();
        }
    }

    private static final class Parts {
        private record Part(Content content, Group group, int weight) {}

        private final LinkedHashMap<Digest, Part> values = new LinkedHashMap<>(128, .75f, true);
        private int bytes;

        synchronized Group get(Content content) {
            Part part = values.get(content.digest());
            if (part == null) return null;
            require(part.content.equals(content));
            return part.group;
        }

        synchronized Group put(Content content, Section[] sections) {
            Group existing = get(content);
            if (existing != null) return existing;
            Group group = new Group(content, sections);
            int weight = 256 + content.length() * 3;
            for (Section section : sections) weight += 160 + section.palette.length * 96 + section.biomes.length * 48;
            if (weight > LIMIT) return group;
            values.put(content.digest(), new Part(content, group, weight));
            bytes += weight;
            while (bytes > 4 * LIMIT || values.size() > 512) bytes -= values.pollFirstEntry().getValue().weight;
            return group;
        }
    }

    static final class Decoder {
        private final Source source;
        private final Memo<TerrainRevision> revisions = new Memo<>();

        Decoder(Source source) {
            this.source = source;
        }

        synchronized TerrainRevision restore(Content value) throws IOException {
            if (!linked(value)) {
                if (value.length() >= 4 && magic(value.reader(value.length())) == MAGIC) return TerrainRevision.restore(value);
                return TerrainRevision.restore(value.bytes());
            }
            try {
                TerrainRevision prior = revisions.get(value.digest());
                return prior != null ? prior : new Assembly(this).read(value, 1);
            } catch (RuntimeException failure) {
                throw new IOException("Invalid Linked Terrain", failure);
            }
        }
    }

    private static final class Assembly {
        private final Decoder decoder;
        private final Map<Digest, Content> inputs = new HashMap<>();
        private int bytes, nodes;

        Assembly(Decoder decoder) {
            this.decoder = decoder;
        }

        private Content fetch(Digest key) throws IOException {
            Content value = inputs.get(key);
            if (value != null) return value;
            value = decoder.source.get(key);
            if (value == null || !key.equals(value.digest())) throw new IOException("Missing Terrain Dependency");
            bytes += value.length();
            require(bytes <= MAX_GRAPH);
            if (linked(value)) require(++nodes <= 1 + 4 * MAX_BRANCH);
            inputs.put(key, value);
            return value;
        }

        private void account(Content value) throws IOException {
            for (Digest id : dependencies(value)) {
                if (inputs.containsKey(id)) continue;
                Content child = fetch(id);
                if (linked(child)) account(child);
            }
        }

        private Group group(Digest key, int count) throws IOException {
            Content part = fetch(key);
            Group existing = PARTS.get(part);
            if (existing != null) {
                require(existing.decoded.length == count);
                return existing;
            }
            ReBit.Reader in = part.reader(LIMIT);
            require(magic(in) == PART && in.size(GROUP) == count);
            Section[] sections = readSections(in, count, -1, new ArrayList<>(), new ArrayList<>());
            require(in.remaining() == 0 || part.length() == 65);
            while (in.remaining() > 0) require(in.next() == 0);
            return PARTS.put(part, sections);
        }

        private TerrainRevision read(Content value, int depth) throws IOException {
            require(depth <= MAX_DEPTH);
            if (depth == 1) {
                bytes = value.length();
                nodes = 1;
            } else {
                TerrainRevision cached = decoder.revisions.get(value.digest());
                if (cached != null) {
                    account(value);
                    return cached;
                }
            }
            ReBit.Reader in = value.reader(LIMIT);
            require(magic(in) == LINKED);
            Digest[] refs = references(in);
            int x = Math.toIntExact(in.signed()), z = Math.toIntExact(in.signed()), min = Math.toIntExact(in.signed());
            boolean sky = in.size(1) != 0;
            int count = in.size(256);
            require(valid(x) && valid(z) && count > 0 && min >= Short.MIN_VALUE + 1 && min <= Short.MAX_VALUE - count * 16 && (min & 15) == 0);
            Section[] sections = new Section[count];
            Group[] groups = new Group[(count + GROUP - 1) / GROUP];
            int next = 0;
            for (int i = 0; i < count; i += GROUP) {
                int n = Math.min(GROUP, count - i);
                Group group = group(refs[next], n);
                groups[next++] = group;
                System.arraycopy(group.decoded, 0, sections, i, n);
            }
            short[] levels = new short[768];
            for (int i = 0; i < levels.length; i++) levels[i] = height(in, min, count);
            Column[] borders = new Column[4];
            Edge[] seeds = new Edge[4];
            var states = new ArrayList<State>();
            var biomes = new ArrayList<String>();
            for (int side = 0; side < 4; side++) {
                int mode = in.size(3);
                if (mode == 0) continue;
                borders[side] = TerrainRevision.read(in, count, side, min, states, biomes);
                if (mode == 2) {
                    var seed = new short[64];
                    for (int i = 0; i < 16; i++) seed[(side ^ 1) * 16 + i] = height(in, min, count);
                    seeds[side] = new Edge(seed);
                } else if (mode == 3) {
                    Digest key = refs[next++];
                    TerrainRevision prior = read(fetch(key), depth + 1);
                    require(prior.x == x + (side == 0 ? -1 : side == 1 ? 1 : 0)
                        && prior.z == z + (side == 2 ? -1 : side == 3 ? 1 : 0)
                        && prior.minY == min && prior.center.sections.length == count && prior.skylight == sky);
                    seeds[side] = prior.edge();
                    require(seeds[side].depth > 0 && seeds[side].depth + depth <= MAX_DEPTH);
                }
            }
            require(in.remaining() == 0 && next == refs.length);
            var result = new TerrainRevision(x, z, min, sky, new Column(sections, levels, -1, null, groups), borders, seeds);
            result.restored = true;
            decoder.revisions.put(value.digest(), result);
            return result;
        }
    }

    synchronized byte[] freeze() {
        if (center == null) return projected;
        byte[] cached = stored == null ? null : stored.get();
        if (cached != null) return cached;
        Encoder encoder = ENCODER.get();
        ReBit.Writer out = encoder.out;
        out.reset();
        out.octet(MAGIC >>> 24);
        out.octet(MAGIC >>> 16 & 255);
        out.octet(MAGIC >>> 8 & 255);
        out.octet(MAGIC & 255);
        out.signed(x);
        out.signed(z);
        out.signed(minY);
        out.octet(skylight ? 1 : 0);
        out.number(center.sections.length);
        encoder.states.clear();
        encoder.biomes.clear();
        encoder.write(center, -1, !restored);
        for (int side = 0; side < 4; side++) {
            Column border = borders[side];
            out.octet(border == null ? 0 : 1);
            if (border == null) continue;
            encoder.write(border, side, false);
            short[] seed = seeds[side] == null ? null : seeds[side].resolve();
            out.octet(seed == null ? 0 : 1);
            if (seed != null) for (int i = 0; i < 16; i++) out.signed(seed[(side ^ 1) * 16 + i]);
        }
        byte[] encoded = out.toByteArray();
        stored = new WeakReference<>(encoded);
        return encoded;
    }

    private static void text(ReBit.Writer out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.number(bytes.length);
        out.bytes(bytes);
    }

    private static final class Dictionary {
        private final byte[] scratch = new byte[8192];
        private final byte[][] keys = new byte[2048][];
        private final String[] names = new String[keys.length];
        private final State[] states = new State[1024];

        String text(ReBit.Reader in) {
            int length = in.size(scratch.length);
            in.bytes(scratch, 0, length);
            int hash = 1, high = 0;
            for (int i = 0; i < length; i++) {
                int b = scratch[i];
                hash = 31 * hash + b;
                high |= b;
            }
            if (length > 256) {
                String value = new String(scratch, 0, length, high < 0 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
                if (high < 0) {
                    byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
                    require(encoded.length == length && Arrays.equals(scratch, 0, length, encoded, 0, length));
                }
                return value;
            }
            int slot = (hash ^ hash >>> 16) & (keys.length - 1);
            byte[] key = keys[slot];
            if (key != null && length == key.length && Arrays.equals(scratch, 0, length, key, 0, length)) return names[slot];
            String value = new String(scratch, 0, length, high < 0 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
            if (high < 0) {
                byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
                require(encoded.length == length && Arrays.equals(scratch, 0, length, encoded, 0, length));
            }
            keys[slot] = Arrays.copyOf(scratch, length);
            return names[slot] = value;
        }

        State state(ReBit.Reader in) {
            String type = text(in), key = text(in), name = text(in);
            int flags = in.next(), light = in.next();
            int level = Math.toIntExact(in.signed());
            require(level >= -1 && level <= 15);
            int hash = name.hashCode();
            int slot = (hash ^ hash >>> 16) & (states.length - 1);
            State state = states[slot];
            if (state != null && state.flags == flags && state.level == level && state.emission == (light >> 4) && state.defaultEmission == (light & 15)
                    && state.type.name().equals(type) && state.key.equals(key) && state.name.equals(name)) return state;
            state = new State(Material.valueOf(type), key, name, light >> 4, light & 15, level, flags);
            if (key.length() + name.length() <= 512) states[slot] = state;
            return state;
        }
    }

    private static final class Index {
        private Object[] keys = new Object[64];
        private int[] values = new int[64];
        private int size;

        int size() { return size; }

        void clear() {
            if (size == 0) return;
            Arrays.fill(keys, null);
            size = 0;
        }

        int putIfAbsent(Object key, int value) {
            if (size * 2 >= keys.length) grow();
            int mask = keys.length - 1;
            int hash = key.hashCode();
            for (int slot = (hash ^ (hash >>> 16)) & mask; ; slot = (slot + 1) & mask) {
                Object existing = keys[slot];
                if (existing == null) {
                    keys[slot] = key;
                    values[slot] = value;
                    size++;
                    return -1;
                }
                if (existing == key || existing.equals(key)) return values[slot];
            }
        }

        private void grow() {
            Object[] oldKeys = keys;
            int[] oldValues = values;
            int next = oldKeys.length << 1;
            keys = new Object[next];
            values = new int[next];
            int mask = next - 1;
            for (int i = 0; i < oldKeys.length; i++) {
                Object key = oldKeys[i];
                if (key == null) continue;
                int hash = key.hashCode();
                int slot = (hash ^ (hash >>> 16)) & mask;
                while (keys[slot] != null) slot = (slot + 1) & mask;
                keys[slot] = key;
                values[slot] = oldValues[i];
            }
        }
    }

    private static final class Encoder {
        final ReBit.Writer out = new ReBit.Writer(LIMIT);
        final ReBit.Writer description = new ReBit.Writer(LIMIT);
        final Index states = new Index();
        final Index biomes = new Index();
        final Map<State, byte[]> descriptions = new HashMap<>();
        final Strip[] strips = new Strip[512];
        final int[] remap = new int[4096];
        final byte[] indices = new byte[256], light = new byte[128];
        final ByteBuffer lanes = ByteBuffer.wrap(indices).order(ByteOrder.LITTLE_ENDIAN);

        Encoder() {}

        private void start(int magic) {
            out.reset();
            states.clear();
            biomes.clear();
            out.octet(magic >>> 24);
            out.octet(magic >>> 16 & 255);
            out.octet(magic >>> 8 & 255);
            out.octet(magic & 255);
        }

        private byte[] describe(State state) {
            byte[] data = descriptions.get(state);
            if (data != null) return data;
            description.reset();
            text(description, state.type.name());
            text(description, state.key);
            text(description, state.name);
            description.octet(state.flags);
            description.octet(state.emission << 4 | state.defaultEmission);
            description.signed(state.level);
            data = description.toByteArray();
            if (descriptions.size() >= 2048) descriptions.clear();
            descriptions.put(state, data);
            return data;
        }

        void write(Column column, int side, boolean compact) {
            boolean border = side >= 0 && column.side < 0;
            if (border) {
                for (int layer = 0; layer < 2; layer++) {
                    for (int i = 0; i < 16; i++) out.signed(column.heights[layer * 256 + edgeIndex(side, i)]);
                }
            } else for (short level : column.heights) out.signed(level);
            sections(column.sections, 0, column.sections.length, border ? side : -1, compact);
        }

        private void sections(Section[] sections, int start, int end, int side, boolean compact) {
            boolean border = side >= 0;
            for (int i = start; i < end; i++) {
                Section section = sections[i];
                if (border && (section.bits != 0 || section.sky.length != 1 || section.block.length != 1)) {
                    strip(section, side);
                    continue;
                }
                palette(section.palette, section.palette.length);
                if (compact && section.bits == 4 && section.palette.length <= 4) dense(section);
                else {
                    out.octet(section.bits);
                    for (long word : section.words) out.fixed64(word);
                }
                layer(out, section.sky);
                layer(out, section.block);
                if (border) continue;
                if (section.biomes == null) continue;
                out.octet(section.biomes.length);
                for (String biome : section.biomes) {
                    int next = biomes.size();
                    int id = biomes.putIfAbsent(biome, next);
                    out.number(id < 0 ? next : id);
                    if (id < 0) text(out, biome);
                }
            }
        }

        private void dense(Section section) {
            int bits = 32 - Integer.numberOfLeadingZeros(section.palette.length - 1);
            out.octet(bits);
            long[] words = section.words;
            if (bits == 1) {
                for (int i = 0; i < words.length; i += 4) {
                    out.fixed64(Long.compress(words[i], 0x1111111111111111L) | Long.compress(words[i + 1], 0x1111111111111111L) << 16
                        | Long.compress(words[i + 2], 0x1111111111111111L) << 32 | Long.compress(words[i + 3], 0x1111111111111111L) << 48);
                }
            } else if (bits == 2) {
                for (int i = 0; i < words.length; i += 2)
                    out.fixed64(Long.compress(words[i], 0x3333333333333333L) | Long.compress(words[i + 1], 0x3333333333333333L) << 32);
            }
        }

        private void palette(State[] values, int count) {
            out.number(count);
            for (int i = 0; i < count; i++) {
                State state = values[i];
                int next = states.size();
                int id = states.putIfAbsent(state, next);
                out.number(id < 0 ? next : id);
                if (id < 0) out.bytes(describe(state));
            }
        }

        private static final class Strip {
            WeakReference<Section> source;
            int side, count;
            State[] palette = new State[8];
            final ByteBuffer data = ByteBuffer.allocate(1 + 256 + 2 * 129).order(ByteOrder.LITTLE_ENDIAN);
        }

        private void strip(Section section, int side) {
            int slot = (System.identityHashCode(section) + 487 * side) & (strips.length - 1);
            Strip strip = strips[slot];
            if (strip == null) strips[slot] = strip = new Strip();
            if (strip.source == null || strip.side != side || !strip.source.refersTo(section)) {
                strip.source = null;
                strip.side = side;
                pack(section, strip);
                strip.source = new WeakReference<>(section);
            }
            palette(strip.palette, strip.count);
            out.bytes(strip.data.array(), 0, strip.data.position());
        }

        private int four(Section section, Strip strip) {
            int side = strip.side;
            long[] words = section.words;
            int shift = side == 0 ? 60 : 0;
            int row = side == 2 ? 15 : 0;
            int seen = 0, count = 0;
            if (strip.palette.length < section.palette.length) strip.palette = new State[16];
            for (int y = 0; y < 256; y += 16) {
                long line = words[y + row];
                for (int j = 0; j < 16; j++) {
                    int id = (int) (side < 2 ? words[y + j] >>> shift : line >>> (j << 2)) & 15;
                    if ((seen & 1 << id) == 0) {
                        seen |= 1 << id;
                        strip.palette[count] = section.palette[id];
                        remap[id] = count++;
                    }
                    indices[y + j] = (byte) remap[id];
                }
            }
            return count;
        }

        private int collect(Section section, Strip strip) {
            if (section.bits == 0) {
                strip.palette[0] = section.palette[0];
                return 1;
            }
            if (section.bits == 4) return four(section, strip);
            int side = strip.side;
            Arrays.fill(remap, 0, section.palette.length, -1);
            int n = 0;
            int start = edgeIndex(side, 0), step = side < 2 ? 16 : 1;
            for (int i = 0; i < 256; i++) {
                int id = section.id(start + ((i >> 4) << 8) + (i & 15) * step);
                int local = remap[id];
                if (local < 0) {
                    if (n == strip.palette.length) strip.palette = Arrays.copyOf(strip.palette, n * 2);
                    strip.palette[n] = section.palette[id];
                    local = remap[id] = n++;
                }
                indices[i] = (byte) local;
            }
            return n;
        }

        private void pack(Section section, Strip strip) {
            int side = strip.side;
            int n = collect(section, strip);
            if (n < strip.count) Arrays.fill(strip.palette, n, strip.count, null);
            strip.count = n;
            int bits = 32 - Integer.numberOfLeadingZeros(n - 1);
            ByteBuffer packed = strip.data.clear();
            packed.put((byte) bits);
            if (bits == 1) {
                for (int i = 0; i < 256; i += 8) packed.put((byte) Long.compress(lanes.getLong(i), 0x0101010101010101L));
            } else if (bits == 2) {
                for (int i = 0; i < 256; i += 8) packed.putShort((short) Long.compress(lanes.getLong(i), 0x0303030303030303L));
            } else if (bits == 4) {
                for (int i = 0; i < 256; i += 8) packed.putInt((int) Long.compress(lanes.getLong(i), 0x0f0f0f0f0f0f0f0fL));
            } else if (bits == 8) packed.put(indices);
            else if (bits != 0) {
                int per = 64 / bits;
                for (int i = 0; i < 256;) {
                    long word = 0;
                    for (int j = 0; j < per && i < 256; j++, i++) word |= (indices[i] & 255L) << (j * bits);
                    packed.putLong(word);
                }
            }
            edgeLight(packed, section.sky, side);
            edgeLight(packed, section.block, side);
        }

        private static void layer(ReBit.Writer writer, byte[] values) {
            writer.octet(values.length == 1 ? 0 : 1);
            writer.bytes(values);
        }

        private void edgeLight(ByteBuffer packed, byte[] values, int side) {
            if (values.length == 1) {
                packed.put((byte) 0).put(values[0]);
                return;
            }
            int start = edgeIndex(side, 0) >> 1;
            if (side >= 2) {
                for (int row = 0; row < 16; row++) System.arraycopy(values, row * 128 + start, light, row * 8, 8);
            } else {
                int shift = side == 0 ? 4 : 0;
                for (int i = 0; i < light.length; i++) {
                    int index = start + i * 16;
                    light[i] = (byte) ((values[index] >> shift & 15) | (values[index + 8] >> shift << 4));
                }
            }
            if (Arrays.equals(light, 0, 127, light, 1, 128)) {
                packed.put((byte) 0).put(light[0]);
            } else packed.put((byte) 1).put(light);
        }
    }

    static TerrainRevision restore(RetraceStore.Content value) throws IOException {
        try {
            return decode(value.reader(LIMIT));
        } catch (RuntimeException failure) {
            throw new IOException("Invalid Terrain Revision", failure);
        }
    }

    static TerrainRevision restore(byte[] data) throws IOException {
        try {
            if (!frozen(data)) return projected(data);
            TerrainRevision result = decode(new ReBit.Reader(data, LIMIT));
            result.stored = new WeakReference<>(data);
            return result;
        } catch (RuntimeException failure) {
            throw new IOException("Invalid Terrain Revision", failure);
        }
    }

    private static TerrainRevision decode(ReBit.Reader in) {
        require(magic(in) == MAGIC);
        int x = Math.toIntExact(in.signed()), z = Math.toIntExact(in.signed()), min = Math.toIntExact(in.signed());
        boolean skylight = in.size(1) != 0;
        int count = in.size(256);
        require(valid(x) && valid(z) && count > 0 && min >= Short.MIN_VALUE + 1 && min <= Short.MAX_VALUE - count * 16 && (min & 15) == 0);
        var states = new ArrayList<State>();
        var biomes = new ArrayList<String>();
        Column center = read(in, count, -1, min, states, biomes);
        Column[] borders = new Column[4];
        Edge[] seeds = new Edge[4];
        for (int side = 0; side < 4; side++) {
            if (in.size(1) == 0) continue;
            borders[side] = read(in, count, side, min, states, biomes);
            if (in.size(1) != 0) {
                var seed = new short[64];
                for (int i = 0; i < 16; i++) seed[(side ^ 1) * 16 + i] = height(in, min, count);
                seeds[side] = new Edge(seed);
            }
        }
        require(in.remaining() == 0);
        var result = new TerrainRevision(x, z, min, skylight, center, borders, seeds);
        result.restored = true;
        return result;
    }

    private static short height(ReBit.Reader in, int min, int count) {
        long value = in.signed();
        require(value >= min - 1 && value < min + count * 16);
        return (short) value;
    }

    private static Column read(ReBit.Reader in, int count, int side, int min, ArrayList<State> states, ArrayList<String> biomes) {
        var heights = new short[side < 0 ? 768 : 32];
        for (int i = 0; i < heights.length; i++) heights[i] = height(in, min, count);
        return new Column(readSections(in, count, side, states, biomes), heights, side);
    }

    private static void checkIds(long[] words, int size, int bits, int count) {
        if (bits == 1) {
            for (long word : words) require(word == 0);
            return;
        }
        if (bits == 4 || bits == 2) {
            long lanes = bits == 4 ? 0x0101010101010101L : 0x1111111111111111L;
            long mask = lanes * ((1 << bits) - 1);
            long bias = lanes * ((1 << bits) - count);
            long overflow = lanes << bits;
            for (long word : words) {
                long even = (word & mask) + bias;
                long odd = ((word >>> bits) & mask) + bias;
                require(((even | odd) & overflow) == 0);
            }
            return;
        }
        int per = 64 / bits, mask = (1 << bits) - 1;
        for (long word : words) {
            int ids = Math.min(size, per);
            for (int j = 0; j < ids && word != 0; j++, word >>>= bits) require(((int) word & mask) < count);
            size -= ids;
        }
    }

    private static byte[] layer(ReBit.Reader in, int size) {
        if (in.size(1) != 0) return in.bytes(size >> 1);
        int value = in.next();
        return value == 0 ? DARK : value == 255 ? FULL : new byte[]{(byte) value};
    }

    private static Section[] readSections(ReBit.Reader in, int count, int side, ArrayList<State> states, ArrayList<String> biomes) {
        int size = side < 0 ? 4096 : 256;
        Dictionary dictionary = DICTIONARY.get();
        var sections = new Section[count];
        for (int i = 0; i < count; i++) {
            State[] palette = new State[in.size(4096)];
            require(palette.length > 0);
            for (int j = 0; j < palette.length; j++) {
                int id = in.size(states.size());
                if (id == states.size()) states.add(dictionary.state(in));
                palette[j] = states.get(id);
            }
            int bits = in.size(12);
            require(palette.length <= 1 << bits);
            long[] words = bits == 0 ? SINGLE : new long[Section.length(size, bits)];
            for (int j = 0; j < words.length; j++) words[j] = in.fixed64();
            byte[] sky = layer(in, size);
            byte[] block = layer(in, size);
            String[] climate = null;
            if (side < 0) {
                int length = in.size(64);
                require(length == 1 || length == 64);
                climate = new String[length];
                for (int j = 0; j < length; j++) {
                    int id = in.size(biomes.size());
                    if (id == biomes.size()) biomes.add(dictionary.text(in));
                    climate[j] = biomes.get(id);
                }
            }
            sections[i] = new Section(palette, bits, words, climate, sky, block);
            if (palette.length < (1 << bits)) checkIds(words, size, bits, palette.length);
        }
        return sections;
    }
}
