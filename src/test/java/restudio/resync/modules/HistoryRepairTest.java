package restudio.resync.modules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.resync.modules.RetraceHistory.Cell;
import restudio.resync.modules.RetraceHistory.Evidence;
import restudio.resync.modules.RetraceHistory.Observation;
import restudio.resync.modules.RetraceHistory.Space;
import restudio.resync.modules.RetraceRepairs.Step;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.RetraceSection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static restudio.resync.protocol.Retrace.*;

class HistoryRepairTest {
    private static final String TNT = "minecraft:tnt[unstable=false]";
    private static final String STONE = "minecraft:cobblestone";
    private static final List<String> PALETTE = List.of("minecraft:air", STONE, TNT);
    private static final Bounds AREA = new Bounds(0, -64, 0, 24, 319, 0);
    private final UUID server = UUID.randomUUID(), player = UUID.randomUUID();
    private final Space world = new Space(UUID.randomUUID(), 1, "world", new Bounds(-30000000, -64, -30000000, 29999999, 319, 29999999));
    private final int[][] blocks = new int[2][RetraceSection.CELLS];
    private long tick;
    private Cut cut;
    private long later;
    @TempDir Path folder;

    @Test
    void playersOnlyIncludesTheMatchingRepairAfterRestart() throws IOException {
        var original = repairHouse();
        try (var history = new RetraceHistory(folder, server)) {
            var ordinary = read(history, Action.REPAIR_SELECTION, later, List.of(original), "operator");
            assertEquals(2, ordinary.selected());
            var blocked = preview(history, ordinary);
            assertEquals(Status.CONFLICT, blocked.status());
            assertEquals("A Later Change Affects This Selection", blocked.detail());
            var foreign = read(history, Action.REPAIR_TIMELINE, later, List.of(original), "another");
            assertEquals(2, foreign.selected());
            assertEquals(Status.CONFLICT, preview(history, foreign).status());

            var timeline = read(history, Action.REPAIR_TIMELINE, later, List.of(original), "operator");
            assertEquals(27, timeline.selected());
            var next = apply(history, timeline, later);
            assertLayout(true);
            var saved = reload(next.job());
            assertEquals(24, saved.undoable);
            execute(history, saved, next.groups(), Action.REPAIR_UNDO);
            assertLayout(false);
            assertEquals(24, saved.redoable);
            execute(history, saved, next.groups(), Action.REPAIR_REDO);
            assertLayout(true);
            assertEquals(24, saved.undoable);
            var repeat = read(history, Action.REPAIR_TIMELINE, later, List.of(original, reload(saved)), "operator");
            assertEquals(99, repeat.selected());
            assertEquals(0, repeat.unsupported());
            assertEquals(2, repeat.groups().size());
            for (var group : repeat.groups()) {
                var result = RetraceRepairs.preview(history, request(Action.PREVIEW, later), group, false, false, repeat::includesRepair);
                assertEquals(RetraceRepairs.UNCHANGED, result.detail());
                assertTrue(result.steps().isEmpty());
            }
        }
    }

    @Test
    void unrecordedChangeAtRestartStillExcludesItsSection() throws IOException {
        var original = repairHouse();
        try (var history = new RetraceHistory(folder, server)) {
            blocks[1][13] = 2;
            var next = apply(history, read(history, Action.REPAIR_TIMELINE, later, List.of(original), "operator"), later);
            var repeat = read(history, Action.REPAIR_TIMELINE, later, List.of(original, next.job()), "operator");
            assertEquals(18, repeat.unsupported());
            assertEquals(1, repeat.groups().size());
            assertTrue(repeat.groups().getFirst().stream().allMatch(change -> change.x() < 16));
            assertEquals(TNT, block(29));
        }
    }

    private RepairJournal repairHouse() throws IOException {
        try (var history = new RetraceHistory(folder, server)) {
            for (int x = 0; x < 25; x++) blocks[x / 16][x % 16] = x < 20 ? 1 : 2;
            publish(history, 0, List.of());
            publish(history, 1, List.of());
            long first = cut.sequence() + 1;
            for (int section = 0; section < 2; section++) {
                var edits = new ArrayList<Evidence>();
                for (int x = section * 16; x < Math.min(25, section * 16 + 16); x++) {
                    edit(edits, x, "minecraft:air", null);
                    edit(edits, x, x == 0 || x >= 20 ? STONE : TNT, null);
                }
                publish(history, section, edits);
            }
            later = cut.sequence() + 1;
            var pair = new ArrayList<Evidence>();
            edit(pair, 0, "minecraft:air", null);
            edit(pair, 0, TNT, null);
            publish(history, 0, pair);
            var all = read(history, Action.REPAIR_SELECTION, first, List.of(), "operator");
            assertEquals(52, all.selected());
            var job = apply(history, all, first).job();
            assertEquals(25, job.changed);
            assertLayout(false);
            return reload(job);
        }
    }

    private RepairJournal reload(RepairJournal job) throws IOException {
        job.save(folder);
        return RepairJournal.load(folder.resolve(job.id + ".job"));
    }

    private void assertLayout(boolean laterTime) {
        for (int x = 0; x < 25; x++) {
            boolean stone = laterTime ? x == 0 || x >= 20 : x < 20;
            assertEquals(stone ? STONE : TNT, block(x), "X " + x);
        }
    }

    private String block(int x) { return PALETTE.get(blocks[x / 16][x % 16]); }

    private void edit(List<Evidence> edits, int x, String after, UUID operation) {
        edits.add(new Evidence(x % 16, block(x), after, operation == null ? player : server, operation == null ? 1 : 10, operation, 0, "", "", ""));
        blocks[x / 16][x % 16] = PALETTE.indexOf(after);
    }

    private void publish(RetraceHistory history, int section, List<Evidence> edits) throws IOException {
        var slice = new RetraceSection(PALETTE, blocks[section], new byte[4096], new byte[4096], List.of("minecraft:plains"), new int[4096], List.of());
        var frame = new Observation(new Cell(world, section, 4, 0), slice, null, edits, false);
        tick++;
        history.publish(List.of(frame), Map.of(), List.of(), Set.of(), tick, tick * 50, false);
        cut = history.at(world.name(), tick);
    }

    private Request request(Action action, long first) {
        var filter = new Filter(first, Long.MIN_VALUE, Long.MAX_VALUE, 0, BLOCK_CHANGE, null, null);
        return new Request(action, cut, AREA, 0, 1, action == Action.PREVIEW ? filter : new RepairScope(filter, List.of(), true, ""));
    }

    private RepairGroups read(RetraceHistory history, Action action, long first, List<RepairJournal> prior, String owner) throws IOException {
        var selection = Retrace.decodeRequest(Retrace.encode(request(action, first)));
        var scope = (RepairScope) selection.params();
        var tokens = new HashMap<Long, UUID>();
        for (var journal : RepairJobs.priorRepairs(prior, owner, selection)) journal.collect(tokens);
        var plan = new RepairGroups();
        var matches = plan.filter(scope, server, null, tokens.isEmpty() ? null : tokens::get);
        try (var view = history.snapshot()) {
            long cursor = 0;
            do {
                var page = new Request(Action.INSPECT, cut, AREA, cursor, 7, scope.filter());
                var reply = history.read(view, page, List.of(world), List.of(Action.INSPECT), false, matches, marker -> plan.excludeGap(marker, false));
                assertEquals(Status.OK, reply.status(), reply.message());
                assertNotEquals(Coverage.GAP, reply.coverage(), reply.message());
                for (var item : reply.entries()) plan.add((Change) item);
                assertTrue(reply.next() == 0 || reply.next() > cursor);
                cursor = reply.next();
            } while (cursor != 0);
        }
        plan.partition(false);
        return plan;
    }

    private RetraceRepairs.Preview preview(RetraceHistory history, RepairGroups plan) throws IOException {
        return RetraceRepairs.preview(history, request(Action.PREVIEW, later), plan.groups().getFirst(), false, false, plan::includesRepair);
    }

    private record Applied(RepairJournal job, List<List<Step>> groups) {}

    private Applied apply(RetraceHistory history, RepairGroups plan, long first) throws IOException {
        var selection = request(Action.REPAIR_SELECTION, first);
        var job = new RepairJournal("operator", selection, false);
        var groups = new ArrayList<List<Step>>();
        for (var group : plan.groups()) {
            var result = RetraceRepairs.preview(history, request(Action.PREVIEW, first), group, false, false, plan::includesRepair);
            assertEquals(Status.OK, result.status(), result.detail());
            groups.add(result.steps());
            job.include(new Receipt(cut.tick(), job.nextGroup(), 1, null, result.steps().size(), 0, false));
        }
        job.state = RepairState.READY;
        job.selected = plan.selected();
        execute(history, job, groups, Action.REPAIR_APPLY);
        return new Applied(job, groups);
    }

    private void execute(RetraceHistory history, RepairJournal job, List<List<Step>> groups, Action action) throws IOException {
        job.control(new Request(action, job.selection.cut(), AREA, 0, 1, new Repair(job.id, job.revision, UUID.randomUUID())));
        boolean undo = action == Action.REPAIR_UNDO;
        for (int i = 0; i < groups.size(); i++) {
            int index = undo ? groups.size() - i - 1 : i;
            var steps = groups.get(index);
            var command = job.next();
            assertEquals(undo ? Action.UNDO : action == Action.REPAIR_REDO ? Action.REDO : Action.EXECUTE, command.action());
            var repair = (Repair) command.params();
            assertEquals(job.groupId(index), repair.operation());
            var edits = new ArrayList<Evidence>();
            for (var step : steps) {
                int x = step.position().x();
                assertEquals(undo ? step.after() : step.before(), block(x));
                edit(edits, x, undo ? step.before() : step.after(), repair.mutationId());
            }
            publish(history, steps.getFirst().position().x() / 16, edits);
            job.settle(new Receipt(cut.tick(), repair.operation(), repair.revision() + 1, repair.mutationId(), steps.size(), 0, true));
        }
        assertNull(job.next());
        job.state = RepairState.COMPLETE;
    }
}
