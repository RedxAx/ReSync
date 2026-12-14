package restudio.resync;

import restudio.resync.flow.registry.ReplacementCatalogSource;
import restudio.resync.storage.AssetTransactionCoordinator;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

final class StartupWarmup {
    private volatile boolean cancelled;
    private FutureTask<ReplacementCatalogSource.Bundled> nodes;
    private FutureTask<AssetTransactionCoordinator.Startup> assets;

    void start(Path dataRoot) {
        assets = prepare("ReSync-Asset-History", () -> AssetTransactionCoordinator.prepare(dataRoot.resolve("assets")));
        nodes = prepare("ReSync-Bundled-Nodes", ReplacementCatalogSource::prepareBundled);
    }

    private <T> FutureTask<T> prepare(String name, Callable<T> work) {
        FutureTask<T> task = new FutureTask<>(work);
        startWorker(name, task);
        return task;
    }

    ReplacementCatalogSource.Bundled takeBundledNodes() {
        var task = nodes;
        nodes = null;
        return await(task);
    }

    AssetTransactionCoordinator.Startup takeAssetStartup() {
        var task = assets;
        assets = null;
        return await(task);
    }

    private static <T> T await(FutureTask<T> task) {
        if (task == null) return null;
        try {
            return task.get();
        } catch (InterruptedException exception) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Startup Preparation Interrupted", exception);
        } catch (ExecutionException exception) {
            throw new IllegalStateException("Startup Preparation Failed", exception.getCause());
        }
    }

    void cancel() {
        cancelled = true;
        if (assets != null) assets.cancel(true);
        if (nodes != null) nodes.cancel(true);
        assets = null;
        nodes = null;
    }

    private void startWorker(String name, Runnable task) {
        Thread thread = new Thread(() -> {
            try {
                if (!cancelled) {
                    task.run();
                }
            } catch (IllegalStateException | UncheckedIOException exception) {
                if (!cancelled) {
                    throw exception;
                }
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }
}
