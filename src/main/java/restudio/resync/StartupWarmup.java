package restudio.resync;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

final class StartupWarmup {
    private static final String RESOURCE = "startup-classes.txt";
    private static final int MAX_WORKERS = 4;
    private volatile boolean cancelled;

    void start(ClassLoader loader) {
        startWorker("ReSync-Class-Warmup", () -> load(loader, names(loader)));
    }

    void cancel() {
        cancelled = true;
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
