package restudio.resync;

import restudio.resync.flow.registry.ReplacementCatalogSource;
import restudio.resync.storage.AssetTransactionCoordinator;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

final class StartupWarmup {
    private static final String RESOURCE = "startup-classes.txt";
    private static final int MAX_WORKERS = 4;
    private volatile boolean cancelled;
    private FutureTask<ReplacementCatalogSource.Bundled> nodes;
    private FutureTask<AssetTransactionCoordinator.Startup> assets;

    void start(ClassLoader loader, Path dataRoot) {
        assets = prepare("ReSync-Asset-History", () -> AssetTransactionCoordinator.prepare(dataRoot.resolve("assets")));
        nodes = prepare("ReSync-Bundled-Nodes", ReplacementCatalogSource::prepareBundled);
        startWorker("ReSync-Class-Warmup", () -> load(loader, names(loader)));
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

    private static List<String> names(ClassLoader loader) {
        try (InputStream input = loader.getResourceAsStream(RESOURCE)) {
            if (input == null) {
                return List.of();
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                return reader.lines().toList();
            }
        } catch (IOException exception) {
            return List.of();
        }
    }

    private void load(ClassLoader loader, List<String> names) {
        AtomicInteger next = new AtomicInteger();
        Runnable worker = () -> {
            for (int index = next.getAndIncrement(); !cancelled && index < names.size(); index = next.getAndIncrement()) {
                try {
                    Class.forName(names.get(index), false, loader);
                } catch (ClassNotFoundException | LinkageError exception) {
                    continue;
                }
            }
        };
        int workers = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, MAX_WORKERS);
        for (int index = 1; !cancelled && index < workers; index++) {
            startWorker("ReSync-Class-Warmup-" + index, worker);
        }
        worker.run();
    }
}
