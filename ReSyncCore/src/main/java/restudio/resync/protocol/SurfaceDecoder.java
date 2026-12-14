package restudio.resync.protocol;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public abstract class SurfaceDecoder<T, L> {
    private static final int COLUMN_COUNT = 256;

    protected abstract L layer(String material, int bottom, int top);
    protected abstract L lit(L layer, int light);
    protected abstract T surface(int x, int z, String[] blocks, int[] heights, String[] biomes, String[] floors, int[] floorHeights,
                                 Map<Integer, List<L>> layers, String[] sceneBlocks, int[] sceneLights);

    private static final SurfaceDecoder<Void, Boolean> CHECK = new SurfaceDecoder<>() {
        @Override protected Boolean layer(String material, int bottom, int top) { return true; }
        @Override protected Boolean lit(Boolean layer, int light) { return layer; }
        @Override protected Void surface(int x, int z, String[] blocks, int[] heights, String[] biomes, String[] floors, int[] floorHeights,
                                         Map<Integer, List<Boolean>> layers, String[] sceneBlocks, int[] sceneLights) {
            return null;
        }
    };

    static void validate(ByteBuffer bytes) {
        try {
            ByteBuffer input = bytes.duplicate();
            CHECK.decode(input);
            if (input.hasRemaining()) throw new IllegalArgumentException("Trailing Recorded Terrain");
        } catch (BufferUnderflowException truncated) {
            throw new IllegalArgumentException("Truncated Recorded Terrain", truncated);
        }
    }

    public final T decode(ByteBuffer buffer) {
        if (buffer.remaining() < Integer.BYTES * 2 + Short.BYTES) {
            throw new IllegalArgumentException("Invalid ReSync Chunk Data");
        }
        int chunkX = buffer.getInt();
        int chunkZ = buffer.getInt();
        int paletteSize = Short.toUnsignedInt(buffer.getShort());
        if (paletteSize == 0 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid ReSync Chunk Palette");
        }
        String[] palette = decodePalette(buffer, paletteSize);
        if (buffer.remaining() < COLUMN_COUNT * Short.BYTES * 2) {
            throw new IllegalArgumentException("Invalid ReSync Chunk Columns");
        }
        String[] blockIds = new String[COLUMN_COUNT];
        int[] heights = new int[COLUMN_COUNT];
        for (int index = 0; index < COLUMN_COUNT; index++) {
            heights[index] = buffer.getShort();
            int paletteIndex = Short.toUnsignedInt(buffer.getShort());
            if (paletteIndex >= palette.length) throw new IllegalArgumentException("Invalid ReSync Chunk Palette Index");
            blockIds[index] = palette[paletteIndex];
        }
        if (!buffer.hasRemaining()) return surface(chunkX, chunkZ, blockIds, heights, null, null, null, null, null, null);
        int floors = Short.toUnsignedInt(buffer.getShort());
        if (floors > COLUMN_COUNT || buffer.remaining() < floors * 5) throw new IllegalArgumentException("Invalid ReSync Chunk Floors");
        String[] floorIds = blockIds.clone();
        int[] floorHeights = heights.clone();
        boolean[] explicitFloors = new boolean[COLUMN_COUNT];
        for (int i = 0; i < floors; i++) {
            int index = Byte.toUnsignedInt(buffer.get());
            explicitFloors[index] = true;
            floorHeights[index] = buffer.getShort();
            int block = Short.toUnsignedInt(buffer.getShort());
            if (block >= palette.length) throw new IllegalArgumentException("Invalid ReSync Floor Block");
            floorIds[index] = palette[block];
        }
        String[] biomes = null;
        String[] sceneBlocks = null;
        int[] sceneLights = null;
        Map<Integer, List<L>> layers = null;
        if (buffer.hasRemaining()) {
            int count = Byte.toUnsignedInt(buffer.get());
            if (count < 1 || count > 16) throw new IllegalArgumentException("Invalid ReSync Biome Palette");
            String[] names = decodePalette(buffer, count);
            if (buffer.remaining() < 16) throw new IllegalArgumentException("Invalid ReSync Biome Samples");
            biomes = new String[COLUMN_COUNT];
            for (int sample = 0; sample < 16; sample++) {
                int biome = Byte.toUnsignedInt(buffer.get());
                if (biome >= names.length) throw new IllegalArgumentException("Invalid ReSync Biome Index");
                int start = (sample >> 2) * 64 + (sample & 3) * 4;
                for (int z = start; z < start + 64; z += 16) Arrays.fill(biomes, z, z + 4, names[biome]);
            }
            if (buffer.hasRemaining()) {
                decodeBiomes(buffer, names, biomes);
                layers = decodeLayers(buffer, palette, heights, floorHeights);
                if (buffer.hasRemaining()) {
                    int states = Short.toUnsignedInt(buffer.getShort());
                    if (states > COLUMN_COUNT) throw new IllegalArgumentException("Invalid Terrain State Count");
                    if (states > 0) sceneBlocks = new String[COLUMN_COUNT];
                    for (int i = 0; i < states; i++) {
                        int column = Byte.toUnsignedInt(buffer.get()), id = varInt(buffer);
                        if (id >= palette.length || sceneBlocks[column] != null || layers.containsKey(column))
                            throw new IllegalArgumentException("Invalid Terrain State");
                        sceneBlocks[column] = palette[id];
                    }
                    sceneLights = decodeLights(buffer, layers);
                    layers = restoreGrassCover(blockIds, heights, floorIds, floorHeights, explicitFloors, layers, sceneBlocks, sceneLights);
                }
                if (!layers.isEmpty()) layers.replaceAll((index, runs) -> List.copyOf(runs));
            }
        }
        return surface(chunkX, chunkZ, blockIds, heights, biomes, floorIds, floorHeights, layers, sceneBlocks, sceneLights);
    }

    private Map<Integer, List<L>> restoreGrassCover(String[] blocks, int[] heights, String[] floors, int[] floorHeights,
                                                   boolean[] explicitFloors, Map<Integer, List<L>> layers, String[] states, int[] lights) {
        int lowest = Integer.MAX_VALUE;
        for (int height : floorHeights) lowest = Math.min(lowest, height);
        for (int i = 0; i < COLUMN_COUNT; i++) {
            int depth = switch (blocks[i]) {
                case "minecraft:short_grass", "minecraft:fern" -> 1;
                case "minecraft:tall_grass", "minecraft:large_fern" -> 2;
                default -> 0;
            };
            if (depth == 0 || explicitFloors[i] || layers.containsKey(i)) continue;
            int y = heights[i];
            if ((y & 15) == 0 && y <= lowest) continue;
            if (layers.isEmpty()) layers = new LinkedHashMap<>();
            String state = states == null || states[i] == null ? blocks[i] : states[i];
            L cover = layer(state, y - depth + 1, y);
            layers.put(i, List.of(depth == 1 ? lit(cover, lights[i]) : cover));
            floors[i] = "minecraft:grass_block";
            floorHeights[i] = y - depth;
            lights[i] = -1;
        }
        return layers;
    }

    private static void decodeBiomes(ByteBuffer buffer, String[] names, String[] biomes) {
        int added = Short.toUnsignedInt(buffer.getShort());
        if (names.length + added > COLUMN_COUNT + 16) throw new IllegalArgumentException("Invalid Terrain Biome Count");
        if (added > 0) {
            String[] more = decodePalette(buffer, added);
            names = Arrays.copyOf(names, names.length + added);
            System.arraycopy(more, 0, names, names.length - added, added);
        }
        int bits = Integer.SIZE - Integer.numberOfLeadingZeros(names.length - 1);
        if (bits == 0) return;
        int mask = (1 << bits) - 1;
        int packed = 0, filled = 0;
        for (int i = 0; i < biomes.length; i++) {
            while (filled < bits) {
                packed |= Byte.toUnsignedInt(buffer.get()) << filled;
                filled += 8;
            }
            int id = packed & mask;
            if (id >= names.length) throw new IllegalArgumentException("Invalid Terrain Biome");
            biomes[i] = names[id];
            packed >>>= bits;
            filled -= bits;
        }
    }

    private Map<Integer, List<L>> decodeLayers(ByteBuffer buffer, String[] palette, int[] heights, int[] floors) {
        int count = Short.toUnsignedInt(buffer.getShort());
        if (count > COLUMN_COUNT) throw new IllegalArgumentException("Invalid Terrain Layers");
        if (count == 0) return Map.of();
        Map<Integer, List<L>> layers = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int index = Byte.toUnsignedInt(buffer.get());
            int size = varInt(buffer);
            if (size <= 0 || size > 4096 || size * 3 > buffer.remaining() || layers.containsKey(index))
                throw new IllegalArgumentException("Invalid Terrain Layer Count");
            List<L> runs = new ArrayList<>(size);
            int y = floors[index];
            for (int j = 0; j < size; j++) {
                int bottom = y + 1 + varInt(buffer);
                y = bottom + varInt(buffer);
                int type = varInt(buffer);
                if (type >= palette.length || y > heights[index]) throw new IllegalArgumentException("Invalid Terrain Layer");
                runs.add(layer(palette[type], bottom, y));
            }
            if (y != heights[index]) throw new IllegalArgumentException("Incomplete Terrain Layers");
            layers.put(index, runs);
        }
        return layers;
    }

    private int[] decodeLights(ByteBuffer buffer, Map<Integer, List<L>> layers) {
        int[] floor = new int[COLUMN_COUNT];
        int remaining = 0, light = 0;
        for (int index = 0; index < COLUMN_COUNT; index++) {
            List<L> runs = layers.getOrDefault(index, List.of());
            for (int i = -1; i < runs.size(); i++) {
                if (remaining == 0) {
                    light = Byte.toUnsignedInt(buffer.get());
                    remaining = varInt(buffer);
                    if (remaining == 0) throw new IllegalArgumentException("Empty Terrain Light Run");
                }
                remaining--;
                if (i < 0) floor[index] = light;
                else {
                    runs.set(i, lit(runs.get(i), light));
                }
            }
        }
        if (remaining != 0) throw new IllegalArgumentException("Oversized Terrain Light Run");
        return floor;
    }

    private static int varInt(ByteBuffer buffer) {
        int value = Byte.toUnsignedInt(buffer.get());
        if (value < 128) return value;
        int high = Byte.toUnsignedInt(buffer.get());
        if (high >= 128) throw new IllegalArgumentException("Invalid Terrain Value");
        return (value & 127) | high << 7;
    }

    private static String[] decodePalette(ByteBuffer buffer, int size) {
        String[] palette = new String[size];
        for (int index = 0; index < size; index++) {
            int length = Short.toUnsignedInt(buffer.getShort());
            if (length <= 0 || length > buffer.remaining()) throw new IllegalArgumentException("Invalid ReSync Chunk Palette Entry");
            byte[] bytes = new byte[length];
            buffer.get(bytes);
            palette[index] = new String(bytes, StandardCharsets.UTF_8);
        }
        return palette;
    }
}
