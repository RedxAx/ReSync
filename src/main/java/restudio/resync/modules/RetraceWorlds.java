package restudio.resync.modules;

import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.persistence.PersistentDataType;
import restudio.rescreen.rebit.ReBit;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.modules.RetraceHistory.Space;
import restudio.resync.protocol.Retrace.Bounds;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class RetraceWorlds {
    private static final int LIMIT = 2 << 20;
    private final Path file;
    private final Map<Long, Space> recorded = new LinkedHashMap<>();

    static boolean archived(Path folder) { return Files.exists(folder.resolve("worlds"), LinkOption.NOFOLLOW_LINKS); }

    static boolean known(World world, Path folder) {
        return Files.exists(folder.resolve("generation-" + Long.toUnsignedString(legacy(world))), LinkOption.NOFOLLOW_LINKS);
    }

    private static long legacy(World world) {
        String key = world.getUID() + "/" + world.getName() + "/" + world.getMinHeight() + "/" + world.getMaxHeight();
        return RetraceBlocks.Digest.of(key.getBytes(StandardCharsets.UTF_8)).a();
    }

    static Space identify(World world, Path folder, boolean reset) throws IOException {
        UUID uid = world.getUID();
        String key = uid + "/" + world.getName() + "/" + world.getMinHeight() + "/" + world.getMaxHeight();
        long legacy = RetraceBlocks.Digest.of(key.getBytes(StandardCharsets.UTF_8)).a();
        long incarnation = legacy;
        var generation = new NamespacedKey("resync", "retrace_generation");
        var pdc = world.getPersistentDataContainer();
        String marker = pdc.get(generation, PersistentDataType.STRING);
        Path file = folder.resolve("generation-" + Long.toUnsignedString(legacy));
        var attrs = Files.readAttributes(world.getWorldFolder().toPath(), BasicFileAttributes.class);
        String stamp = String.valueOf(attrs.fileKey()) + "/" + attrs.creationTime().toMillis();
        UUID token = null;
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = RetraceManifest.fileBytes(file, 8192);
            var in = new ReBit.Reader(data, 8192);
            if (!RetraceBlocks.Digest.read(in).equals(RetraceBlocks.Digest.of(data, 32, data.length - 32)) || in.number() != 1)
                throw new IOException("Invalid World Generation");
            incarnation = in.signed();
            token = new UUID(in.fixed64(), in.fixed64());
            String previous = RetraceBlocks.string(in);
            if (in.remaining() != 0) throw new IOException("Invalid World Generation");
            reset |= !previous.equals(stamp) || marker != null && !marker.equals(token.toString());
        } else if (marker != null) reset = true;
        if (token == null || reset) {
            token = UUID.randomUUID();
            if (reset) incarnation = RetraceBlocks.Digest.of((key + "/" + token).getBytes(StandardCharsets.UTF_8)).a();
            var out = new ReBit.Writer(8160);
            out.number(1);
            out.signed(incarnation);
            out.fixed64(token.getMostSignificantBits());
            out.fixed64(token.getLeastSignificantBits());
            RetraceBlocks.string(out, stamp);
            byte[] data = out.toByteArray();
            var record = new ReBit.Writer(8192);
            RetraceBlocks.Digest.of(data).write(record);
            Files.createDirectories(folder);
            AtomicFiles.write(file, record.withSuffix(data));
        }
        if (!token.toString().equals(marker)) pdc.set(generation, PersistentDataType.STRING, token.toString());
        return new Space(uid, incarnation, world.getName(),
                new Bounds(-30000000, world.getMinHeight(), -30000000, 29999999, world.getMaxHeight() - 1, 29999999));
    }

    RetraceWorlds(Path folder) throws IOException {
        file = folder.resolve("worlds");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return;
        byte[] bytes = RetraceManifest.fileBytes(file, LIMIT + 32);
        var in = new ReBit.Reader(bytes, LIMIT + 32);
        var digest = RetraceBlocks.Digest.read(in);
        if (!digest.equals(RetraceBlocks.Digest.of(bytes, 32, in.remaining())) || in.number() != 1) throw new IOException("Invalid History Worlds");
        for (int i = in.size(4096); i > 0; i--) {
            long id = in.signed();
            UUID uid = new UUID(in.fixed64(), in.fixed64());
            String name = RetraceBlocks.string(in);
            var bounds = new Bounds(-30000000, RetraceBlocks.integer(in), -30000000, 29999999, RetraceBlocks.integer(in), 29999999);
            if (recorded.put(id, new Space(uid, id, name, bounds)) != null) throw new IOException("Duplicate History World");
        }
        if (in.remaining() != 0) throw new IOException("Invalid History Worlds");
    }

    synchronized void include(Space space) throws IOException {
        Space present = recorded.get(space.id());
        if (space.equals(present)) return;
        if (present != null || recorded.size() >= 4096) throw new IOException("History World Identity Conflict");
        var out = new ReBit.Writer(LIMIT);
        out.number(1);
        out.number(recorded.size() + 1);
        for (Space world : recorded.values()) write(out, world);
        write(out, space);
        byte[] data = out.toByteArray();
        var output = new ReBit.Writer(LIMIT + 32);
        RetraceBlocks.Digest.of(data).write(output);
        AtomicFiles.write(file, output.withSuffix(data));
        recorded.put(space.id(), space);
    }

    private static void write(ReBit.Writer out, Space space) {
        out.signed(space.id());
        out.fixed64(space.uid().getMostSignificantBits());
        out.fixed64(space.uid().getLeastSignificantBits());
        RetraceBlocks.string(out, space.name());
        out.signed(space.bounds().minY());
        out.signed(space.bounds().maxY());
    }

    synchronized List<Space> available(List<Space> loaded) throws IOException {
        List<Space> result = new ArrayList<>(loaded);
        for (Space world : loaded) {
            Space previous = recorded.get(world.id());
            if (previous != null && !previous.equals(world)) throw new IOException("History World Identity Conflict");
        }
        for (Space world : recorded.values()) if (!loaded.contains(world)) result.add(world);
        return result;
    }
}
