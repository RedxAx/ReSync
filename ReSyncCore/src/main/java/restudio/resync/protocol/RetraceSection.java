package restudio.resync.protocol;

import restudio.rescreen.rebit.BitPacking;
import restudio.rescreen.rebit.ReBit;
import restudio.rescreen.rebit.References;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

public final class RetraceSection {
    public static final int CELLS = 4096;
    public static final int MAX_BYTES = 2 << 20;
    private static final int LIGHT_BYTES = CELLS / 2;
    private static final int BIOME_CELLS = 64;
    private static final int TEXT = 4096;
    private static final byte LIGHT_ARRAY = -2;
    private static final byte LIGHT_NONE = -1;
    private static final byte[] NO_LIGHT = new byte[0];

    private final List<String> blocks;
    private final byte[] stateBytes;
    private final short[] stateShorts;
    private final byte blockLightUniform;
    private final byte[] blockLightPacked;
    private final byte skyLightUniform;
    private final byte[] skyLightPacked;
    private final List<String> biomes;
    private final byte[] biomeQuarter;
    private final byte[] biomeBytes;
    private final short[] biomeShorts;
    private final List<Provider> providers;
    private final List<Tile> tiles;

    public record Provider(int index, String provider, String kind, String externalId, String variant) {
        public Provider {
            require(index >= 0 && index < CELLS);
            References.check(provider, TEXT);
            References.check(kind, TEXT);
            References.check(externalId, TEXT);
            if (!variant.isEmpty()) References.check(variant, TEXT);
        }
    }

    public record Tile(int index, String kind, String state) {
        public Tile {
            require(index >= 0 && index < CELLS);
            require(switch (kind) {
                case "sign", "chest", "skull", "banner", "furnace" -> true;
                default -> false;
            });
            References.check(state, TEXT);
        }
    }

    public RetraceSection(List<String> blocks, int[] states, byte[] blockLight, byte[] skyLight, List<String> biomes,
                          int[] biomeIndices, List<Provider> providers) {
        this(blocks, states, blockLight, skyLight, biomes, biomeIndices, providers, List.of());
    }

    public RetraceSection(List<String> blocks, int[] states, byte[] blockLight, byte[] skyLight, List<String> biomes,
                          int[] biomeIndices, List<Provider> providers, List<Tile> tiles) {
        this.blocks = palette(blocks);
        this.biomes = palette(biomes);
        int blockCount = this.blocks.size();
        require(states != null && states.length == CELLS);
        if (blockCount == 1) {
            for (int value : states) require(value == 0);
            this.stateBytes = null;
            this.stateShorts = null;
        } else if (blockCount <= 256) {
            byte[] compact = new byte[CELLS];
            for (int i = 0; i < CELLS; i++) {
                int value = states[i];
                require(value >= 0 && value < blockCount);
                compact[i] = (byte) value;
            }
            this.stateBytes = compact;
            this.stateShorts = null;
        } else {
            short[] compact = new short[CELLS];
            for (int i = 0; i < CELLS; i++) {
                int value = states[i];
                require(value >= 0 && value < blockCount);
                compact[i] = (short) value;
            }
            this.stateBytes = null;
            this.stateShorts = compact;
        }

        int biomeCount = this.biomes.size();
        require(biomeIndices != null && biomeIndices.length == CELLS);
        if (biomeCount == 1) {
            for (int value : biomeIndices) require(value == 0);
            this.biomeQuarter = null;
            this.biomeBytes = null;
            this.biomeShorts = null;
        } else if (biomeCount <= 256) {
            byte[] quarter = tryQuarterBiomes(biomeIndices, biomeCount);
            if (quarter != null) {
                this.biomeQuarter = quarter;
                this.biomeBytes = null;
            } else {
                byte[] compact = new byte[CELLS];
                for (int i = 0; i < CELLS; i++) {
                    int value = biomeIndices[i];
                    require(value >= 0 && value < biomeCount);
                    compact[i] = (byte) value;
                }
                this.biomeQuarter = null;
                this.biomeBytes = compact;
            }
            this.biomeShorts = null;
        } else {
            short[] compact = new short[CELLS];
            for (int i = 0; i < CELLS; i++) {
                int value = biomeIndices[i];
                require(value >= 0 && value < biomeCount);
                compact[i] = (short) value;
            }
            this.biomeQuarter = null;
            this.biomeBytes = null;
            this.biomeShorts = compact;
        }

        byte[] packedBlock = packValidatedLight(blockLight);
        this.blockLightUniform = lightUniformOf(blockLight, packedBlock);
        this.blockLightPacked = packedBlock;

        byte[] packedSky = packValidatedLight(skyLight);
        this.skyLightUniform = lightUniformOf(skyLight, packedSky);
        this.skyLightPacked = packedSky;

        this.providers = checkedProviders(providers);
        this.tiles = checkedTiles(tiles);
    }

    private RetraceSection(List<String> blocks, byte[] stateBytes, short[] stateShorts,
                           byte blockLightUniform, byte[] blockLightPacked,
                           byte skyLightUniform, byte[] skyLightPacked,
                           List<String> biomes, byte[] biomeQuarter, byte[] biomeBytes, short[] biomeShorts,
                           List<Provider> providers, List<Tile> tiles) {
        this.blocks = blocks;
        this.stateBytes = stateBytes;
        this.stateShorts = stateShorts;
        this.blockLightUniform = blockLightUniform;
        this.blockLightPacked = blockLightPacked;
        this.skyLightUniform = skyLightUniform;
        this.skyLightPacked = skyLightPacked;
        this.biomes = biomes;
        this.biomeQuarter = biomeQuarter;
        this.biomeBytes = biomeBytes;
        this.biomeShorts = biomeShorts;
        this.providers = providers;
        this.tiles = tiles;
    }

    private static List<Provider> checkedProviders(List<Provider> providers) {
        require(providers != null && providers.size() <= CELLS);
        List<Provider> copy = List.copyOf(providers);
        if (copy.size() > 1) {
            long[] seen = new long[CELLS / 64];
            for (Provider provider : copy) mark(seen, provider.index);
        }
        return copy;
    }

    private static List<Tile> checkedTiles(List<Tile> tiles) {
        require(tiles != null && tiles.size() <= CELLS);
        List<Tile> copy = List.copyOf(tiles);
        if (copy.size() > 1) {
            long[] seen = new long[CELLS / 64];
            for (Tile tile : copy) mark(seen, tile.index);
        }
        return copy;
    }

    private static void mark(long[] seen, int index) {
        int word = index >>> 6;
        long bit = 1L << (index & 63);
        require((seen[word] & bit) == 0);
        seen[word] |= bit;
    }

    private static int quarterIndex(int index) {
        return ((index >>> 10) << 4) | (((index >>> 6) & 3) << 2) | ((index >>> 2) & 3);
    }

    private static byte[] tryQuarterBiomes(int[] values, int count) {
        byte[] quarter = new byte[BIOME_CELLS];
        boolean uniform = true;
        for (int i = 0; i < CELLS; i++) {
            int value = values[i];
            require(value >= 0 && value < count);
            if (uniform) {
                int q = quarterIndex(i);
                if ((i & 0x333) == 0) {
                    quarter[q] = (byte) value;
                } else if ((quarter[q] & 255) != value) {
                    uniform = false;
                }
            }
        }
        return uniform ? quarter : null;
    }

    private static byte[] tryQuarterBiomes(byte[] values) {
        byte[] quarter = new byte[BIOME_CELLS];
        for (int i = 0; i < CELLS; i++) {
            int q = quarterIndex(i);
            byte value = values[i];
            if ((i & 0x333) == 0) {
                quarter[q] = value;
            } else if (quarter[q] != value) {
                return null;
            }
        }
        return quarter;
    }

    private static byte[] packValidatedLight(byte[] values) {
        require(values != null && (values.length == 0 || values.length == CELLS));
        if (values.length == 0) return null;
        byte first = values[0];
        require(first >= 0 && first <= 15);
        boolean uniform = true;
        for (int i = 1; i < CELLS; i++) {
            byte v = values[i];
            require(v >= 0 && v <= 15);
            if (v != first) uniform = false;
        }
        if (uniform) return null;
        byte[] packed = new byte[LIGHT_BYTES];
        for (int i = 0; i < CELLS; i += 2) {
            packed[i >>> 1] = (byte) (values[i] | (values[i + 1] << 4));
        }
        return packed;
    }

    private static byte lightUniformOf(byte[] values, byte[] packed) {
        if (values.length == 0) return LIGHT_NONE;
        return packed != null ? LIGHT_ARRAY : values[0];
    }

    public List<String> blocks() { return blocks; }
    public List<String> biomes() { return biomes; }
    public List<Provider> providers() { return providers; }
    public List<Tile> tiles() { return tiles; }

    public int[] states() {
        int[] out = new int[CELLS];
        if (stateBytes != null) {
            for (int i = 0; i < CELLS; i++) out[i] = stateBytes[i] & 255;
        } else if (stateShorts != null) {
            for (int i = 0; i < CELLS; i++) out[i] = stateShorts[i] & 65535;
        }
        return out;
    }

    public int[] biomeIndices() {
        int[] out = new int[CELLS];
        if (biomeQuarter != null) {
            for (int i = 0; i < CELLS; i++) out[i] = biomeQuarter[quarterIndex(i)] & 255;
        } else if (biomeBytes != null) {
            for (int i = 0; i < CELLS; i++) out[i] = biomeBytes[i] & 255;
        } else if (biomeShorts != null) {
            for (int i = 0; i < CELLS; i++) out[i] = biomeShorts[i] & 65535;
        }
        return out;
    }

    public byte[] blockLight() { return unpackLight(blockLightUniform, blockLightPacked); }
    public byte[] skyLight() { return unpackLight(skyLightUniform, skyLightPacked); }

    private static byte[] unpackLight(byte uniform, byte[] packed) {
        if (uniform == LIGHT_NONE) return NO_LIGHT.clone();
        byte[] out = new byte[CELLS];
        if (uniform >= 0) {
            Arrays.fill(out, uniform);
            return out;
        }
        for (int i = 0; i < LIGHT_BYTES; i++) {
            int pair = packed[i] & 255;
            out[i << 1] = (byte) (pair & 15);
            out[(i << 1) | 1] = (byte) (pair >>> 4);
        }
        return out;
    }

    public int blockIndex(int index) {
        if (stateBytes != null) return stateBytes[index] & 255;
        if (stateShorts != null) return stateShorts[index] & 65535;
        return 0;
    }

    public int biomeIndex(int index) {
        if (biomeQuarter != null) return biomeQuarter[quarterIndex(index)] & 255;
        if (biomeBytes != null) return biomeBytes[index] & 255;
        if (biomeShorts != null) return biomeShorts[index] & 65535;
        return 0;
    }

    public String block(int index) { return blocks.get(blockIndex(index)); }
    public String biome(int index) { return biomes.get(biomeIndex(index)); }

    public int blockLight(int index) {
        if (blockLightUniform == LIGHT_NONE) return -1;
        if (blockLightUniform >= 0) return blockLightUniform;
        int pair = blockLightPacked[index >>> 1] & 255;
        return (index & 1) == 0 ? pair & 15 : pair >>> 4;
    }

    public int skyLight(int index) {
        if (skyLightUniform == LIGHT_NONE) return -1;
        if (skyLightUniform >= 0) return skyLightUniform;
        int pair = skyLightPacked[index >>> 1] & 255;
        return (index & 1) == 0 ? pair & 15 : pair >>> 4;
    }

    public RetraceSection withLight(byte[] blockLight, byte[] skyLight) {
        byte[] packedBlock = packValidatedLight(blockLight);
        byte[] packedSky = packValidatedLight(skyLight);
        return new RetraceSection(blocks, stateBytes, stateShorts,
            lightUniformOf(blockLight, packedBlock), packedBlock,
            lightUniformOf(skyLight, packedSky), packedSky,
            biomes, biomeQuarter, biomeBytes, biomeShorts, providers, tiles);
    }

    public RetraceSection withAppearance(List<Provider> providers, List<Tile> tiles) {
        return new RetraceSection(blocks, stateBytes, stateShorts,
            blockLightUniform, blockLightPacked, skyLightUniform, skyLightPacked,
            biomes, biomeQuarter, biomeBytes, biomeShorts, checkedProviders(providers), checkedTiles(tiles));
    }

    public RetraceSection withLightAndAppearance(byte[] blockLight, byte[] skyLight, List<Provider> providers, List<Tile> tiles) {
        byte[] packedBlock = packValidatedLight(blockLight);
        byte[] packedSky = packValidatedLight(skyLight);
        return new RetraceSection(blocks, stateBytes, stateShorts,
            lightUniformOf(blockLight, packedBlock), packedBlock,
            lightUniformOf(skyLight, packedSky), packedSky,
            biomes, biomeQuarter, biomeBytes, biomeShorts, checkedProviders(providers), checkedTiles(tiles));
    }

    public boolean sameBlocks(RetraceSection other) {
        if (this == other) return true;
        if (!blocks.equals(other.blocks)) return false;
        if (stateBytes != null) return Arrays.equals(stateBytes, other.stateBytes);
        if (stateShorts != null) return Arrays.equals(stateShorts, other.stateShorts);
        return other.stateBytes == null && other.stateShorts == null;
    }

    public boolean sameBiomes(RetraceSection other) {
        if (this == other) return true;
        if (!biomes.equals(other.biomes)) return false;
        if (biomeQuarter != null && other.biomeQuarter != null) return Arrays.equals(biomeQuarter, other.biomeQuarter);
        if (biomeBytes != null && other.biomeBytes != null) return Arrays.equals(biomeBytes, other.biomeBytes);
        if (biomeShorts != null && other.biomeShorts != null) return Arrays.equals(biomeShorts, other.biomeShorts);
        if (biomeQuarter == null && biomeBytes == null && biomeShorts == null) {
            return other.biomeQuarter == null && other.biomeBytes == null && other.biomeShorts == null;
        }
        return false;
    }

    public boolean sameLight(RetraceSection other) {
        if (this == other) return true;
        return sameLightLayer(blockLightUniform, blockLightPacked, other.blockLightUniform, other.blockLightPacked)
            && sameLightLayer(skyLightUniform, skyLightPacked, other.skyLightUniform, other.skyLightPacked);
    }

    private static boolean sameLightLayer(byte u1, byte[] p1, byte u2, byte[] p2) {
        if (u1 != u2) return false;
        return u1 != LIGHT_ARRAY || Arrays.equals(p1, p2);
    }

    public void packLight(byte[] target) {
        if (blockLightUniform == LIGHT_NONE || skyLightUniform == LIGHT_NONE) {
            throw new IllegalStateException("Section Light Missing");
        }
        if (blockLightUniform >= 0 && skyLightUniform >= 0) {
            Arrays.fill(target, (byte) (blockLightUniform | (skyLightUniform << 4)));
            return;
        }
        for (int i = 0; i < CELLS; i++) {
            int b = blockLightUniform >= 0 ? blockLightUniform
                : ((blockLightPacked[i >>> 1] & 255) >>> ((i & 1) << 2)) & 15;
            int s = skyLightUniform >= 0 ? skyLightUniform
                : ((skyLightPacked[i >>> 1] & 255) >>> ((i & 1) << 2)) & 15;
            target[i] = (byte) (b | (s << 4));
        }
    }

    public boolean matches(List<String> otherBlocks, int[] otherStates, byte[] otherBlockLight, byte[] otherSkyLight,
                           List<String> otherBiomes, int[] otherBiomeIndices, List<Provider> otherProviders, List<Tile> otherTiles) {
        if (!blocks.equals(otherBlocks) || !biomes.equals(otherBiomes)
            || !providers.equals(otherProviders) || !tiles.equals(otherTiles)) return false;
        if (otherStates == null || otherStates.length != CELLS || otherBiomeIndices == null || otherBiomeIndices.length != CELLS) return false;
        for (int i = 0; i < CELLS; i++) {
            if (blockIndex(i) != otherStates[i]) return false;
        }
        for (int i = 0; i < CELLS; i++) {
            if (biomeIndex(i) != otherBiomeIndices[i]) return false;
        }
        return matchesLight(blockLightUniform, blockLightPacked, otherBlockLight)
            && matchesLight(skyLightUniform, skyLightPacked, otherSkyLight);
    }

    private static boolean matchesLight(byte uniform, byte[] packed, byte[] other) {
        if (other == null) return false;
        if (uniform == LIGHT_NONE) return other.length == 0;
        if (other.length != CELLS) return false;
        if (uniform >= 0) {
            for (int i = 0; i < CELLS; i++) {
                if (other[i] != uniform) return false;
            }
            return true;
        }
        for (int i = 0; i < LIGHT_BYTES; i++) {
            int pair = packed[i] & 255;
            if (other[i << 1] != (pair & 15) || other[(i << 1) | 1] != (pair >>> 4)) return false;
        }
        return true;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Historical Section");
    }

    private static List<String> palette(List<String> values) {
        require(values != null);
        int size = values.size();
        require(size > 0 && size <= CELLS);
        values = List.copyOf(values);
        for (int i = 0; i < size; i++) References.check(values.get(i), TEXT);
        if (size <= 8) {
            for (int i = 0; i < size; i++) {
                String value = values.get(i);
                for (int j = i + 1; j < size; j++) require(!value.equals(values.get(j)));
            }
        } else {
            require(new HashSet<>(values).size() == size);
        }
        return values;
    }

    public byte[] encode() { return encode(true, true); }

    public byte[] raw() { return encode(false, true); }

    public byte[] rawWithoutLight() { return encode(false, false); }

    private byte[] encode(boolean compress, boolean includeLight) {
        var out = new ReBit.Writer(MAX_BYTES - 8);
        writeBlockPalette(out);
        writeBiomePalette(out);
        writeLight(out, includeLight ? blockLightUniform : LIGHT_NONE, includeLight ? blockLightPacked : null);
        writeLight(out, includeLight ? skyLightUniform : LIGHT_NONE, includeLight ? skyLightPacked : null);
        out.number(providers.size());
        for (Provider p : providers) {
            out.number(p.index);
            text(out, p.provider);
            text(out, p.kind);
            text(out, p.externalId);
            text(out, p.variant);
        }
        if (!tiles.isEmpty()) {
            out.number(tiles.size());
            for (Tile tile : tiles) {
                out.number(tile.index);
                text(out, tile.kind);
                text(out, tile.state);
            }
        }
        byte[] raw = out.toByteArray();
        byte[] compressed = compress ? ReSyncCompression.deflate().compress(raw) : raw;
        boolean smaller = compressed.length < raw.length;
        var header = new ReBit.Writer(MAX_BYTES);
        header.octet(tiles.isEmpty() ? 1 : 2);
        header.octet(smaller ? 1 : 0);
        header.number(raw.length);
        return header.withSuffix(smaller ? compressed : raw);
    }

    public static RetraceSection decode(byte[] payload) {
        var header = new ReBit.Reader(payload, MAX_BYTES);
        int version = header.next();
        require(version == 1 || version == 2);
        boolean compressed = header.size(1) == 1;
        int length = header.size(MAX_BYTES - 8);
        byte[] body = header.bytes(header.remaining());
        if (compressed) body = ReSyncCompression.deflate().decompress(body, length);
        require(body.length == length);
        var in = new ReBit.Reader(body, length);
        List<String> blocks = palette(readPalette(in));
        byte[] stateBytes = null;
        short[] stateShorts = null;
        int blockCount = blocks.size();
        if (blockCount == 1) {
            readZeroIndices(in);
        } else if (blockCount <= 256) {
            stateBytes = readByteIndices(in, blockCount);
        } else {
            stateShorts = readShortIndices(in, blockCount);
        }
        List<String> biomes = palette(readPalette(in));
        byte[] biomeQuarter = null;
        byte[] biomeBytes = null;
        short[] biomeShorts = null;
        int biomeCount = biomes.size();
        if (biomeCount == 1) {
            readZeroIndices(in);
        } else if (biomeCount <= 256) {
            byte[] decodedBiomes = readByteIndices(in, biomeCount);
            byte[] quarter = tryQuarterBiomes(decodedBiomes);
            if (quarter != null) {
                biomeQuarter = quarter;
            } else {
                biomeBytes = decodedBiomes;
            }
        } else {
            biomeShorts = readShortIndices(in, biomeCount);
        }
        LightLayer block = readLightLayer(in);
        LightLayer sky = readLightLayer(in);
        int count = in.size(CELLS);
        List<Provider> providers = new ArrayList<>(count);
        for (int i = 0; i < count; i++) providers.add(new Provider(in.size(CELLS - 1), text(in), text(in), text(in), text(in)));
        int tileCount = version == 2 ? in.size(CELLS) : 0;
        require(version == 1 || tileCount > 0);
        List<Tile> tiles = new ArrayList<>(tileCount);
        for (int i = 0; i < tileCount; i++) tiles.add(new Tile(in.size(CELLS - 1), text(in), text(in)));
        require(in.remaining() == 0);
        return new RetraceSection(blocks, stateBytes, stateShorts, block.uniform, block.packed, sky.uniform, sky.packed,
            biomes, biomeQuarter, biomeBytes, biomeShorts, checkedProviders(providers), checkedTiles(tiles));
    }

    private record LightLayer(byte uniform, byte[] packed) {}

    private void writeBlockPalette(ReBit.Writer out) {
        int count = blocks.size();
        out.number(count);
        for (String value : blocks) text(out, value);
        int width = BitPacking.indexWidth(count);
        if (width == 0) return;
        byte[] packed = new byte[CELLS * width / 8];
        long mask = (1L << width) - 1;
        long buffer = 0;
        int bits = 0, offset = 0;
        if (stateBytes != null) {
            for (int i = 0; i < CELLS; i++) {
                buffer |= ((stateBytes[i] & 255L) & mask) << bits;
                bits += width;
                while (bits >= 8) {
                    packed[offset++] = (byte) buffer;
                    buffer >>>= 8;
                    bits -= 8;
                }
            }
        } else {
            for (int i = 0; i < CELLS; i++) {
                buffer |= ((stateShorts[i] & 65535L) & mask) << bits;
                bits += width;
                while (bits >= 8) {
                    packed[offset++] = (byte) buffer;
                    buffer >>>= 8;
                    bits -= 8;
                }
            }
        }
        out.bytes(packed);
    }

    private void writeBiomePalette(ReBit.Writer out) {
        int count = biomes.size();
        out.number(count);
        for (String value : biomes) text(out, value);
        int width = BitPacking.indexWidth(count);
        if (width == 0) return;
        byte[] packed = new byte[CELLS * width / 8];
        long mask = (1L << width) - 1;
        long buffer = 0;
        int bits = 0, offset = 0;
        for (int i = 0; i < CELLS; i++) {
            buffer |= (biomeIndex(i) & mask) << bits;
            bits += width;
            while (bits >= 8) {
                packed[offset++] = (byte) buffer;
                buffer >>>= 8;
                bits -= 8;
            }
        }
        out.bytes(packed);
    }

    private static List<String> readPalette(ReBit.Reader in) {
        int count = in.size(CELLS);
        List<String> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) values.add(text(in));
        return values;
    }

    private static void readZeroIndices(ReBit.Reader in) {
        in.bytes(0);
    }

    private static byte[] readByteIndices(ReBit.Reader in, int count) {
        int width = BitPacking.indexWidth(count);
        byte[] packed = in.bytes(CELLS * width / 8);
        byte[] values = new byte[CELLS];
        int mask = -1 >>> (32 - width);
        int maximum = count - 1;
        long buffer = 0;
        int bits = 0, offset = 0;
        for (int i = 0; i < CELLS; i++) {
            while (bits < width) {
                buffer |= (packed[offset++] & 255L) << bits;
                bits += 8;
            }
            int value = (int) buffer & mask;
            require(value <= maximum);
            values[i] = (byte) value;
            buffer >>>= width;
            bits -= width;
        }
        require(buffer == 0);
        return values;
    }

    private static short[] readShortIndices(ReBit.Reader in, int count) {
        int width = BitPacking.indexWidth(count);
        byte[] packed = in.bytes(CELLS * width / 8);
        short[] values = new short[CELLS];
        int mask = -1 >>> (32 - width);
        int maximum = count - 1;
        long buffer = 0;
        int bits = 0, offset = 0;
        for (int i = 0; i < CELLS; i++) {
            while (bits < width) {
                buffer |= (packed[offset++] & 255L) << bits;
                bits += 8;
            }
            int value = (int) buffer & mask;
            require(value <= maximum);
            values[i] = (short) value;
            buffer >>>= width;
            bits -= width;
        }
        require(buffer == 0);
        return values;
    }

    private static void text(ReBit.Writer out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.number(bytes.length);
        out.bytes(bytes);
    }

    private static String text(ReBit.Reader in) {
        byte[] bytes = in.bytes(in.size(TEXT));
        boolean ascii = true;
        for (byte b : bytes) {
            if (b < 0) {
                ascii = false;
                break;
            }
        }
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (!ascii) require(Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8)));
        return value;
    }

    private static void writeLight(ReBit.Writer out, byte uniform, byte[] packed) {
        if (uniform == LIGHT_NONE) {
            out.octet(0);
            return;
        }
        out.octet(1);
        if (packed != null) {
            out.bytes(packed);
            return;
        }
        int pair = uniform | (uniform << 4);
        for (int i = 0; i < LIGHT_BYTES; i++) out.octet(pair);
    }

    private static LightLayer readLightLayer(ReBit.Reader in) {
        if (in.size(1) == 0) return new LightLayer(LIGHT_NONE, null);
        byte[] packed = in.bytes(LIGHT_BYTES);
        int first = packed[0] & 255;
        int lo = first & 15;
        if ((first >>> 4) == lo) {
            boolean uniform = true;
            for (int i = 1; i < LIGHT_BYTES; i++) {
                if ((packed[i] & 255) != first) {
                    uniform = false;
                    break;
                }
            }
            if (uniform) return new LightLayer((byte) lo, null);
        }
        return new LightLayer(LIGHT_ARRAY, packed);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof RetraceSection section
            && sameBlocks(section) && sameBiomes(section) && sameLight(section)
            && providers.equals(section.providers) && tiles.equals(section.tiles);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(blocks, biomes, providers, tiles, blockLightUniform, skyLightUniform);
        result = 31 * result + Arrays.hashCode(stateBytes);
        result = 31 * result + Arrays.hashCode(stateShorts);
        result = 31 * result + Arrays.hashCode(biomeQuarter);
        result = 31 * result + Arrays.hashCode(biomeBytes);
        result = 31 * result + Arrays.hashCode(biomeShorts);
        result = 31 * result + Arrays.hashCode(blockLightPacked);
        result = 31 * result + Arrays.hashCode(skyLightPacked);
        return result;
    }

    @Override
    public String toString() {
        return "RetraceSection[blocks=" + blocks.size() + ", biomes=" + biomes.size()
            + ", providers=" + providers.size() + ", tiles=" + tiles.size() + "]";
    }
}
