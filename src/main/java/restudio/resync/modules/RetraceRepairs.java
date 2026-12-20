package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.FaceAttachable;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.type.Bed;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.block.data.type.Wall;
import org.bukkit.block.data.type.TNT;
import org.bukkit.persistence.PersistentDataType;
import restudio.rescreen.rebit.ReBit;
import restudio.resync.Log;
import restudio.resync.core.Session;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.modules.RetraceHistory.Cell;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.TransferSlots;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

import static restudio.resync.protocol.Retrace.*;

final class RetraceRepairs {
    private static final int LIMIT = 2 << 20;
    private static final int CHUNK_UNLOADED = -2;
    private static final int UNVERIFIED = -3;
    private static final int AMBIGUOUS = -4;
    private static final NamespacedKey APPLIED = new NamespacedKey("resync", "retrace_repair");
    static final String UNCHANGED = "Already At The Requested State";
    static final String PROVIDER = "Custom Content Requires Its Provider";
    static final String UNLOADED = "Chunk Unloaded. Load The Area And Its Neighbors";
    static final int STEPS_PER_TICK = 64;
    final RepairJobs jobs;
    private final Path folder;
    private final ModuleContext context;
    private final RetraceRuntime runtime;
    private final Executor writer;
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();

    record Point(int x, int y, int z) {}
    record Step(Point position, String before, String after, long sequence) {}
    private record Outcome(Action action, Receipt receipt) {}
    private record Plan(UUID id, String owner, Request selection, List<Step> steps, List<Outcome> outcomes, Request pending) {
        boolean force() { return selection.params() instanceof RepairScope scope && scope.force(); }
        boolean inventory() { return steps.size() == 1 && steps.getFirst().before.startsWith("slots:"); }
        boolean groupedBlocks() { return owner.startsWith("group:") && !inventory(); }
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
        jobs = new RepairJobs(this.folder, context, runtime, writer, this);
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
        jobs.recover();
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
        for (int i = in.size(STEPS_PER_TICK); i > 0; i--) {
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

    private boolean current(Cut cut, Plan plan, boolean planned) throws IOException {
        var stamps = new HashMap<Long, RetraceReader.Stamp>();
        try (var view = runtime.history().snapshot()) {
            for (Step step : plan.steps) {
                Point p = step.position;
                var latest = plan.force() && !plan.inventory() ? RetraceHistory.latest(view, stamps, cut, p.x, p.y, p.z, step.sequence, true)
                        : planned ? runtime.history().planned(view, stamps, cut, p.x, p.y, p.z, step.sequence)
                        : RetraceHistory.latest(view, stamps, cut, p.x, p.y, p.z, step.sequence, false);
                if (latest == null || latest.seq() != step.sequence) return false;
            }
        }
        return true;
    }

    static String owner(Session session) {
        return session.getConnection().getWebSocket() == null ? "player:" + session.getCollaborationIdentity().subjectId() : "operator";
    }

    private static Reply reply(Request request, Receipt receipt) {
        return RetraceHistory.success(request, Coverage.COMPLETE, 0, List.of(receipt));
    }

    void request(Session session, Request request, Reply selection, boolean containers, Consumer<Reply> done) throws IOException {
        if (request.action() == Action.PREVIEW) {
            if (selection.status() != Status.OK || selection.coverage() != Coverage.COMPLETE || selection.next() != 0
                || request.after() != 0 || request.limit() <= selection.entries().size() || selection.entries().isEmpty() || selection.entries().size() > STEPS_PER_TICK) {
                done.accept(refuse(request, Status.CONFLICT, "Select A Complete Repair Group"));
                return;
            }
            prepare(session, request, UUID.randomUUID(), owner(session), selection.entries(), containers, false, ignored -> false, done);
            return;
        }
        execute(session, request, owner(session), containers, done);
    }

    void prepare(Session session, Request request, UUID id, String principal, List<? extends Entry> entries,
                 boolean containers, boolean force, LongPredicate previous, Consumer<Reply> done) throws IOException {
        Preview preview = preview(runtime.history(), request, entries, containers, force, previous);
        if (preview.status != Status.OK) {
            done.accept(refuse(request, preview.status, preview.detail));
            return;
        }
        Request scope = force ? new Request(Action.REPAIR_SELECTION, request.cut(), request.bounds(), 0, 1,
            new RepairScope((Filter) request.params(), List.of(), false, "", true)) : request;
        Plan plan = new Plan(id, principal, scope, preview.steps, List.of(), null);
        dispatch(session, request, plan, entries, false, true, done);
    }

    record Preview(Status status, String detail, List<Step> steps) {
        Preview(Status status, String detail) { this(status, detail, List.of()); }
    }

    static Preview preview(RetraceHistory history, Request request, List<? extends Entry> entries,
                           boolean containers, boolean force, LongPredicate previous) throws IOException {
        var steps = new LinkedHashMap<Point, Step>();
        var chain = new HashMap<Point, Long>();
        var linked = new HashMap<Long, List<Change>>();
        for (Entry entry : entries.reversed()) {
            Change change = (Change) entry;
            Point point = new Point(change.x(), change.y(), change.z());
            Step later = steps.get(point);
            if (change.action() == ITEM_TRANSFER && change.cause() == 9 && change.item() != null && change.actorId() != null
                    && containers && change.coverage() == Coverage.COMPLETE && entries.size() == 1 && change.after().startsWith("slots:")
                    && (change.item().source().equals("player:" + change.actorId()) || change.item().destination().equals("player:" + change.actorId()))) {
                steps.put(point, new Step(point, change.after(), TransferSlots.quantities(change.before()), change.sequence()));
                continue;
            }
            String reason = RepairGroups.restriction(change, force, previous.test(change.sequence()));
            if (!reason.isEmpty() || change.action() != BLOCK_CHANGE || change.coverage() != Coverage.COMPLETE) {
                return new Preview(Status.CONFLICT, reason.isEmpty() ? "Select One Linked Player Transfer" : reason);
            }
            if (!force && later != null && (!later.after.equals(change.after()) || !history.consecutive(request.cut(), change, chain.get(point), previous))) {
                return new Preview(Status.CONFLICT, "An Intervening Edit Is Outside The Filter");
            }
            if (change.cause() != 10 && change.transfer() != 0) linked.computeIfAbsent(change.transfer(), ignored -> new ArrayList<>()).add(change);
            chain.put(point, change.sequence());
            steps.put(point, new Step(point, later == null ? change.after() : later.before, change.before(), later == null ? change.sequence() : later.sequence));
        }
        for (var pair : linked.values()) {
            Change a = pair.getFirst();
            if (pair.size() < 2 || pair.stream().anyMatch(b -> a.tick() != b.tick() || a.cause() != b.cause() || !a.actorId().equals(b.actorId()))) {
                return new Preview(Status.CONFLICT, "Select The Whole Structure");
            }
        }
        if (steps.size() > STEPS_PER_TICK) {
            return new Preview(Status.CONFLICT, "Linked Structure Exceeds One Tick");
        }
        var stamps = new HashMap<Long, RetraceReader.Stamp>();
        try (var view = history.snapshot()) {
            for (var entry : steps.entrySet()) {
                Step step = entry.getValue();
                Point point = step.position;
                boolean override = force && !step.before.startsWith("slots:");
                var last = RetraceHistory.latest(view, stamps, request.cut(), point.x, point.y, point.z, step.sequence, override, previous);
                if (last == null || !override && last.seq() != step.sequence) {
                    return new Preview(Status.CONFLICT, "A Later Change Affects This Selection");
                }
                if (!chain.containsKey(point)) continue;
                var original = view.at(chain.get(point));
                if (original == null || original.action() != BLOCK_CHANGE || original.world() != request.cut().incarnation()) {
                    return new Preview(Status.CONFLICT, "Original Block Evidence Expired");
                }
                var target = RetraceHistory.target(original);
                var event = RetraceHistory.change(original);
                String placed = last.action() == BLOCK_CHANGE ? RetraceHistory.placedProvider(last) : "";
                if (event.impact() != null && event.impact().reason().equals(PROVIDER) && target.provider().isEmpty()
                        && RetraceHistory.placedProvider(original).isEmpty()) {
                    if (target.data().equals("minecraft:air") && last.seq() == original.seq()) placed = "required";
                    else {
                        target = history.customTarget(view, original, target);
                        if (target == null) {
                            return new Preview(Status.UNSUPPORTED, PROVIDER);
                        }
                    }
                }
                String expected = placed.isEmpty() ? step.before : new RepairBlock(step.before, "", placed).packed();
                entry.setValue(new Step(point, expected, target.packed(), last.seq()));
            }
        }
        steps.values().removeIf(step -> step.before.equals(step.after));
        if (steps.isEmpty()) {
            return new Preview(Status.CONFLICT, UNCHANGED);
        }
        return new Preview(Status.OK, "", List.copyOf(steps.values()));
    }

    void execute(Session session, Request request, String principal, boolean containers, Consumer<Reply> done) throws IOException {
        Repair repair = (Repair) request.params();
        Plan plan = load(repair.operation());
        if (plan.inventory() && !containers || !plan.owner.equals(principal) || !plan.selection.cut().equals(request.cut()) || !plan.selection.bounds().equals(request.bounds())) {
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
            } else if (!plan.owner.startsWith("group:") && outcome == plan.outcomes.getLast() && plan.pending == null && request.action() != Action.RECEIPT) {
                verify(session, plan, request, outcome.receipt, done);
            } else done.accept(reply(request, outcome.receipt));
            return;
        }
        if (plan.pending != null && repair.mutationId().equals(((Repair) plan.pending.params()).mutationId())
                && (request.action() == Action.RECEIPT || request.equals(plan.pending))) {
            if (request.equals(plan.pending) && current(request.cut(), plan, plan.groupedBlocks())) {
                protect(plan, true);
                start(session, request, plan, true, done);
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
        if (!current(request.cut(), plan, plan.groupedBlocks())) {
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
        start(session, request, intent, false, done);
    }

    private void start(Session session, Request request, Plan plan, boolean recovering, Consumer<Reply> done) throws IOException {
        busy.add(plan.id);
        try {
            dispatch(session, request, plan, null, recovering, true, done);
        } catch (IOException | RuntimeException failure) {
            busy.remove(plan.id);
            throw failure;
        }
    }

    private boolean verify(Session session, Plan plan, Request request, Receipt completed, Consumer<Reply> done) throws IOException {
        var observed = new ArrayList<Change>();
        var stamps = new HashMap<Long, RetraceReader.Stamp>();
        try (var view = runtime.history().snapshot()) {
            for (Step step : plan.steps) {
                Point p = step.position;
                var edit = RetraceHistory.latest(view, stamps, request.cut(), p.x, p.y, p.z, step.sequence, true);
                if (!RetraceHistory.matches(edit, ((Repair) request.params()).mutationId())) {
                    if (completed == null) protect(plan, false);
                    done.accept(refuse(request, Status.CONFLICT, "Repair Audit No Longer Matches. Inspect The Area Again"));
                    return false;
                }
                observed.add(RetraceHistory.change(edit));
            }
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
        var stamps = new HashMap<Long, RetraceReader.Stamp>();
        try (var view = runtime.history().snapshot()) {
            for (Step step : plan.steps) {
                Point p = step.position;
                var edit = RetraceHistory.latest(view, stamps, request.cut(), p.x, p.y, p.z, step.sequence, true);
                if (!RetraceHistory.matches(edit, repair.mutationId())) {
                    protect(plan, false);
                    done.accept(refuse(request, Status.CONFLICT, "Interrupted Repair Has No Verified Audit. Inspect The Area Again"));
                    return;
                }
                tick = Math.max(tick, RetraceHistory.change(edit).tick());
                confirmed.add(new Step(p, step.before, step.after, edit.seq()));
            }
        }
        Receipt receipt = new Receipt(tick, plan.id, plan.revision() + 1, repair.mutationId(), plan.steps.size(), 0, true);
        List<Outcome> outcomes = new ArrayList<>(plan.outcomes);
        outcomes.add(new Outcome(plan.pending.action(), receipt));
        save(new Plan(plan.id, plan.owner, plan.selection, confirmed, outcomes, null));
        release(plan.id);
        done.accept(reply(request, receipt));
    }

    private void dispatch(Session session, Request request, Plan plan, List<? extends Entry> selection, boolean recovering, boolean retry, Consumer<Reply> done) throws IOException {
        Change transfer = null;
        if (plan.inventory()) {
            Step step = plan.steps.getFirst();
            Point p = step.position;
            try (var view = runtime.history().snapshot()) {
                var latest = RetraceHistory.latest(view, null, request.cut(), p.x, p.y, p.z, step.sequence, false);
                if (latest == null || latest.action() != ITEM_TRANSFER || latest.seq() != step.sequence) {
                    busy.remove(plan.id);
                    done.accept(refuse(request, Status.CONFLICT, "Transfer Changed"));
                    return;
                }
                transfer = RetraceHistory.change(latest);
            }
        }
        Change inventory = transfer;
        long validated = runtime.publication();
        if (!context.scheduleIfEnabled(() -> {
            boolean allowed = (!plan.force() || runtime.permitted(session, Action.REPAIR_FORCE_APPLY)) && runtime.canRepair(request.cut(), plan.inventory()) && runtime.permitted(session, request.action()) && (!plan.inventory() || runtime.permitted(session, Action.TRANSFERS));
            Check check;
            try {
                check = allowed ? apply(request, plan, validated, inventory, recovering, runtime.permitted(session, Action.TRANSFERS)) : new Check(plan.steps.size());
            } catch (RuntimeException unavailable) {
                check = new Check(-1);
            }
            List<Step> reviewed = check.reviewed;
            int result = check.result;
            String issue = check.issue;
            Runnable settle = () -> {
                boolean verifying = false;
                try {
                    if (result == UNVERIFIED && retry && runtime.publication() > validated
                            && current(request.cut(), plan, selection == null && plan.groupedBlocks())) {
                        dispatch(session, request, plan, selection, recovering, false, done);
                        verifying = true;
                        return;
                    }
                    if (result == CHUNK_UNLOADED || result == UNVERIFIED || result == AMBIGUOUS || !allowed) {
                        if (plan.pending != null) {
                            save(new Plan(plan.id, plan.owner, plan.selection, plan.steps, plan.outcomes, null));
                            release(plan.id);
                        }
                        String detail = switch (result) {
                            case CHUNK_UNLOADED -> UNLOADED;
                            case AMBIGUOUS -> "Interrupted Group Has Mixed Or Unverified Changes. Inspect It Before Repairing";
                            default -> "Live Block Evidence Is Missing Or Changed";
                        };
                        done.accept(allowed ? refuse(request, Status.CONFLICT, detail) : refuse(request, Status.DENIED, "Capture Settings Or Repair Access Changed"));
                    } else if (result < 0) {
                        if (plan.pending != null) protect(plan, false);
                        done.accept(refuse(request, Status.BUSY, "Repair Requires Reconciliation"));
                    } else if (selection != null) {
                        if (result > 0 && PROVIDER.equals(issue)) {
                            done.accept(refuse(request, Status.UNSUPPORTED, PROVIDER));
                            return;
                        }
                        if (result == 0) save(reviewed == null ? plan : new Plan(plan.id, plan.owner, plan.selection, reviewed, plan.outcomes, null));
                        var receipt = new Receipt(request.cut().tick(), plan.id, 1, null, reviewed == null ? plan.steps.size() : reviewed.size(), result, false);
                        List<Entry> entries = new ArrayList<>();
                        entries.add(receipt);
                        for (Entry entry : selection) {
                            if (entries.size() == request.limit()) break;
                            Change c = (Change) entry;
                            entries.add(new Change(c.tick(), c.sequence(), c.time(), c.x(), c.y(), c.z(), c.actor(), c.action(), c.cause(),
                                c.transfer(), c.before(), c.after(), c.confidence(), c.coverage(), c.actorId(), c.item(),
                                new Impact(c.transfer() == 0 ? c.sequence() : c.transfer(), c.item() == null ? 1 : c.item().amount(), result == 0, result == 0 ? "" : "World Changed")));
                        }
                        done.accept(new Reply(request.action(), request.cut(), Status.OK, Coverage.COMPLETE, 0, issue, entries).checked(request));
                    } else if (result > 0) {
                        save(new Plan(plan.id, plan.owner, plan.selection, plan.steps, plan.outcomes, null));
                        release(plan.id);
                        done.accept(refuse(request, Status.CONFLICT, issue.isBlank() ? "Live State Changed" : issue));
                    } else if (plan.owner.startsWith("group:")) {
                        settle(reviewed == null ? plan : new Plan(plan.id, plan.owner, plan.selection, reviewed, plan.outcomes, plan.pending), request, done);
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

    private static final List<BlockFace> FACES = List.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN);

    private record Write(RepairBlock original, BlockData current, RepairBlock replacement, BlockData target) {}

    private static boolean paired(Block block, BlockData data, Map<Block, Write> writes, boolean restoring) {
        BlockFace direction = RepairBlock.partner(data);
        if (direction == null) return true;
        int y = block.getY() + direction.getModY();
        if (y < block.getWorld().getMinHeight() || y >= block.getWorld().getMaxHeight()) return false;
        Block neighbor = block.getRelative(direction);
        Write change = writes.get(neighbor);
        if (change == null) {
            BlockData unchanged = restoring ? block.getBlockData() : writes.get(block).target;
            return RepairBlock.pair(data, neighbor.getBlockData()) && RepairBlock.pair(unchanged, neighbor.getBlockData());
        }
        return RepairBlock.pair(data, restoring ? change.target : change.current);
    }

    private static String dependency(Block block, Write write, Map<Block, Write> writes) {
        BlockData current = write.current, target = write.target;
        if (current instanceof TNT old && old.isUnstable() || target instanceof TNT next && next.isUnstable()) return "Unstable TNT";
        if ((target instanceof TNT || current instanceof TNT) && (block.isBlockPowered() || block.isBlockIndirectlyPowered())) return "Powered TNT";
        if (current instanceof Bed bed && bed.isOccupied()) return "Occupied Bed";
        if (target.getMaterial().hasGravity()) {
            if (block.getY() == block.getWorld().getMinHeight()) return "Falling Block Without Support";
            Block below = block.getRelative(BlockFace.DOWN);
            if (!(writes.containsKey(below) ? writes.get(below).target.getMaterial() : below.getType()).isSolid()) return "Falling Block Without Support";
        }
        boolean newSupport = false;
        for (BlockFace face : FACES) {
            int y = block.getY() + face.getModY();
            if (y < block.getWorld().getMinHeight() || y >= block.getWorld().getMaxHeight()) continue;
            Block adjacent = block.getRelative(face);
            if (writes.containsKey(adjacent)) {
                if (!writes.get(adjacent).target.getMaterial().isAir()) newSupport = true;
                continue;
            }
            var material = adjacent.getType();
            if (material.isAir()) continue;
            if (face == BlockFace.UP && material.hasGravity() && !target.getMaterial().isSolid()) return "A Falling Block Depends On This Block";
            if (current.getMaterial().isOccluding() == target.getMaterial().isOccluding() && current.getMaterial().isSolid() == target.getMaterial().isSolid()) continue;
            if (!material.isOccluding()) {
                var other = adjacent.getBlockData();
                if (other instanceof MultipleFacing || other instanceof Wall || other instanceof FaceAttachable || adjacent.isBlockPowered())
                    return "A Neighbor May Depend On This Block";
            }
        }
        if (!newSupport && !target.getMaterial().isAir() && !target.isSupported(block)) return "Missing Block Support";
        return "";
    }

    private record Check(int result, String issue, List<Step> reviewed) {
        Check(int result, String issue) { this(result, issue, null); }
        Check(int result) { this(result, ""); }
    }

    private static String coordinate(Block block) {
        return block.getX() + ", " + block.getY() + ", " + block.getZ();
    }

    private Check apply(Request request, Plan plan, long validated, Change inventory, boolean recovering, boolean containers) {
        World world = Bukkit.getWorld(request.cut().dimension());
        if (world == null || RetraceRuntime.space(world).id() != request.cut().incarnation()) return new Check(plan.steps.size());
        String principal = plan.owner.startsWith("group:") ? plan.owner.substring(6) : plan.owner;
        UUID actor = principal.equals("operator") ? runtime.authority() : UUID.fromString(principal.substring(7));
        for (Step step : plan.steps) {
            Point p = step.position;
            if (!world.isChunkLoaded(p.x >> 4, p.z >> 4)) return new Check(CHUNK_UNLOADED);
            for (int x = (p.x - 2) >> 4; x <= (p.x + 2) >> 4; x++) {
                for (int z = (p.z - 2) >> 4; z <= (p.z + 2) >> 4; z++) if (!world.isChunkLoaded(x, z)) return new Check(CHUNK_UNLOADED);
            }
        }
        var checked = new HashSet<Cell>();
        if (inventory != null) {
            Point p = plan.steps.getFirst().position;
            Block block = world.getBlockAt(p.x, p.y, p.z);
            UUID mutation = request.params() instanceof Repair repair ? repair.mutationId() : null;
            if (!runtime.clean(block, validated, checked)) return new Check(UNVERIFIED);
            return new Check(runtime.reverse(block, inventory, actor, mutation, validated) ? 0 : 1);
        }
        boolean preview = request.action() == Action.PREVIEW;
        boolean grouped = !preview && plan.groupedBlocks();
        UUID mutation = preview ? null : ((Repair) request.params()).mutationId();
        var chunks = new HashSet<Chunk>();
        var writes = new LinkedHashMap<Block, Write>();
        var reviewed = new ArrayList<Step>();
        var content = context.getService(CustomContentService.class);
        boolean force = plan.force();
        boolean undo = request.action() == Action.UNDO;
        int conflicts = 0, completed = 0, overrides = 0, missing = 0, restoredInventories = 0;
        String issue = "", example = "";
        for (Step step : plan.steps) {
            Point p = step.position;
            Block block = world.getBlockAt(p.x, p.y, p.z);
            RepairBlock expected = RepairBlock.read(undo ? step.after : step.before);
            RepairBlock replacement = RepairBlock.read(undo ? step.before : step.after);
            BlockData current = block.getBlockData();
            BlockData target;
            try {
                target = Bukkit.createBlockData(replacement.data());
            } catch (IllegalArgumentException unknown) {
                if (conflicts++ == 0) issue = "This Server Cannot Read The Recorded Block State";
                continue;
            }
            String provider = content == null ? "" : content.historyBlock(block);
            if (!runtime.clean(block, validated, checked, plan.groupedBlocks(), !provider.isEmpty())) return new Check(UNVERIFIED);
            if (grouped) chunks.add(block.getChunk());
            var state = RepairBlock.tile(current) ? block.getState() : null;
            boolean storage = state instanceof InventoryHolder;
            boolean targetTile = RepairBlock.tile(target);
            boolean targetStorage = targetTile && target.createBlockState() instanceof InventoryHolder;
            boolean authorized = containers && runtime.settings().containers();
            if ((storage || targetStorage) && !authorized) {
                if (conflicts++ == 0) issue = "Container Capture And Access Required";
                continue;
            }
            if (storage && (RepairBlock.pendingLoot(state) || !RepairBlock.inventory(state).getViewers().isEmpty())) {
                if (conflicts++ == 0) issue = "Container Is Open Or Has Unopened Loot";
                continue;
            }
            var live = new RepairBlock(current.getAsString(), state == null ? "" : RepairBlock.capture(state, authorized), provider);
            if (state != null && live.tile().isEmpty()) {
                if (conflicts++ == 0) issue = "Cannot Back Up The Live Block Entity";
                continue;
            }
            boolean missingProvider = expected.provider().equals("required") ? provider.isEmpty() : !expected.provider().equals(provider);
            if (missingProvider || !replacement.available(content, target) || !live.available(content, current)) {
                if (conflicts++ == 0) issue = PROVIDER;
                continue;
            }
            if (recovering && grouped && live.equals(replacement)) {
                completed++;
                continue;
            }
            boolean mismatch = preview ? !live.data().equals(expected.data()) : !live.equals(expected);
            if (mismatch && !(preview && force)) {
                if (conflicts++ == 0) issue = preview ? "The Block Has Changed Since This Edit" : "The Block Or Its Contents Changed Since Review";
                continue;
            }
            boolean noTile = targetTile && replacement.tile().isEmpty();
            boolean full = storage && !RepairBlock.inventory(state).isEmpty() && !live.tile().equals(replacement.tile());
            if (preview && !force && (noTile || full)) {
                if (conflicts++ == 0) issue = full ? "Container Still Holds Items"
                    : targetStorage ? "Missing Inventory Snapshot" : "Missing Block Entity Snapshot";
                continue;
            }
            if (preview && live.equals(replacement)) continue;
            if (noTile) missing++;
            if (targetStorage && !noTile) restoredInventories++;
            if (preview && force && (mismatch || full || noTile)) {
                overrides++;
                if (example.isEmpty()) example = coordinate(block) + " • " + current.getMaterial().getKey().getKey() + " → " + target.getMaterial().getKey().getKey();
            }
            writes.put(block, new Write(live, current, replacement, target));
            if (preview) reviewed.add(new Step(p, live.packed(), replacement.packed(), step.sequence));
        }
        if (grouped && recovering) {
            int marked = 0;
            for (var chunk : chunks) if (mutation.toString().equals(chunk.getPersistentDataContainer().get(APPLIED, PersistentDataType.STRING))) marked++;
            if (marked != 0 || completed != 0 || conflicts != 0) {
                if (completed != plan.steps.size() || marked != chunks.size()) return new Check(AMBIGUOUS);
                var restored = new LinkedHashMap<Block, Step>();
                for (Step step : plan.steps) {
                    Point p = step.position;
                    restored.put(world.getBlockAt(p.x, p.y, p.z), step);
                }
                if (!runtime.reserve(restored.keySet(), false)) return new Check(-1);
                restored.forEach((block, step) -> runtime.repaired(block, RepairBlock.read(undo ? step.after : step.before), RepairBlock.read(undo ? step.before : step.after).data(), actor, mutation));
                return new Check(0);
            }
        }
        if (conflicts > 0) return new Check(conflicts, issue);
        if (writes.isEmpty()) return new Check(plan.steps.size(), UNCHANGED);
        for (var entry : writes.entrySet()) {
            Block block = entry.getKey();
            Write write = entry.getValue();
            if (!paired(block, write.current, writes, false) || !paired(block, write.target, writes, true))
                return new Check(1, "Select The Whole Structure");
            String reason = dependency(block, write, writes);
            if (!reason.isEmpty()) {
                if (!force) return new Check(1, reason);
                if (example.isEmpty()) example = reason + " At " + coordinate(block);
            }
        }
        if (!runtime.reserve(writes.keySet(), preview)) return new Check(plan.steps.size(), "History Storage Or Capture Is Busy");
        if (preview) {
            var notes = new ArrayList<String>();
            if (overrides > 0) notes.add("Overwriting " + overrides + (overrides == 1 ? " Location" : " Locations"));
            if (!example.isEmpty()) notes.add(example);
            if (missing > 0) notes.add("Missing Inventory Or Block Entity Data At " + missing + " Locations. Only The Block Will Be Restored");
            if (restoredInventories > 0) notes.add("Recorded Inventories To Restore • " + restoredInventories);
            return new Check(0, String.join(" • ", notes), List.copyOf(reviewed));
        }
        var started = new ArrayList<Block>();
        var defaults = new HashMap<Point, String>();
        try {
            for (var entry : writes.entrySet()) {
                Block block = entry.getKey();
                Write write = entry.getValue();
                started.add(block);
                write.replacement.write(block, write.target, content, write.original.provider());
            }
            for (var entry : writes.entrySet()) {
                Block block = entry.getKey();
                Write write = entry.getValue();
                if (!block.getBlockData().getAsString().equals(write.target.getAsString()))
                    throw new IllegalStateException("Repair Result Changed");
                if (RepairBlock.tile(write.target)) {
                    String saved = RepairBlock.capture(block.getState(), containers);
                    if (saved.isEmpty() || !write.replacement.tile().isEmpty() && !saved.equals(write.replacement.tile()))
                        throw new IllegalStateException("Block Entity Did Not Settle");
                    if (write.replacement.tile().isEmpty()) {
                        var point = new Point(block.getX(), block.getY(), block.getZ());
                        defaults.put(point, new RepairBlock(write.replacement.data(), saved, write.replacement.provider()).packed());
                    }
                }
            }
            for (var chunk : chunks) chunk.getPersistentDataContainer().set(APPLIED, PersistentDataType.STRING, mutation.toString());
        } catch (RuntimeException failed) {
            for (Block block : started.reversed()) {
                Write write = writes.get(block);
                try {
                    write.original.write(block, write.current, content, content == null ? "" : content.historyBlock(block));
                } catch (RuntimeException rollback) {
                    failed.addSuppressed(rollback);
                }
            }
            Log.error("Repair Could Not Settle", failed);
            if (failed.getSuppressed().length != 0) throw failed;
            return new Check(plan.steps.size(), "Block Data Could Not Be Restored");
        }
        writes.forEach((block, write) -> runtime.repaired(block, write.original, write.replacement.data(), actor, mutation));
        if (defaults.isEmpty()) return new Check(0);
        for (Step step : plan.steps) {
            String actual = defaults.get(step.position);
            reviewed.add(actual == null ? step : new Step(step.position, undo ? actual : step.before, undo ? step.after : actual, step.sequence));
        }
        return new Check(0, "", List.copyOf(reviewed));
    }
}
