package restudio.resync.modules;

import restudio.resync.Log;
import restudio.resync.modules.RetraceHistory.Space;
import restudio.resync.modules.RetraceStore.Edit;
import restudio.resync.modules.RetraceStore.View;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static restudio.resync.protocol.Retrace.*;

final class RetraceSearch implements Runnable {
    private final Executor reader;
    private final RetraceHistory history;
    private final List<Space> worlds;
    private final List<Action> actions;
    private final boolean containers;
    private final Consumer<Reply> complete;
    private final RetraceNames names;
    private final String text;
    private volatile boolean cancelled;
    private final Request original;
    private volatile Request request;
    private View snapshot;
    private Predicate<Edit> matches;
    private long observation;
    private Coverage prior = Coverage.EMPTY;

    RetraceSearch(Executor reader, RetraceHistory history, List<Space> worlds, List<Action> actions, boolean containers,
                  Request request, RetraceNames names, String text, Consumer<Reply> complete) {
        this.reader = reader;
        this.history = history;
        this.worlds = worlds;
        this.actions = actions;
        this.containers = containers;
        this.original = this.request = request;
        this.names = names;
        this.text = text;
        this.complete = complete;
    }

    void cancel() { cancelled = true; }
    Request original() { return original; }
    Request current() { return request; }
    boolean containers() { return containers; }

    @Override public void run() {
        Reply result;
        try {
            if (cancelled) {
                release();
                return;
            }
            if (snapshot == null) {
                snapshot = history.snapshot();
                matches = names.filter(text);
            }
            result = step();
            if (result == null && !cancelled) {
                reader.execute(this);
                return;
            }
        } catch (RejectedExecutionException full) {
            result = refuse(request, Status.BUSY, "History Is Busy");
        } catch (IOException damaged) {
            result = refuse(request, Status.MISSING, "History Gap");
        } catch (RuntimeException error) {
            result = refuse(request, Status.FAILED, "History Search Failed");
            Log.error("History Search Failed", error);
        }
        release();
        if (!cancelled) complete.accept(result);
    }

    private Reply step() throws IOException {
        if (observation == 0) {
            Reply page = history.read(snapshot, request, worlds, actions, containers, matches);
            if (page.status() != Status.OK) return page;
            prior = coverage(page);
            if (page.entries().isEmpty() && page.next() != 0) {
                request = new Request(request.action(), request.cut(), request.bounds(), page.next(), request.limit(), request.params());
                return null;
            }
            if (prior != Coverage.EMPTY || !page.entries().isEmpty()) return prior == page.coverage() ? page
                : new Reply(page.action(), page.cut(), page.status(), prior, page.next(), page.message(), page.entries());
        }
        var check = RetraceHistory.probeCoverage(snapshot, original, observation);
        observation = check.next();
        return observation == 0 ? RetraceHistory.success(original, check.coverage(), 0, List.of()) : null;
    }

    private Coverage coverage(Reply page) {
        if (prior == Coverage.GAP || page.coverage() == Coverage.GAP) return Coverage.GAP;
        if (prior == Coverage.HIDDEN) return prior;
        return page.coverage();
    }

    private void release() {
        if (snapshot == null) return;
        try {
            snapshot.close();
        } catch (IOException error) {
            Log.error("Cannot Release History Reader", error);
        }
    }
}
