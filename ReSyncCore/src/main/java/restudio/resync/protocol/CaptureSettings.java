package restudio.resync.protocol;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.contract.canonical.CanonicalUuids;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

public record CaptureSettings(UUID authority, long revision, boolean history, List<String> worlds, boolean blocks,
                              boolean containers, boolean transfers, boolean terrain, long historyBytes, int historySeconds,
                              Retrace.Policy replay, boolean everyone, int slots, int before, int after, int expiry, int protection) {
    public static final int VERSION = 1;
    private static final int LIMIT = 65536;
    private static final int MAX_SECONDS = 315360000;

    public CaptureSettings {
        worlds = List.copyOf(worlds);
        if (authority == null || revision < 0 || worlds.size() > 128 || new HashSet<>(worlds).size() != worlds.size()
                || worlds.stream().anyMatch(name -> name.isBlank() || name.indexOf(',') >= 0 || !name.equals(name.strip()) || name.getBytes(StandardCharsets.UTF_8).length > 256))
            throw new IllegalArgumentException("Invalid World Selection");
        if (history && !(blocks || containers || terrain) || transfers && !containers)
            throw new IllegalArgumentException("Select Evidence To Record. Transfers Require Containers");
        if (historyBytes < 1048576 || historyBytes > 1L << 50 || historySeconds < 1 || historySeconds > MAX_SECONDS)
            throw new IllegalArgumentException("Invalid History Storage Or Age");
        if (replay == null || replay.enabled() && !everyone && replay.players().isEmpty())
            throw new IllegalArgumentException("Select Players Or Enable All Players");
        if (slots < 1 || slots > 5 || replay.radius() > 10 || replay.seconds() < 5 || replay.seconds() > 3600
                || replay.bytes() < 1048576 || replay.bytes() > 2L << 30)
            throw new IllegalArgumentException("Check Radius, Slots, Window And Recording Storage");
        if (before < 0 || before > 3600 || after < 1 || after > 3600 || expiry < 1 || expiry > MAX_SECONDS
                || protection < 1 || protection > MAX_SECONDS)
            throw new IllegalArgumentException("Check Incident Duration, Expiry And Protection");
    }

    public boolean includes(String world) { return worlds.isEmpty() || worlds.contains(world); }

    public boolean allows(UUID player) {
        return replay.enabled() && (everyone || replay.players().contains(player)) && !replay.excluded().contains(player);
    }

    public CaptureSettings committed() {
        return new CaptureSettings(authority, Math.addExact(revision, 1), history, worlds, blocks, containers, transfers,
            terrain, historyBytes, historySeconds, replay, everyone, slots, before, after, expiry, protection);
    }

    public String encode() {
        var out = new ReBit.Writer(LIMIT);
        out.number(VERSION);
        id(out, authority);
        out.number(revision);
        out.number(worlds.size());
        for (String name : worlds) {
            byte[] data = name.getBytes(StandardCharsets.UTF_8);
            out.number(data.length);
            out.bytes(data);
        }
        for (boolean flag : new boolean[]{history, blocks, containers, transfers, terrain, everyone, replay.enabled(),
                replay.rolling(), replay.deaths(), replay.reports(), replay.markers()}) out.number(flag ? 1 : 0);
        out.number(historyBytes);
        out.number(historySeconds);
        out.number(replay.radius());
        out.number(replay.seconds());
        out.number(replay.bytes());
        for (List<UUID> list : List.of(replay.players(), replay.excluded())) {
            out.number(list.size());
            for (UUID player : list) id(out, player);
        }
        out.number(slots);
        out.number(before);
        out.number(after);
        out.number(expiry);
        out.number(protection);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static void id(ReBit.Writer out, UUID value) {
        var bits = CanonicalUuids.bits(value);
        out.fixed64(bits.most());
        out.fixed64(bits.least());
    }

    public static CaptureSettings decode(String value) {
        if (value == null || value.length() > LIMIT * 2) throw new IllegalArgumentException("Invalid Capture Settings");
        var in = new ReBit.Reader(Base64.getDecoder().decode(value), LIMIT);
        if (in.number() != VERSION) throw new IllegalArgumentException("Unsupported Capture Settings");
        UUID authority = CanonicalUuids.fromBits(in.fixed64(), in.fixed64());
        long revision = in.number();
        List<String> worlds = new ArrayList<>();
        for (int count = in.size(128); count > 0; count--) worlds.add(new String(in.bytes(in.size(256)), StandardCharsets.UTF_8));
        boolean[] flags = new boolean[11];
        for (int i = 0; i < flags.length; i++) flags[i] = in.size(1) == 1;
        long bytes = in.number();
        int age = in.size(MAX_SECONDS);
        var replay = new Retrace.Policy(flags[6], in.size(10), in.size(3600), in.number(), ids(in), ids(in),
            flags[7], flags[8], flags[9], flags[10]);
        var result = new CaptureSettings(authority, revision, flags[0], worlds, flags[1], flags[2], flags[3], flags[4], bytes, age,
            replay, flags[5], in.size(5), in.size(3600), in.size(3600), in.size(MAX_SECONDS), in.size(MAX_SECONDS));
        if (in.remaining() != 0) throw new IllegalArgumentException("Invalid Capture Settings");
        return result;
    }

    private static List<UUID> ids(ReBit.Reader in) {
        List<UUID> result = new ArrayList<>();
        for (int count = in.size(Retrace.MAX_ENTRIES); count > 0; count--) result.add(CanonicalUuids.fromBits(in.fixed64(), in.fixed64()));
        return result;
    }
}
