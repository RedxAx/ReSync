package restudio.resync.modules;

import restudio.resync.Log;
import restudio.resync.core.Session;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.modules.RepairJournal.Mutations;
import restudio.resync.modules.RetraceHistory.Space;
import restudio.resync.modules.RetraceStore.Edit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;

import static restudio.resync.protocol.Retrace.*;

final class RepairJobs {
    private final Path folder;
    private final ModuleContext context;
    private final RetraceRuntime runtime;
    private final Executor writer;
    private final RetraceRepairs repairs;
    private final LinkedHashMap<UUID, RepairJournal> recent = new LinkedHashMap<>();
    private RepairJournal active;
    private record MutationIndex(List<Mutations> source, Map<Long, UUID> tokens) {}
    private volatile MutationIndex lastIndex;

    RepairJobs(Path folder, ModuleContext context, RetraceRuntime runtime, Executor writer, RetraceRepairs repairs) {
        this.folder = folder;
        this.context = context;
        this.runtime = runtime;
        this.writer = writer;
        this.repairs = repairs;
    }

    void recover() {
        if (!Files.exists(folder)) return;
        try {
            MigrationPaths.requireDirectory(folder, "Retrace Repairs");
            try (var files = Files.newDirectoryStream(folder, "*.job")) {
                for (Path file : files) {
                    try {
                        var job = RepairJournal.load(file);
                        if (job.snapshot().active()) {
                            job.interrupt();
                            job.save(folder);
                        }
                        recent.put(job.id, job);
                    } catch (IOException | RuntimeException damaged) {
                        Log.error("Repair Journal Could Not Be Recovered", damaged);
                    }
                }
            }
            var sorted = recent.values().stream().sorted(Comparator.comparingLong(job -> job.updated)).toList();
            for (var job : sorted) recent.putLast(job.id, job);
        } catch (IOException | RuntimeException error) {
            Log.error("Repair Catalog Could Not Be Recovered", error);
        }
    }

    private Reply list(Request request, String owner, boolean containers) {
        List<Entry> entries = new ArrayList<>();
        long next = 0;
        int available = MAX_BYTES - 2048;
        long i = 0;
        for (var job : recent.reversed().values()) {
            if (!job.owner.equals(owner) || job.containers && !containers || !request.cut().sameWorld(job.selection.cut())) continue;
            if (i++ < request.after()) continue;
            RepairJob item = job.snapshot();
            available -= 3072 + item.detail().length() * 4 + ((RepairScope) item.selection().params()).visible().size() * 10;
            if (entries.size() == request.limit() || available < 0) {
                next = i - 1;
                break;
            }
            entries.add(item);
        }
        return RetraceHistory.success(request, Coverage.COMPLETE, next, entries);
    }

    Reply request(Session session, Request request, List<Space> worlds, boolean containers, boolean force) throws IOException {
        String owner = RetraceRepairs.owner(session);
        if (!request.cut().authority().equals(runtime.authority())) return refuse(request, Status.STALE, "History Authority Changed");
        if (request.action() == Action.REPAIR_JOBS) return list(request, owner, containers);
        if (request.action() == Action.REPAIR_SELECTION || request.action() == Action.REPAIR_TIMELINE) {
            if (active != null) return refuse(request, Status.BUSY, "Another Repair Is Active");
            if (!runtime.history().valid(request.cut(), worlds)) return refuse(request, Status.STALE, "Unknown Committed Cut");
            var scope = (RepairScope) request.params();
            if (scope.force() && !force) return refuse(request, Status.DENIED, "Force Repair Permission Required");
            boolean privateItems = !Integer.valueOf(BLOCK_CHANGE).equals(scope.filter().action()) && containers;
            var job = new RepairJournal(owner, request.selection(), privateItems);
            boolean timeline = request.action() == Action.REPAIR_TIMELINE;
            var prior = priorRepairs(recent.reversed().values(), owner, request);
            long count = 0;
            for (var entry : prior) count += (long) entry.groups() * entry.commands().size();
            if (count > 65536) return refuse(request, Status.UNSUPPORTED, "Too Many Previous Repairs In This Selection");
            job.save(folder);
            recent.put(job.id, job);
            active = job;
            new Search(job, session, worlds, containers, timeline, prior).read(0);
            return reply(request, job);
        }
        Repair control = (Repair) request.params();
        var job = recent.get(control.operation());
        if (job == null || !owner.equals(job.owner) || job.containers && !containers || !job.selection.cut().equals(request.cut())
                || !job.selection.bounds().equals(request.bounds())) return refuse(request, Status.DENIED, "Repair Unavailable");
        if (job.snapshot().force() && !force && request.action() != Action.REPAIR_JOB && request.action() != Action.REPAIR_CANCEL)
            return refuse(request, Status.DENIED, "Force Repair Permission Required");
        if (request.action() == Action.REPAIR_JOB || job.duplicate(request)) return reply(request, job);
        if (!job.accepts(request.action()) || job.revision != control.revision()) return refuse(request, Status.CONFLICT, "Repair Has Changed");
        boolean starting = request.action() != Action.REPAIR_CANCEL && request.action() != Action.REPAIR_PAUSE;
        if (starting && active != null) return refuse(request, Status.BUSY, "Another Repair Is Active");
        if (starting && !runtime.history().valid(request.cut(), worlds)) return refuse(request, Status.STALE, "Unknown Committed Cut");
        job.control(request);
        try {
            job.save(folder);
            recent.putLast(job.id, job);
        } catch (IOException | RuntimeException error) {
            failed(job, error);
            return refuse(request, Status.FAILED, "Repair Could Not Be Saved");
        }
        if (starting) {
            active = job;
            enqueue(job, () -> advance(job, session));
        } else if (job.state == RepairState.CANCELLED && active == job) active = null;
        return reply(request, job);
    }

    static List<Mutations> priorRepairs(Iterable<RepairJournal> journals, String owner, Request request) {
        if (request.action() != Action.REPAIR_TIMELINE) return List.of();
        var scope = (RepairScope) request.params();
        var result = new ArrayList<Mutations>();
        for (var job : journals) {
            if (job.state != RepairState.COMPLETE || job.changed == 0 || job.changed != job.eligible || job.conflicts != 0 || job.unsupported != 0
                    || !job.owner.equals(owner) || !request.cut().sameWorld(job.selection.cut())
                    || !request.bounds().equals(job.selection.bounds())) continue;
            var previous = (RepairScope) job.selection.params();
            if (previous.timeline() && previous.playersOnly() == scope.playersOnly() && previous.filter().from() == scope.filter().from()) result.add(job.mutations());
        }
        return List.copyOf(result);
    }

    private static Reply reply(Request request, RepairJournal job) {
        return RetraceHistory.success(request, Coverage.COMPLETE, 0, List.of(job.snapshot()));
    }

    @FunctionalInterface
    private interface Work { void run() throws IOException; }

    private void enqueue(RepairJournal job, Work work) {
        try {
            writer.execute(() -> {
                if (active != job) return;
                try {
                    work.run();
                } catch (IOException | RuntimeException failure) {
                    failed(job, failure);
                }
            });
        } catch (RejectedExecutionException full) {
            context.scheduleIfEnabled(() -> enqueue(job, work));
        }
    }

    private void failed(RepairJournal job, Exception error) {
        Log.error("Repair Interrupted", error);
        if (active == job) active = null;
        recent.remove(job.id);
        try {
            var durable = RepairJournal.load(folder.resolve(job.id + ".job"));
            durable.interrupt();
            recent.put(durable.id, durable);
        } catch (IOException | RuntimeException failure) {
            Log.error("Repair Journal Unavailable", failure);
        }
    }

    private void finish(RepairJournal job, RepairState state, String detail) throws IOException {
        job.state = state;
        job.detail = detail;
        job.revision++;
        job.save(folder);
        active = null;
    }

    private final class Search {
        final RepairJournal job;
        final Session session;
        final List<Space> worlds;
        final boolean containers;
        final RepairGroups plan = new RepairGroups();
        final Set<Long> visible;
        final Filter filter;
        final RepairScope scope;
        final boolean timeline;
        final List<Mutations> prior;
        Map<Long, UUID> mutations;
        Predicate<Edit> matches;

        Search(RepairJournal job, Session session, List<Space> worlds, boolean containers, boolean timeline, List<Mutations> prior) {
            this.timeline = timeline;
            this.prior = prior;
            this.job = job;
            this.session = session;
            this.worlds = worlds;
            this.containers = containers;
            scope = (RepairScope) job.selection.params();
            visible = new HashSet<>(scope.visible());
            filter = scope.filter();
        }

        private UUID mutation(long key) {
            if (mutations == null) {
                var cached = lastIndex;
                if (cached != null && cached.source.equals(prior)) mutations = cached.tokens;
                else {
                    mutations = new HashMap<>();
                    for (var entry : prior) entry.collect(mutations);
                    lastIndex = new MutationIndex(prior, mutations);
                }
            }
            return mutations.get(key);
        }

        void read(long cursor) {
            var page = new Request(Action.INSPECT, job.selection.cut(), job.selection.bounds(), cursor, MAX_ENTRIES, filter);
            runtime.query(() -> {
                if (cursor == 0) {
                    Predicate<Edit> text = runtime.names.filter(scope.text());
                    matches = plan.filter(scope, page.cut().authority(), text, prior.isEmpty() ? null : this::mutation);
                }
                Reply result;
                var history = runtime.history();
                try (var snapshot = history.snapshot()) {
                    result = history.read(snapshot, page, worlds, List.of(Action.INSPECT), containers, matches, marker -> plan.excludeGap(marker, scope.force()));
                }
                if (result.status() != Status.OK || result.coverage() != Coverage.COMPLETE && result.coverage() != Coverage.EMPTY) {
                    if (!result.message().isBlank()) return new Progress(0, result.message());
                    return new Progress(0, switch (result.coverage()) {
                        case HIDDEN -> "Container Access Is Required To Check Item Transfers";
                        case UNSEEN -> "No History Was Recorded In This Area";
                        case STALE -> "History Has Changed. Refresh The Map";
                        default -> "History Could Not Be Verified For This Time And Area";
                    });
                }
                boolean limited = !scope.visible().isEmpty();
                try {
                    for (Entry entry : result.entries()) {
                        Change change = (Change) entry;
                        if (!limited || visible.remove(change.sequence())) plan.add(change);
                    }
                    if (result.next() != 0) return new Progress(result.next(), "");
                    if (!visible.isEmpty()) return new Progress(0, "One Or More Selected Changes Are Unavailable");
                    plan.partition(scope.force());
                    return new Progress(0, "");
                } catch (IllegalArgumentException invalid) {
                    return new Progress(0, invalid.getMessage());
                }
            }).whenComplete((progress, error) -> enqueue(job, () -> {
                job.selected = plan.selected();
                if (error != null || !progress.failure.isEmpty()) {
                    finish(job, RepairState.FAILED, error == null ? progress.failure : "History Could Not Be Read");
                } else if (progress.next != 0) {
                    if (progress.next <= cursor) throw new IOException("Repair Search Did Not Advance");
                    if (!context.scheduleIfEnabled(() -> {
                        boolean allowed = runtime.enabled() && runtime.permitted(session, Action.REPAIR_SELECTION)
                            && (!job.containers || runtime.permitted(session, Action.TRANSFERS));
                        enqueue(job, () -> {
                            if (allowed) read(progress.next);
                            else finish(job, RepairState.FAILED, "Repair Access Changed");
                        });
                    })) throw new IOException("Repair Search Interrupted");
                } else {
                    job.unsupported = plan.unsupported();
                    job.detail = plan.reason();
                    job.total = plan.groups().size();
                    job.state = RepairState.CHECKING;
                    check();
                }
            }));
        }

        private record Progress(long next, String failure) {}

        void check() throws IOException {
            if (job.completed == job.total) {
                if (timeline && job.total > 0 && job.eligible == 0 && job.conflicts == 0 && job.unsupported == 0 && job.detail.isEmpty())
                    finish(job, RepairState.READY, RetraceRepairs.UNCHANGED);
                else if (job.eligible == 0) finish(job, RepairState.FAILED, job.detail.isEmpty() ? "No Eligible Changes" : job.detail);
                else finish(job, RepairState.READY, job.detail);
                return;
            }
            var preview = new Request(Action.PREVIEW, job.selection.cut(), job.selection.bounds(), 0, 1, filter);
            var events = plan.groups().get(job.completed);
            repairs.prepare(session, preview, job.nextGroup(), "group:" + job.owner, events, containers, scope.force(), plan::includesRepair, result -> enqueue(job, () -> {
                if (result.status() == Status.DENIED || result.status() == Status.FAILED || result.status() == Status.BUSY) {
                    finish(job, RepairState.FAILED, result.message());
                    return;
                }
                if (result.message().equals(RetraceRepairs.UNCHANGED)) {
                    job.completed++;
                    check();
                    return;
                }
                if (result.status() == Status.CONFLICT && result.message().equals(RetraceRepairs.UNLOADED)) {
                    job.conflicts += events.size();
                    finish(job, RepairState.FAILED, result.message());
                    return;
                }
                Receipt receipt = result.entries().isEmpty() ? null : (Receipt) result.entries().getFirst();
                if (receipt == null || receipt.conflicts() > 0) {
                    if ((receipt == null || receipt.conflicts() < receipt.affected()) && plan.split(job.completed)) {
                        job.total++;
                        check();
                        return;
                    }
                    if (result.status() == Status.UNSUPPORTED) {
                        job.unsupported += events.size();
                        if (!job.detail.contains(result.message())) job.detail += (job.detail.isEmpty() ? "" : ". ") + result.message();
                        job.completed++;
                        check();
                        return;
                    }
                    if (job.conflicts == 0) {
                        var point = events.getFirst();
                        String reason = result.message().isEmpty() ? "Live State Or Neighbor Conflict" : result.message();
                        job.detail += (job.detail.isEmpty() ? "" : ". ") + reason + " At " + point.x() + ", " + point.y() + ", " + point.z();
                    }
                    job.conflicts += receipt == null ? events.size() : receipt.affected();
                } else {
                    if (!result.message().isBlank() && job.detail.length() < 2048) {
                        job.detail += (job.detail.isEmpty() ? "" : "\n") + result.message();
                    }
                    job.include(receipt);
                }
                job.completed++;
                check();
            }));
        }
    }

    private void advance(RepairJournal job, Session session) throws IOException {
        if (job.state == RepairState.PAUSING || job.state == RepairState.CANCELLING) {
            finish(job, job.state == RepairState.PAUSING ? RepairState.PAUSED : RepairState.CANCELLED, job.detail);
            return;
        }
        Request group = job.next();
        if (group == null) {
            finish(job, RepairState.COMPLETE, job.detail);
            return;
        }
        repairs.execute(session, group, "group:" + job.owner, job.containers, result -> enqueue(job, () -> {
            if (result.status() == Status.OK) job.settle((Receipt) result.entries().getFirst());
            else if (result.status() == Status.CONFLICT) {
                job.settle(null);
                if (job.detail.isEmpty()) job.detail = result.message();
            } else {
                finish(job, RepairState.INTERRUPTED, result.message().isBlank() ? "Resume To Verify The Last Group" : result.message());
                return;
            }
            job.save(folder);
            advance(job, session);
        }));
    }
}
