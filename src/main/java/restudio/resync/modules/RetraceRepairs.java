package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Door;
import restudio.rescreen.rebit.ReBit;
import restudio.resync.Log;
import restudio.resync.core.Session;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.protocol.Retrace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static restudio.resync.protocol.Retrace.*;

final class RetraceRepairs {
    private static final int LIMIT = 1 << 20;
    private static final int GROUP = 64;
    private final Path folder;
    private final ModuleContext context;
    private final RetraceRuntime runtime;
    private final Executor writer;
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();

    private record Point(int x, int y, int z) {}
    private record Step(Point position, String before, String after, long sequence) {}
    private record Outcome(Action action, Receipt receipt) {}
    private record Plan(UUID id, String owner, Request selection, List<Step> steps, List<Outcome> outcomes, Request pending) {
        boolean inventory() { return steps.size() == 1 && steps.getFirst().before.startsWith("slots:"); }
        long revision() { return outcomes.size() + 1L; }
        boolean permits(Action action) {
            if (outcomes.isEmpty()) return action == Action.EXECUTE;
            return outcomes.getLast().action == Action.UNDO ? action == Action.REDO : action == Action.UNDO;
        }
    }

    RetraceRepairs(Path folder, ModuleContext context, RetraceRuntime runtime, Executor writer) {
        this.folder = folder.resolve("repairs");
        this.context = context;
        this.runtime = runtime;
        this.writer = writer;
    }

    private void protect(Plan plan, boolean pending) throws IOException {
        var roots = new ArrayList<Long>();
        roots.add(plan.selection.cut().sequence());
        for (Step step : plan.steps) {
            roots.add(step.sequence);
            if (!pending) {
                Point p = step.position;
                long audit = runtime.history().audit(plan.selection.cut(), p.x, p.y, p.z, step.sequence, ((Repair) plan.pending.params()).mutationId());
                if (audit != 0) roots.add(audit);
            }
        }
        runtime.history().protect(plan.id, roots, pending);
    }

    private void release(UUID id) throws IOException {
        runtime.history().protect(id, List.of(), false);
    }

    void recover() {
        for (UUID id : runtime.history().repairs()) {
            try {
                Plan plan = Files.exists(file(id)) ? load(id) : null;
                if (plan == null || plan.pending == null) release(id);
                else protect(plan, false);
            } catch (IOException | RuntimeException error) {
                Log.error("Pending Repair Could Not Be Reconciled", error);
            }
        }
    }

    private static void string(ReBit.Writer out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.number(bytes.length);
        out.bytes(bytes);
    }

    private static String string(ReBit.Reader in) {
        return new String(in.bytes(in.size(LIMIT)), StandardCharsets.UTF_8);
    }

    private Path file(UUID id) { return folder.resolve(id + ".repair"); }

    private void save(Plan plan) throws IOException {
        var out = new ReBit.Writer(LIMIT);
        out.number(VERSION);
        out.fixed64(plan.id.getMostSignificantBits());
        out.fixed64(plan.id.getLeastSignificantBits());
        string(out, plan.owner);
        string(out, Retrace.encode(plan.selection));
        out.number(plan.steps.size());
        for (Step step : plan.steps) {
            out.signed(step.position.x);
            out.signed(step.position.y);
            out.signed(step.position.z);
            string(out, step.before);
            string(out, step.after);
            out.number(step.sequence);
        }
        out.number(plan.outcomes.size());
        for (Outcome outcome : plan.outcomes) {
            Receipt r = outcome.receipt;
            out.number(outcome.action.ordinal());
            out.fixed64(r.mutationId().getMostSignificantBits());
            out.fixed64(r.mutationId().getLeastSignificantBits());
            out.number(r.tick());
        }
        string(out, plan.pending == null ? "" : Retrace.encode(plan.pending));
        byte[] body = out.toByteArray();
        var record = new ReBit.Writer(LIMIT + 32);
        RetraceBlocks.Digest.of(body).write(record);
        Files.createDirectories(folder);
        MigrationPaths.requireDirectory(folder, "Retrace Repairs");
        AtomicFiles.write(file(plan.id), record.withSuffix(body));
    }

    private Plan load(UUID id) throws IOException {
        byte[] bytes = RetraceManifest.fileBytes(file(id), LIMIT + 32);
        var in = new ReBit.Reader(bytes, LIMIT + 32);
        if (!RetraceBlocks.Digest.read(in).equals(RetraceBlocks.Digest.of(bytes, 32, bytes.length - 32))
            || in.number() != VERSION || !id.equals(new UUID(in.fixed64(), in.fixed64()))) throw new IOException("Invalid Repair Record");
        String owner = string(in);
        Request selection = Retrace.decodeRequest(string(in));
        var steps = new ArrayList<Step>();
        for (int i = in.size(GROUP); i > 0; i--) {
            Point point = new Point(Math.toIntExact(in.signed()), Math.toIntExact(in.signed()), Math.toIntExact(in.signed()));
            if (!selection.bounds().contains(point.x, point.y, point.z)) throw new IOException("Invalid Repair Scope");
            steps.add(new Step(point, string(in), string(in), in.number()));
        }
        var outcomes = new ArrayList<Outcome>();
        for (int i = in.size(8192); i > 0; i--) {
            Action action = Action.values()[in.size(Action.values().length - 1)];
            UUID mutation = new UUID(in.fixed64(), in.fixed64());
            outcomes.add(new Outcome(action, new Receipt(in.number(), id, outcomes.size() + 2L, mutation, steps.size(), 0, true)));
        }
        String pending = string(in);
        if (in.remaining() != 0) throw new IOException("Invalid Repair Record");
        return new Plan(id, owner, selection, steps, outcomes, pending.isEmpty() ? null : Retrace.decodeRequest(pending));
    }

    private boolean current(Cut cut, Iterable<Step> steps) throws IOException {
        for (Step step : steps) {
            Point p = step.position;
            var latest = runtime.history().latest(cut, p.x, p.y, p.z);
            if (latest == null || latest.seq() != step.sequence) return false;
        }
        return true;
    }

    private static String owner(Session session) {
        return session.getConnection().getWebSocket() == null ? "player:" + session.getCollaborationIdentity().subjectId() : "operator";
    }

    private static Reply reply(Request request, Receipt receipt) {
        return RetraceHistory.success(request, Coverage.COMPLETE, 0, List.of(receipt));
    }

    void request(Session session, Request request, Reply selection, boolean containers, Consumer<Reply> done) throws IOException {
        if (request.action() == Action.PREVIEW) {
            if (selection.status() != Status.OK || selection.coverage() != Coverage.COMPLETE || selection.next() != 0
                || request.after() != 0 || request.limit() <= selection.entries().size() || selection.entries().isEmpty() || selection.entries().size() > GROUP) {
                done.accept(refuse(request, Status.CONFLICT, "Select A Complete Repair Group"));
                return;
            }
            var steps = new LinkedHashMap<Point, Step>();
            var chain = new HashMap<Point, Long>();
            var linked = new HashMap<Long, List<Change>>();
            for (Entry entry : selection.entries().reversed()) {
                Change change = (Change) entry;
                Point point = new Point(change.x(), change.y(), change.z());
                Step later = steps.get(point);
                if (change.action() == ITEM_TRANSFER && change.cause() == 9 && change.item() != null && change.actorId() != null
                        && containers && change.coverage() == Coverage.COMPLETE && selection.entries().size() == 1 && change.after().startsWith("slots:")
                        && (change.item().source().equals("player:" + change.actorId()) || change.item().destination().equals("player:" + change.actorId()))) {
                    steps.put(point, new Step(point, change.after(), change.before(), change.sequence()));
                    continue;
                }
                if (change.impact() != null && !change.impact().supported()) {
                    done.accept(refuse(request, Status.CONFLICT, change.impact().reason() + ". Selected Changes " + selection.entries().size()));
                    return;
                }
                if (change.action() != BLOCK_CHANGE || change.coverage() != Coverage.COMPLETE || change.cause() != 1 && change.cause() != 2
                    || change.actorId() == null || later != null && (!later.after.equals(change.after())
                    || !runtime.history().consecutive(request.cut(), change, chain.get(point)))) {
                    done.accept(refuse(request, Status.CONFLICT, change.action() == ITEM_TRANSFER ? "Select One Linked Player Transfer"
                        : "Unsupported Or Incomplete Change"));
                    return;
                }
                if (change.transfer() != 0) linked.computeIfAbsent(change.transfer(), ignored -> new ArrayList<>()).add(change);
                chain.put(point, change.sequence());
                steps.put(point, new Step(point, later == null ? change.after() : later.before, change.before(), later == null ? change.sequence() : later.sequence));
            }
            for (var pair : linked.values()) {
                Change a = pair.getFirst(), b = pair.getLast();
                if (pair.size() != 2 || a.x() != b.x() || a.z() != b.z() || Math.abs(a.y() - b.y()) != 1 || a.tick() != b.tick()
                        || !a.actorId().equals(b.actorId()) || a.cause() != 1 || b.cause() != 1) {
                    done.accept(refuse(request, Status.CONFLICT, "Select Both Door Halves. Selected " + pair.size() + " Of 2"));
                    return;
                }
            }
            steps.values().removeIf(step -> step.before.equals(step.after));
            if (steps.isEmpty()) {
                done.accept(refuse(request, Status.CONFLICT, "No Changes To Apply"));
                return;
            }
            if (!current(request.cut(), steps.values())) {
                done.accept(refuse(request, Status.CONFLICT, "A Later Change Affects This Selection"));
                return;
            }
            Plan plan = new Plan(UUID.randomUUID(), owner(session), request, List.copyOf(steps.values()), List.of(), null);
            dispatch(session, request, plan, selection, done);
            return;
        }

        Repair repair = (Repair) request.params();
        Plan plan = load(repair.operation());
        if (plan.inventory() && !containers || !plan.owner.equals(owner(session)) || !plan.selection.cut().equals(request.cut()) || !plan.selection.bounds().equals(request.bounds())) {
            done.accept(refuse(request, Status.DENIED, "Repair Scope Changed"));
            return;
        }
        if (busy.contains(plan.id)) {
            done.accept(refuse(request, Status.BUSY, "Repair In Progress"));
            return;
        }
        for (Outcome outcome : plan.outcomes) {
            if (!outcome.receipt.mutationId().equals(repair.mutationId())) continue;
            if (request.action() != Action.RECEIPT && (request.action() != outcome.action || repair.revision() + 1 != outcome.receipt.revision())) {
                done.accept(refuse(request, Status.CONFLICT, "Mutation Already Used"));
            } else if (outcome == plan.outcomes.getLast() && plan.pending == null && request.action() != Action.RECEIPT) {
                verify(session, plan, request, outcome.receipt, done);
            } else done.accept(reply(request, outcome.receipt));
            return;
        }
        if (plan.pending != null && repair.mutationId().equals(((Repair) plan.pending.params()).mutationId())
                && (request.action() == Action.RECEIPT || request.equals(plan.pending))) {
            if (request.equals(plan.pending) && current(request.cut(), plan.steps)) {
                protect(plan, true);
                start(session, request, plan, done);
            } else verify(session, plan, request, null, done);
            return;
        }
        if (request.action() == Action.RECEIPT) {
            done.accept(refuse(request, Status.MISSING, "Unknown Mutation"));
            return;
        }
        if (!plan.permits(request.action()) || plan.revision() != repair.revision() || plan.outcomes.size() >= 8192
            || plan.pending != null) {
            done.accept(refuse(request, Status.CONFLICT, "Repair Revision Changed"));
            return;
        }
        if (!current(request.cut(), plan.steps)) {
            done.accept(refuse(request, Status.CONFLICT, "Repair Target Revision Changed"));
            return;
        }
        Plan intent = new Plan(plan.id, plan.owner, plan.selection, plan.steps, plan.outcomes, request);
        protect(intent, true);
        try {
            save(intent);
        } catch (IOException | RuntimeException failure) {
            release(plan.id);
            throw failure;
        }
        start(session, request, intent, done);
    }

    private void start(Session session, Request request, Plan plan, Consumer<Reply> done) throws IOException {
        busy.add(plan.id);
        try {
            dispatch(session, request, plan, null, done);
        } catch (IOException | RuntimeException failure) {
            busy.remove(plan.id);
            throw failure;
        }
    }

    private boolean verify(Session session, Plan plan, Request request, Receipt completed, Consumer<Reply> done) throws IOException {
        var observed = new ArrayList<Change>();
        for (Step step : plan.steps) {
            Point p = step.position;
            var edit = runtime.history().latest(request.cut(), p.x, p.y, p.z, true);
            if (!RetraceHistory.matches(edit, ((Repair) request.params()).mutationId())) {
                if (completed == null) protect(plan, false);
                done.accept(refuse(request, Status.CONFLICT, "Repair Audit No Longer Matches. Inspect The Area Again"));
                return false;
            }
            observed.add(RetraceHistory.change(edit));
        }
        if (completed == null) protect(plan, false);
        long validated = runtime.publication();
        busy.add(plan.id);
        if (!context.scheduleIfEnabled(() -> {
            boolean queued = false;
            try {
                if (!runtime.permitted(session, request.action()) || plan.inventory() && !runtime.permitted(session, Action.TRANSFERS)) {
                    done.accept(refuse(request, Status.DENIED, "Access Changed"));
                    return;
                }
                World world = Bukkit.getWorld(request.cut().dimension());
                if (world == null || RetraceRuntime.space(world).id() != request.cut().incarnation()) {
                    done.accept(refuse(request, Status.STALE, "World Changed"));
                    return;
                }
                for (Change change : observed) {
                    if (!world.isChunkLoaded(change.x() >> 4, change.z() >> 4)) {
                        done.accept(refuse(request, Status.BUSY, "Load The Repair Area To Verify It"));
                        return;
                    }
                    Block block = world.getBlockAt(change.x(), change.y(), change.z());
                    if (plan.inventory() ? !runtime.reverse(block, change, null, null, validated)
                            : !block.getBlockData().getAsString().equals(change.after())) {
                        done.accept(refuse(request, Status.CONFLICT, "World Differs From Repair Audit"));
                        return;
                    }
                }
                if (completed != null) {
                    done.accept(reply(request, completed));
                    return;
                }
                writer.execute(() -> {
                    try {
                        settle(plan, request, done);
                    } catch (IOException | RuntimeException error) {
                        done.accept(refuse(request, Status.FAILED, "Repair Could Not Settle"));
                    } finally {
                        busy.remove(plan.id);
                    }
                });
                queued = true;
            } catch (RuntimeException error) {
                done.accept(refuse(request, Status.BUSY, "Repair Could Not Be Verified"));
            } finally {
                if (!queued) busy.remove(plan.id);
            }
        })) {
            busy.remove(plan.id);
            return false;
        }
        return true;
    }

    private void settle(Plan plan, Request request, Consumer<Reply> done) throws IOException {
        Repair repair = (Repair) request.params();
        List<Step> confirmed = new ArrayList<>();
        long tick = 0;
        for (Step step : plan.steps) {
            Point p = step.position;
            var edit = runtime.history().latest(request.cut(), p.x, p.y, p.z, true);
            if (!RetraceHistory.matches(edit, repair.mutationId())) {
                protect(plan, false);
                done.accept(refuse(request, Status.CONFLICT, "Interrupted Repair Has No Verified Audit. Inspect The Area Again"));
                return;
            }
            tick = Math.max(tick, RetraceHistory.change(edit).tick());
            confirmed.add(new Step(p, step.before, step.after, edit.seq()));
        }
        Receipt receipt = new Receipt(tick, plan.id, plan.revision() + 1, repair.mutationId(), plan.steps.size(), 0, true);
        List<Outcome> outcomes = new ArrayList<>(plan.outcomes);
        outcomes.add(new Outcome(plan.pending.action(), receipt));
        save(new Plan(plan.id, plan.owner, plan.selection, confirmed, outcomes, null));
        release(plan.id);
        done.accept(reply(request, receipt));
    }

    private void dispatch(Session session, Request request, Plan plan, Reply selection, Consumer<Reply> done) throws IOException {
        Change transfer = null;
        if (plan.inventory()) {
            Step step = plan.steps.getFirst();
            Point p = step.position;
            var latest = runtime.history().latest(request.cut(), p.x, p.y, p.z);
            if (latest == null || latest.action() != ITEM_TRANSFER || latest.seq() != step.sequence) {
                busy.remove(plan.id);
                done.accept(refuse(request, Status.CONFLICT, "Transfer Changed"));
                return;
            }
            transfer = RetraceHistory.change(latest);
        }
        Change inventory = transfer;
        long validated = runtime.publication();
        if (!context.scheduleIfEnabled(() -> {
            boolean allowed = runtime.permitted(session, request.action()) && (!plan.inventory() || runtime.permitted(session, Action.TRANSFERS));
            int conflicts;
            try {
                conflicts = allowed ? apply(request, plan, validated, inventory) : plan.steps.size();
            } catch (RuntimeException unavailable) {
                conflicts = -1;
            }
            int result = conflicts;
            Runnable settle = () -> {
                boolean verifying = false;
                try {
                    if (result < 0) {
                        if (plan.pending != null) protect(plan, false);
                        done.accept(refuse(request, Status.BUSY, "Repair Requires Reconciliation"));
                    } else if (selection != null) {
                        if (result == 0) save(plan);
                        var receipt = new Receipt(request.cut().tick(), plan.id, 1, null, plan.steps.size(), result, false);
                        List<Entry> entries = new ArrayList<>();
                        entries.add(receipt);
                        for (Entry entry : selection.entries()) {
                            if (entries.size() == request.limit()) break;
                            Change c = (Change) entry;
                            entries.add(new Change(c.tick(), c.sequence(), c.time(), c.x(), c.y(), c.z(), c.actor(), c.action(), c.cause(),
                                c.transfer(), c.before(), c.after(), c.confidence(), c.coverage(), c.actorId(), c.item(),
                                new Impact(c.transfer() == 0 ? c.sequence() : c.transfer(), c.item() == null ? 1 : c.item().amount(), result == 0, result == 0 ? "" : "World Changed")));
                        }
                        done.accept(RetraceHistory.success(request, Coverage.COMPLETE, 0, entries));
                    } else if (result > 0) {
                        save(new Plan(plan.id, plan.owner, plan.selection, plan.steps, plan.outcomes, null));
                        release(plan.id);
                        done.accept(refuse(request, allowed ? Status.CONFLICT : Status.DENIED, "World Or Access Changed"));
                    } else {
                        verifying = verify(session, plan, request, null, done);
                    }
                } catch (IOException | RuntimeException error) {
                    done.accept(refuse(request, Status.FAILED, "Repair Could Not Settle"));
                } finally {
                    if (!verifying) busy.remove(plan.id);
                }
            };
            if (result == 0 && selection == null) runtime.afterPublication(settle);
            else try {
                writer.execute(settle);
            } catch (RejectedExecutionException full) {
                busy.remove(plan.id);
                done.accept(refuse(request, Status.BUSY, "History Queue Full"));
            }
        })) busy.remove(plan.id);
    }

    private static boolean supported(BlockData data) {
        var material = data.getMaterial();
        return material.isAir() || data instanceof Door door && !door.isOpen() && !door.isPowered() || material.isOccluding() && !material.hasGravity() && data.getAsString().indexOf('[') < 0
            && !(data.createBlockState() instanceof TileState);
    }

    private static final List<BlockFace> FACES = List.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN);

    private boolean independent(Block block, BlockData target, Map<Block, BlockData> writes) {
        World world = block.getWorld();
        BlockData current = block.getBlockData();
        if (target instanceof Door || current instanceof Door) {
            boolean removing = current instanceof Door;
            if (!(removing ? target : current).getMaterial().isAir()) return false;
            Door door = (Door) (removing ? current : target);
            BlockFace direction = door.getHalf() == Bisected.Half.TOP ? BlockFace.DOWN : BlockFace.UP;
            Block other = block.getRelative(direction);
            if (!writes.containsKey(other)) return false;
            BlockData paired = removing ? other.getBlockData() : writes.get(other);
            if (!(paired instanceof Door second) || door.getHalf() == second.getHalf() || door.getMaterial() != second.getMaterial()
                    || door.getFacing() != second.getFacing() || door.getHinge() != second.getHinge()) return false;
            if (!removing && direction == BlockFace.UP) {
                if (block.getY() == world.getMinHeight()) return false;
                Block support = block.getRelative(BlockFace.DOWN);
                if (!writes.getOrDefault(support, support.getBlockData()).getMaterial().isOccluding()) return false;
            }
        }
        for (BlockFace face : FACES) {
            int y = block.getY() + face.getModY();
            if (y < world.getMinHeight() || y >= world.getMaxHeight()) continue;
            if (!world.isChunkLoaded((block.getX() + face.getModX()) >> 4, (block.getZ() + face.getModZ()) >> 4)) return false;
            Block adjacent = block.getRelative(face);
            if (writes.containsKey(adjacent)) continue;
            var material = adjacent.getType();
            if (material.isAir()) continue;
            if (material.hasGravity() && face == BlockFace.UP || !material.isOccluding() || adjacent.isBlockPowered()) return false;
        }
        return true;
    }

    private int apply(Request request, Plan plan, long validated, Change inventory) {
        World world = Bukkit.getWorld(request.cut().dimension());
        if (world == null || RetraceRuntime.space(world).id() != request.cut().incarnation()) return plan.steps.size();
        UUID actor = plan.owner.equals("operator") ? runtime.authority() : UUID.fromString(plan.owner.substring(7));
        if (inventory != null) {
            Point p = plan.steps.getFirst().position;
            if (!world.isChunkLoaded(p.x >> 4, p.z >> 4)) return 1;
            Block block = world.getBlockAt(p.x, p.y, p.z);
            UUID mutation = request.params() instanceof Repair repair ? repair.mutationId() : null;
            return runtime.clean(block, validated) && runtime.reverse(block, inventory, actor, mutation, validated) ? 0 : 1;
        }
        var writes = new LinkedHashMap<Block, BlockData>();
        int conflicts = 0;
        for (Step step : plan.steps) {
            Point p = step.position;
            if (!world.isChunkLoaded(p.x >> 4, p.z >> 4)) {
                conflicts++;
                continue;
            }
            Block block = world.getBlockAt(p.x, p.y, p.z);
            boolean undo = request.action() == Action.UNDO;
            String before = undo ? step.after : step.before;
            String after = undo ? step.before : step.after;
            BlockData current = block.getBlockData();
            BlockData target = Bukkit.createBlockData(after);
            if (!runtime.clean(block, validated) || !current.getAsString().equals(before) || !supported(current) || !supported(target)) conflicts++;
            else writes.put(block, target);
        }
        if (conflicts > 0) return conflicts;
        for (var entry : writes.entrySet()) if (!independent(entry.getKey(), entry.getValue(), writes)) conflicts++;
        if (conflicts > 0) return conflicts;
        boolean preview = request.action() == Action.PREVIEW;
        if (!runtime.reserve(writes.keySet(), preview)) return plan.steps.size();
        if (preview) return 0;
        var originals = new LinkedHashMap<Block, BlockData>();
        try {
            for (var entry : writes.entrySet()) {
                Block block = entry.getKey();
                originals.put(block, block.getBlockData());
                block.setBlockData(entry.getValue(), false);
            }
            for (var entry : writes.entrySet()) {
                if (!entry.getKey().getBlockData().getAsString().equals(entry.getValue().getAsString()))
                    throw new IllegalStateException("Repair Result Changed");
            }
        } catch (RuntimeException failed) {
            for (var original : originals.reversed().entrySet()) original.getKey().setBlockData(original.getValue(), false);
            throw failed;
        }
        for (var entry : writes.entrySet()) {
            Block block = entry.getKey();
            runtime.repaired(block, originals.get(block).getAsString(), entry.getValue().getAsString(), actor, ((Repair) request.params()).mutationId());
        }
        return 0;
    }
}
