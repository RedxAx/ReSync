package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Receipt;
import restudio.resync.protocol.Retrace.Repair;
import restudio.resync.protocol.Retrace.RepairJob;
import restudio.resync.protocol.Retrace.RepairState;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class RepairJournal {
    private static final int LIMIT = 4 << 20;
    private static final int VERSION = 1;

    private record Command(Action action, long revision) {}
    private record Group(int count, long revision) {
        boolean eligible(Action action) {
            return switch (action) {
                case REPAIR_APPLY, REPAIR_FORCE_APPLY -> revision == 1;
                case REPAIR_UNDO -> revision % 2 == 0;
                case REPAIR_REDO -> revision > 1 && revision % 2 == 1;
                default -> false;
            };
        }
    }

    final UUID id;
    final String owner;
    final Request selection;
    final boolean containers;
    private final List<Group> groups = new ArrayList<>();
    private final Map<UUID, Command> commands = new HashMap<>();
    private int cursor;
    long revision = 1;
    UUID mutation;
    Action action = Action.REPAIR_SELECTION;
    RepairState state = RepairState.SEARCHING;
    int selected, eligible, unsupported, conflicts, total, completed, changed, undoable, redoable;
    String detail = "";
    long updated;

    RepairJournal(String owner, Request selection, boolean containers) {
        this(UUID.randomUUID(), owner, selection, containers);
    }

    private RepairJournal(UUID id, String owner, Request selection, boolean containers) {
        this.id = id;
        this.owner = owner;
        this.selection = selection;
        this.containers = containers;
        mutation = id;
    }

    RepairJob snapshot() {
        return new RepairJob(id, revision, mutation, selection, action, state, selected, eligible, unsupported, conflicts,
            total, completed, changed, undoable, redoable, detail);
    }

    UUID groupId(int position) {
        return UUID.nameUUIDFromBytes((id + "/" + position).getBytes(StandardCharsets.UTF_8));
    }

    UUID nextGroup() { return groupId(groups.size()); }

    void include(Receipt receipt) {
        if (!nextGroup().equals(receipt.operation()) || receipt.revision() != 1 || receipt.conflicts() != 0 || receipt.affected() <= 0)
            throw new IllegalArgumentException("Invalid Repair Preview");
        groups.add(new Group(receipt.affected(), 1));
        eligible += receipt.affected();
    }

    boolean duplicate(Request request) {
        Repair repair = (Repair) request.params();
        Command previous = commands.get(repair.mutationId());
        if (previous == null) return false;
        if (!previous.equals(new Command(request.action(), repair.revision()))) throw new IllegalArgumentException("Repair Mutation Already Used");
        return true;
    }

    boolean accepts(Action next) {
        boolean resting = state == RepairState.COMPLETE || state == RepairState.CANCELLED || state == RepairState.FAILED;
        return switch (next) {
            case REPAIR_APPLY, REPAIR_FORCE_APPLY -> state == RepairState.READY && eligible > 0
                && snapshot().force() == (next == Action.REPAIR_FORCE_APPLY);
            case REPAIR_UNDO -> resting && undoable > 0;
            case REPAIR_REDO -> resting && redoable > 0;
            case REPAIR_PAUSE -> state == RepairState.RUNNING;
            case REPAIR_CANCEL -> state == RepairState.RUNNING || state == RepairState.PAUSED || state == RepairState.CHECKING
                || state == RepairState.SEARCHING || state == RepairState.READY;
            case REPAIR_RESUME -> state == RepairState.PAUSED || state == RepairState.INTERRUPTED;
            default -> false;
        };
    }

    void control(Request request) {
        Repair repair = (Repair) request.params();
        if (repair.revision() != revision || !accepts(request.action()) || commands.size() >= 8192) throw new IllegalArgumentException("Repair Revision Changed");
        commands.put(repair.mutationId(), new Command(request.action(), revision++));
        switch (request.action()) {
            case REPAIR_PAUSE -> state = RepairState.PAUSING;
            case REPAIR_CANCEL -> state = state == RepairState.RUNNING ? RepairState.CANCELLING : RepairState.CANCELLED;
            case REPAIR_RESUME -> {
                if (state == RepairState.INTERRUPTED) detail = "";
                state = RepairState.RUNNING;
            }
            default -> {
                action = request.action();
                mutation = repair.mutationId();
                state = RepairState.RUNNING;
                total = 0;
                completed = 0;
                changed = 0;
                conflicts = 0;
                detail = "";
                for (Group group : groups) if (group.eligible(action)) total++;
                cursor = action == Action.REPAIR_UNDO ? groups.size() - 1 : 0;
            }
        }
    }

    private static UUID token(UUID id, UUID command, int index) {
        return UUID.nameUUIDFromBytes((id + "/" + command + "/" + index).getBytes(StandardCharsets.UTF_8));
    }

    record Mutations(UUID id, int groups, List<UUID> commands) {
        void collect(Map<Long, UUID> index) {
            for (var command : commands) {
                for (int i = 0; i < groups; i++) {
                    UUID mutation = token(id, command, i);
                    index.put(mutation.getLeastSignificantBits(), mutation);
                }
            }
        }
    }

    Mutations mutations() {
        var ids = new ArrayList<UUID>();
        commands.forEach((key, command) -> {
            switch (command.action) {
                case REPAIR_APPLY, REPAIR_UNDO, REPAIR_REDO -> ids.add(key);
                default -> {}
            }
        });
        return new Mutations(id, groups.size(), List.copyOf(ids));
    }

    Request next() {
        while (cursor >= 0 && cursor < groups.size()) {
            Group group = groups.get(cursor);
            if (group.eligible(action)) {
                Action target = switch (action) {
                    case REPAIR_APPLY, REPAIR_FORCE_APPLY -> Action.EXECUTE;
                    case REPAIR_UNDO -> Action.UNDO;
                    case REPAIR_REDO -> Action.REDO;
                    default -> throw new IllegalStateException("Invalid Repair Action");
                };
                UUID token = token(id, mutation, cursor);
                return new Request(target, selection.cut(), selection.bounds(), 0, 1, new Repair(groupId(cursor), group.revision, token));
            }
            cursor += action == Action.REPAIR_UNDO ? -1 : 1;
        }
        return null;
    }

    void settle(Receipt receipt) {
        Group group = groups.get(cursor);
        if (receipt == null) conflicts += group.count;
        else {
            Repair expected = (Repair) next().params();
            if (!receipt.applied() || !expected.operation().equals(receipt.operation()) || !expected.mutationId().equals(receipt.mutationId())
                    || receipt.revision() != group.revision + 1 || receipt.affected() != group.count) throw new IllegalStateException("Invalid Group Receipt");
            groups.set(cursor, new Group(group.count, receipt.revision()));
            changed += group.count;
            undoable += action == Action.REPAIR_UNDO ? -group.count : group.count;
            if (action == Action.REPAIR_UNDO) redoable += group.count;
            if (action == Action.REPAIR_REDO) redoable -= group.count;
        }
        cursor += action == Action.REPAIR_UNDO ? -1 : 1;
        completed++;
    }

    void interrupt() {
        if (!snapshot().active()) return;
        revision++;
        state = action == Action.REPAIR_SELECTION ? RepairState.FAILED : RepairState.INTERRUPTED;
        detail = action == Action.REPAIR_SELECTION ? "Preview Interrupted. Check The Selection Again" : "Interrupted. Resume To Verify The Last Group";
    }

    private static void write(ReBit.Writer writer, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writer.number(bytes.length);
        writer.bytes(bytes);
    }

    private static String read(ReBit.Reader reader) {
        return new String(reader.bytes(reader.size(LIMIT)), StandardCharsets.UTF_8);
    }

    void save(Path folder) throws IOException {
        updated = System.currentTimeMillis();
        var out = new ReBit.Writer(LIMIT);
        out.number(VERSION);
        out.number(updated);
        write(out, owner);
        out.number(containers ? 1 : 0);
        write(out, Retrace.encode(new Reply(Action.REPAIR_JOB, selection.cut(), Status.OK, Coverage.COMPLETE, 0, "", List.of(snapshot()))));
        out.signed(cursor);
        out.number(groups.size());
        for (Group group : groups) {
            out.number(group.count);
            out.number(group.revision);
        }
        out.number(commands.size());
        for (var entry : commands.entrySet()) {
            out.fixed64(entry.getKey().getMostSignificantBits());
            out.fixed64(entry.getKey().getLeastSignificantBits());
            out.number(entry.getValue().action.ordinal());
            out.number(entry.getValue().revision);
        }
        byte[] body = out.toByteArray();
        var record = new ReBit.Writer(LIMIT + 32);
        RetraceBlocks.Digest.of(body).write(record);
        Files.createDirectories(folder);
        MigrationPaths.requireDirectory(folder, "Retrace Repairs");
        AtomicFiles.write(folder.resolve(id + ".job"), record.withSuffix(body));
    }

    static RepairJournal load(Path file) throws IOException {
        byte[] data = RetraceManifest.fileBytes(file, LIMIT + 32);
        var in = new ReBit.Reader(data, LIMIT + 32);
        if (!RetraceBlocks.Digest.read(in).equals(RetraceBlocks.Digest.of(data, 32, data.length - 32)) || in.number() != VERSION)
            throw new IOException("Invalid Repair Journal");
        long updated = in.number();
        String owner = read(in);
        boolean containers = in.size(1) != 0;
        RepairJob snapshot = (RepairJob) Retrace.decodeReply(read(in)).entries().getFirst();
        if (!file.getFileName().toString().equals(snapshot.operation() + ".job")) throw new IOException("Repair Journal Identity Mismatch");
        var job = new RepairJournal(snapshot.operation(), owner, snapshot.selection(), containers);
        job.updated = updated;
        job.revision = snapshot.revision();
        job.mutation = snapshot.mutationId();
        job.action = snapshot.action();
        job.state = snapshot.state();
        job.selected = snapshot.selected();
        job.eligible = snapshot.eligible();
        job.unsupported = snapshot.unsupported();
        job.conflicts = snapshot.conflicts();
        job.total = snapshot.groups();
        job.completed = snapshot.completed();
        job.changed = snapshot.changed();
        job.undoable = snapshot.undoable();
        job.redoable = snapshot.redoable();
        job.detail = snapshot.detail();
        job.cursor = Math.toIntExact(in.signed());
        for (int count = in.size(1 << 18); count > 0; count--) job.groups.add(new Group(in.size(RetraceRepairs.STEPS_PER_TICK), in.number()));
        for (int count = in.size(8192); count > 0; count--) {
            UUID token = new UUID(in.fixed64(), in.fixed64());
            job.commands.put(token, new Command(Action.values()[in.size(Action.values().length - 1)], in.number()));
        }
        if (in.remaining() != 0) throw new IOException("Invalid Repair Journal");
        return job;
    }
}
