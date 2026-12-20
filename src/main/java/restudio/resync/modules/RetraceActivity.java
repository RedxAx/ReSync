package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceStore.Edit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.List;
import java.util.UUID;

import static restudio.resync.protocol.Retrace.BLOCK_CHANGE;
import static restudio.resync.protocol.Retrace.COVERAGE_GAP;
import static restudio.resync.protocol.Retrace.FIRE;
import static restudio.resync.protocol.Retrace.FLUID;
import static restudio.resync.protocol.Retrace.ITEM_TRANSFER;

record RetraceActivity(Site site, long tick) {
    static final int UNKNOWN_CONTAINER = -6;

    static boolean player(UUID actor, UUID authority) { return actor != null && !actor.equals(authority); }

    interface Sink {
        void accept(Site site, int x, int z, long tick, long time, long sequence);
        default boolean full() { return false; }
    }

    record Site(long world, String dimension, long actorKey, UUID actor, int action, int cause, boolean gap, boolean spread) {
        Site(Edit edit, UUID actor, boolean gap) {
            this(edit.world(), edit.dimension(), edit.actor(), actor, edit.action(), edit.cause(), gap, false);
        }
    }

    record Run(Site site, int start) {}

    record Summary(List<Run> runs, int[] positions, long[] times, long[] sequences, long from, long until, long tick) {
        static Summary of(List<Edit> rows) {
            var runs = new ArrayList<Run>();
            int[] positions = new int[rows.size() * 3];
            long[] times = new long[rows.size()], sequences = new long[rows.size()];
            int i = 0;
            Site previous = null;
            long from = Long.MAX_VALUE, until = Long.MIN_VALUE, tick = 0;
            for (Edit edit : rows) {
                RetraceActivity activity = read(edit);
                if (activity == null) continue;
                if (!Objects.equals(previous, activity.site())) {
                    previous = activity.site();
                    runs.add(new Run(previous, i));
                }
                times[i / 3] = edit.time();
                sequences[i / 3] = edit.seq();
                positions[i++] = edit.x();
                positions[i++] = edit.y();
                positions[i++] = edit.z();
                from = Math.min(from, edit.time());
                until = Math.max(until, edit.time());
                tick = Math.max(tick, activity.tick());
            }
            return new Summary(List.copyOf(runs), i == positions.length ? positions : Arrays.copyOf(positions, i),
                i == positions.length ? times : Arrays.copyOf(times, i / 3), i == positions.length ? sequences : Arrays.copyOf(sequences, i / 3), from, until, tick);
        }

        int bytes() { return times.length * 2 * Long.BYTES + positions.length * Integer.BYTES + runs.size() * 120; }
    }

    static RetraceActivity read(Edit edit) {
        int action = edit.action();
        if (action == COVERAGE_GAP || action == UNKNOWN_CONTAINER) return new RetraceActivity(new Site(edit, null, true), 0);
        if (action != BLOCK_CHANGE && action != ITEM_TRANSFER) return null;
        try {
            var input = new ReBit.Reader(edit.data(), 17000);
            long tick = input.number();
            boolean spread = block(input, edit.data(), action == BLOCK_CHANGE);
            spread |= block(input, edit.data(), action == BLOCK_CHANGE);
            spread |= action == BLOCK_CHANGE && (edit.cause() == FIRE || edit.cause() == FLUID);
            if (action == ITEM_TRANSFER) {
                skipText(input);
                input.signed();
                skipText(input);
                input.signed();
                skipText(input);
                skipText(input);
                input.number();
            }
            int remaining = input.remaining();
            boolean mutationOnly = edit.cause() == 10 && remaining == 16 && edit.actor() == 0;
            UUID actor = remaining == 0 || mutationOnly ? null : new UUID(input.fixed64(), input.fixed64());
            long key = actor == null ? 0 : actor.getMostSignificantBits() ^ actor.getLeastSignificantBits();
            if (key != edit.actor()) return new RetraceActivity(new Site(edit, null, true), tick);
            return new RetraceActivity(new Site(edit.world(), edit.dimension(), edit.actor(), actor, action, edit.cause(), false, spread), tick);
        } catch (IllegalArgumentException damage) {
            return new RetraceActivity(new Site(edit, null, true), 0);
        }
    }

    private static boolean block(ReBit.Reader input, byte[] bytes, boolean classify) {
        int length = input.size(8192);
        int start = bytes.length - input.remaining();
        input.skip(length);
        if (!classify || length == 0) return false;
        int end = start + length;
        if (length > 10 && matches(bytes, start, "minecraft:")) start += 10;
        return material(bytes, start, end, "water") || material(bytes, start, end, "lava")
            || material(bytes, start, end, "fire") || material(bytes, start, end, "soul_fire");
    }

    private static boolean material(byte[] bytes, int start, int end, String id) {
        int next = start + id.length();
        return next <= end && (next == end || bytes[next] == '[') && matches(bytes, start, id);
    }

    private static boolean matches(byte[] bytes, int start, String id) {
        for (int i = 0; i < id.length(); i++) if (bytes[start + i] != id.charAt(i)) return false;
        return true;
    }

    private static void skipText(ReBit.Reader input) { input.skip(input.size(8192)); }
}
