package restudio.resync.worldgen;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import restudio.flow.data.FlowJobReference;
import restudio.flow.data.FlowOperationResult;
import restudio.resync.flow.jobs.FlowJobRegistry;
import restudio.resync.modules.flow.FlowResourceMutationStamp;
import restudio.resync.worldgen.WorldGenSamplingContract.Request;
import restudio.resync.worldgen.WorldGenSamplingContract.Stamp;
import restudio.resync.worldgen.WorldGenSamplingContract.Target;
import restudio.resync.worldgen.data.WorldGenProject;
import restudio.resync.worldgen.data.WorldGenSerializer;
import restudio.resync.worldgen.datapack.WorldGenDatapackBuild;
import restudio.resync.worldgen.datapack.WorldGenDatapackCompiler;
import restudio.resync.worldgen.datapack.WorldGenBuildRecipe;
import restudio.resync.worldgen.datapack.WorldGenDatapackInstaller;
import restudio.resync.worldgen.datapack.WorldGenInstalledDatapackCapability;
import restudio.resync.worldgen.pipeline.PipelineCompiler;
import restudio.resync.worldgen.pipeline.TerrainPipeline;
import restudio.resync.worldgen.pipeline.WorldGenCompileDiagnostics;
import restudio.resync.worldgen.preview.WorldGenPreviewManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

public final class WorldGenOperationService {
    private final Plugin plugin;
    private final WorldGenProjectStorage storage;
    private final WorldGenPreviewManager previewManager;
    private final FlowJobRegistry jobs;
    private final WorldGenDatapackCompiler compiler;
    private final WorldGenInstalledDatapackCapability installer;
    private final WorldGenGeneratedOutputController generatedOutput;
    private final ReentrantLock samplingLock = new ReentrantLock();
    private final Map<String, SamplingPlan> samplingPlans = new LinkedHashMap<>(64, 0.75f, true);
    private final WorldGenSampler sampler = new WorldGenSampler();
    private final Semaphore samplingSlots = new Semaphore(2);

    public WorldGenOperationService(Plugin plugin, WorldGenProjectStorage storage, WorldGenPreviewManager previewManager,
                                    FlowJobRegistry jobs, WorldGenGeneratedOutputController generatedOutput,
                                    WorldGenInstalledDatapackCapability installer) {
        if (plugin == null || storage == null || previewManager == null || jobs == null || generatedOutput == null || installer == null) {
            throw new IllegalArgumentException("WorldGen operation dependencies are required");
        }
        this.plugin = plugin;
        this.storage = storage;
        this.previewManager = previewManager;
        this.jobs = jobs;
        this.compiler = new WorldGenDatapackCompiler(plugin, storage.legacyCompatibilityEnabled());
        this.installer = installer;
        this.generatedOutput = generatedOutput;
    }

    public FlowOperationResult<Map<String, Object>> validateProject(String projectId) {
        WorldGenProject project = project(projectId);
        if (project == null) {
            return FlowOperationResult.failure("WORLDGEN_PROJECT_MISSING", "WorldGen Project Missing", Map.of("projectId", value(projectId)));
        }
        WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project, storage.legacyCompatibilityEnabled());
        Map<String, Object> value = diagnosticsValue(projectId, diagnostics);
        return diagnostics.isSuccess()
            ? FlowOperationResult.success(value)
            : FlowOperationResult.failure("WORLDGEN_VALIDATION_FAILED", "WorldGen Validation Failed", value);
    }

    public FlowJobReference<Map<String, Object>> compileProject(String projectId, String owner) {
        return submitBuild(projectId, "worldgen_compile", owner, null);
    }

    public FlowJobReference<Map<String, Object>> installProject(String projectId, String worldName, String owner) {
        return submitBuild(projectId, "worldgen_install", owner, worldName == null ? "" : worldName.trim());
    }

    public FlowJobReference<Map<String, Object>> sampleProject(String projectId, Map<String, Object> input, String owner) {
        FlowJobReference<Map<String, Object>> job = jobs.create("worldgen_sample", owner);
        final Request request;
        final FlowResourceMutationStamp stamp;
        try {
            request = Request.from(input == null ? Map.of() : input);
            stamp = liveSamplingStamp(projectId);
            expectedSamplingStamp(stamp, input == null ? Map.of() : input);
        } catch (Throwable failure) {
            jobs.fail(job, "WORLDGEN_SAMPLE_REQUEST_INVALID", message(failure, "WorldGen Sampling Request Is Invalid"), Map.of("projectId", value(projectId)));
            return job;
        }
        if (!samplingSlots.tryAcquire()) {
            jobs.fail(job, "WORLDGEN_SAMPLE_BUSY", "Two WorldGen Sampling Jobs Are Already Running", Map.of("projectId", projectId));
            return job;
        }
        Object lifecycle = new Object();
        AtomicReference<BukkitTask> scheduled = new AtomicReference<>();
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<Void> termination = new CompletableFuture<>();
        termination.whenComplete((unused, failure) -> samplingSlots.release());
        Runnable cancellation = () -> {
            synchronized (lifecycle) {
                cancelled.set(true);
                if (started.get()) return;
                BukkitTask task = scheduled.get();
                if (task != null) {
                    try {
                        task.cancel();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            termination.complete(null);
        };
        try {
            if (!jobs.bindAndStart(job, cancellation, termination)) {
                jobs.cancel(job);
                termination.complete(null);
                return job;
            }
            jobs.update(job, 0, samplingMetadata(stamp, "queued"));
            boolean launched = jobs.launch(job, () -> {
                synchronized (lifecycle) {
                    if (cancelled.get() || job.isCancellationRequested()) {
                        termination.complete(null);
                        return;
                    }
                    scheduled.set(Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        synchronized (lifecycle) {
                            if (cancelled.get() || job.isCancellationRequested()) {
                                termination.complete(null);
                                return;
                            }
                            started.set(true);
                        }
                        BooleanSupplier cancellationRequested = () -> cancelled.get() || job.isCancellationRequested();
                        long deadline = System.nanoTime() + request.budgetMillis() * 1_000_000;
                        try {
                            jobs.update(job, 0.02, samplingMetadata(stamp, "compiling"));
                            SamplingPlan plan = samplingPlan(projectId, stamp, deadline, cancellationRequested);
                            samplingCheckpoint(deadline, cancellationRequested);
                            long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                            Request bounded = new Request(request.kind(), request.field(), request.nodeId(), request.socket(), request.seed(), request.bounds(),
                                request.width(), request.height(), request.plane(), request.atSurface(), Math.min(remaining, request.budgetMillis()), request.image());
                            Stamp identity = new Stamp(projectId, stamp.revision(), stamp.payloadHash());
                            Map<String, Object> sampled = sampler.sample(plan.pipeline(), identity, bounded,
                                Target.from(identity, plan.project().getSettings(), request.seed()), cancellationRequested,
                                progress -> jobs.update(job, 0.05 + progress * 0.9, samplingMetadata(stamp, "sampling")));
                            sampled.put("mutationId", stamp.mutationId().toString());
                            sampled.put("structurallyValid", true);
                            sampled.put("evaluationSupported", true);
                            sampled.put("supportScope", "compiled-hybrid-fields");
                            sampled.put("worldGenerationVerified", false);
                            samplingCheckpoint(deadline, cancellationRequested);
                            requireSamplingStamp(projectId, stamp);
                            jobs.update(job, 1, samplingMetadata(stamp, "complete"));
                            if (!jobs.succeedWithResult(job, Collections.unmodifiableMap(samplingSummary(sampled)), sampled) && !job.isCancellationRequested()) {
                                jobs.fail(job, "WORLDGEN_SAMPLE_RESULT_CAPACITY", "WorldGen Sampling Result Could Not Be Retained", Map.of("projectId", projectId));
                            }
                        } catch (CancellationException failure) {
                            jobs.cancel(job);
                        } catch (Throwable failure) {
                            jobs.fail(job, "WORLDGEN_SAMPLE_FAILED", message(failure, "WorldGen Sampling Failed"),
                                Map.of("projectId", projectId, "revision", stamp.revision(), "contentHash", stamp.payloadHash()));
                        } finally {
                            termination.complete(null);
                        }
                    }));
                }
            });
            if (!launched) cancellation.run();
        } catch (Throwable failure) {
            jobs.fail(job, "WORLDGEN_SAMPLE_SCHEDULING_FAILED", message(failure, "WorldGen Sampling Scheduling Failed"), Map.of("projectId", projectId));
            cancellation.run();
        }
        return job;
    }

    public FlowOperationResult<Map<String, Object>> sampleResult(String jobId, Map<String, Object> request) {
        FlowJobReference<?> job = jobs.get(jobId);
        if (job == null || !"worldgen_sample".equals(job.getKind())) {
            return FlowOperationResult.failure("WORLDGEN_SAMPLE_JOB_MISSING", "WorldGen Sampling Job Missing", Map.of("jobId", value(jobId)));
        }
        try {
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("jobId", job.getId());
            page.put("state", job.getState().name().toLowerCase(Locale.ROOT));
            page.put("progress", job.getProgress());
            page.put("metadata", job.getMetadata());
            FlowOperationResult<?> outcome = job.getCompletion().getNow(null);
            if (outcome == null) {
                page.put("ready", false);
                return FlowOperationResult.success(page);
            }
            page.put("ready", true);
            page.put("success", outcome.success());
            page.put("errorCode", outcome.errorCode());
            page.put("message", outcome.message());
            if (!outcome.success()) return FlowOperationResult.success(page);
            Map<String, Object> result = jobs.result(jobId);
            if (result == null) return FlowOperationResult.failure("WORLDGEN_SAMPLE_RESULT_UNAVAILABLE", "WorldGen Sampling Result Is No Longer Available",
                Map.of("jobId", job.getId(), "state", job.getState().name().toLowerCase(Locale.ROOT)));
            Map<String, Object> input = request == null ? Map.of() : request;
            String channel = input.get("channel") instanceof String text ? text : "metadata";
            int offset = pageInteger(input, "offset", 0, Integer.MAX_VALUE);
            page.put("channel", channel);
            page.put("summary", samplingSummary(result));
            if ("metadata".equals(channel)) {
                List<Map<String, Object>> channels = new ArrayList<>();
                samplingChannels(result, "", channels, 0);
                page.put("channels", channels);
                page.put("complete", true);
                return FlowOperationResult.success(page);
            }
            Object selected = samplingChannel(result, channel);
            page.put("offset", offset);
            if (selected instanceof String text) {
                int limit = pageInteger(input, "limit", 16_384, 16_384);
                if (limit == 0) throw new IllegalArgumentException("Page Limit Must Be Positive");
                if (offset > text.length()) throw new IllegalArgumentException("Page Offset Exceeds Channel Length");
                int next = Math.min(text.length(), offset + limit);
                page.put("format", "text");
                page.put("mediaType", "image.content".equals(channel) || "/image/content".equals(channel) ? "image/svg+xml" : "text/plain");
                page.put("text", text.substring(offset, next));
                page.put("total", text.length());
                page.put("nextOffset", next);
                page.put("complete", next == text.length());
            } else if (selected instanceof List<?> list) {
                samplingListPage(page, list, channel, offset, pageInteger(input, "limit", 64, 256));
            } else if (selected instanceof Map<?, ?> map) {
                if (offset > map.size()) throw new IllegalArgumentException("Page Offset Exceeds Channel Length");
                int limit = pageInteger(input, "limit", 64, 256);
                if (limit == 0) throw new IllegalArgumentException("Page Limit Must Be Positive");
                List<Object> entries = new ArrayList<>();
                int index = 0;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (index++ < offset) continue;
                    if (entries.size() == limit) break;
                    entries.add(Map.of("key", String.valueOf(entry.getKey()), "channel", samplingChild(channel, String.valueOf(entry.getKey())),
                        "kind", samplingKind(entry.getValue()), "size", samplingSize(entry.getValue())));
                }
                page.put("format", "entries");
                page.put("items", entries);
                page.put("total", map.size());
                page.put("nextOffset", offset + entries.size());
                page.put("complete", offset + entries.size() == map.size());
            } else {
                if (offset != 0) throw new IllegalArgumentException("Scalar Channels Require Offset Zero");
                page.put("format", "value");
                page.put("value", selected);
                page.put("complete", true);
            }
            return FlowOperationResult.success(page);
        } catch (RuntimeException failure) {
            return FlowOperationResult.failure("WORLDGEN_SAMPLE_PAGE_INVALID", message(failure, "WorldGen Sampling Page Is Invalid"), Map.of("jobId", job.getId()));
        }
    }

    private SamplingPlan samplingPlan(String projectId, FlowResourceMutationStamp stamp, long deadline, BooleanSupplier cancelled) {
        boolean locked = false;
        try {
            while (!locked) {
                samplingCheckpoint(deadline, cancelled);
                locked = samplingLock.tryLock(50, TimeUnit.MILLISECONDS);
            }
            FlowResourceMutationStamp current = liveSamplingStamp(projectId);
            SamplingPlan resident = samplingPlans.get(projectId);
            if (resident != null && !resident.stamp().equals(current)) {
                samplingPlans.remove(projectId);
                resident = null;
            }
            if (!current.equals(stamp)) throw new IllegalStateException("WorldGen Project Changed Before Sampling");
            if (resident != null) return resident;
            WorldGenProject project = storage.getProject(projectId);
            requireSamplingStamp(projectId, stamp);
            if (project == null) throw new IllegalStateException("WorldGen Project Missing");
            samplingCheckpoint(deadline, cancelled);
            TerrainPipeline pipeline = PipelineCompiler.compileProject(project, storage.legacyCompatibilityEnabled());
            samplingCheckpoint(deadline, cancelled);
            requireSamplingStamp(projectId, stamp);
            SamplingPlan plan = new SamplingPlan(stamp, project, pipeline);
            samplingPlans.put(projectId, plan);
            if (samplingPlans.size() > 64) samplingPlans.remove(samplingPlans.keySet().iterator().next());
            return plan;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new CancellationException("WorldGen Sampling Interrupted");
        } finally {
            if (locked) samplingLock.unlock();
        }
    }

    private FlowResourceMutationStamp liveSamplingStamp(String projectId) {
        FlowResourceMutationStamp stamp = storage.readMutationStamp(projectId);
        if (stamp == null || stamp.deleted()) throw new IllegalArgumentException("Saved WorldGen Project Required");
        return stamp;
    }

    private void requireSamplingStamp(String projectId, FlowResourceMutationStamp expected) {
        if (!Objects.equals(expected, storage.readMutationStamp(projectId))) throw new IllegalStateException("WorldGen Project Changed During Sampling");
    }

    private void expectedSamplingStamp(FlowResourceMutationStamp stamp, Map<String, Object> request) {
        Object revision = request.get("expectedRevision");
        if (revision != null && (!Long.toString(stamp.revision()).equals(String.valueOf(revision))
            && !(revision instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() == stamp.revision()))) {
            throw new IllegalArgumentException("WorldGen Project Revision Does Not Match Expected Revision");
        }
        Object hash = request.get("expectedHash");
        if (hash != null && !stamp.payloadHash().equals(hash)) throw new IllegalArgumentException("WorldGen Project Hash Does Not Match Expected Hash");
    }

    private static void samplingCheckpoint(long deadline, BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("WorldGen Sampling Cancelled");
        if (System.nanoTime() - deadline >= 0) throw new IllegalStateException("WorldGen Sampling Budget Exceeded");
    }

    private static Map<String, Object> samplingMetadata(FlowResourceMutationStamp stamp, String phase) {
        return Map.of("projectId", stamp.id(), "revision", stamp.revision(), "mutationId", stamp.mutationId().toString(),
            "contentHash", stamp.payloadHash(), "phase", phase);
    }

    private static Map<String, Object> samplingSummary(Map<?, ?> result) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String key : List.of("projectId", "revision", "mutationId", "contentHash", "seed", "kind", "field", "bounds", "width", "height", "plane",
            "coordinateUnits", "horizontalAxis", "verticalAxis", "horizontalStep", "verticalStep", "statistics", "heightStatistics", "elapsedMillis", "featureCoverage",
            "structurallyValid", "evaluationSupported", "supportScope", "worldGenerationVerified", "limitations")) {
            if (result.containsKey(key)) summary.put(key, result.get(key));
        }
        return summary;
    }

    private static void samplingChannels(Map<?, ?> map, String prefix, List<Map<String, Object>> channels, int depth) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String path = samplingChild(prefix, String.valueOf(entry.getKey()));
            Object value = entry.getValue();
            channels.add(Map.of("channel", path, "kind", samplingKind(value), "size", samplingSize(value)));
            if (depth < 1 && value instanceof Map<?, ?> nested && nested.size() <= 64) samplingChannels(nested, path, channels, depth + 1);
        }
    }

    private static Object samplingChannel(Map<?, ?> result, String path) {
        if (path == null || path.isBlank() || path.length() > 512) throw new IllegalArgumentException("Sampling Channel Is Invalid");
        Object current = result;
        String[] parts = path.startsWith("/") ? path.substring(1).split("/", -1) : path.split("\\.", -1);
        for (String segment : parts) {
            String part = path.startsWith("/") ? segment.replace("~1", "/").replace("~0", "~") : segment;
            if (current instanceof Map<?, ?> map && map.containsKey(part)) current = map.get(part);
            else if (current instanceof List<?> list) {
                try {
                    current = list.get(Integer.parseInt(part));
                } catch (IndexOutOfBoundsException | NumberFormatException failure) {
                    throw new IllegalArgumentException("Sampling Channel Index Is Invalid");
                }
            } else throw new IllegalArgumentException("Sampling Channel Missing: " + path);
        }
        return current;
    }

    private static String samplingChild(String parent, String key) {
        String prefix = parent.isEmpty() || parent.startsWith("/") ? parent : "/" + parent.replace('.', '/');
        return prefix + "/" + key.replace("~", "~0").replace("/", "~1");
    }

    private static String samplingKind(Object value) {
        return value instanceof Map<?, ?> ? "map" : value instanceof List<?> ? "array" : value instanceof String ? "text" : "value";
    }

    private static int samplingSize(Object value) {
        return value instanceof Map<?, ?> map ? map.size() : value instanceof List<?> list ? list.size() : value instanceof String text ? text.length() : 1;
    }

    private static int pageInteger(Map<String, Object> input, String name, int fallback, int maximum) {
        Object value = input.get(name);
        if (value == null) return fallback;
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()) || number.doubleValue() != number.intValue()
            || number.intValue() < 0 || number.intValue() > maximum) throw new IllegalArgumentException(name + " Is Outside The Page Limit");
        return number.intValue();
    }

    private static void samplingListPage(Map<String, Object> page, List<?> list, String channel, int offset, int limit) {
        if (limit == 0) throw new IllegalArgumentException("Page Limit Must Be Positive");
        if (offset > list.size()) throw new IllegalArgumentException("Page Offset Exceeds Channel Length");
        List<Object> items = new ArrayList<>();
        int remaining = 4096;
        for (int index = offset; index < list.size() && items.size() < limit; index++) {
            Object value = list.get(index);
            int cost = samplingCost(value, remaining);
            if (cost > remaining) {
                if (!items.isEmpty()) break;
                items.add(Map.of("channel", samplingChild(channel, Integer.toString(index)), "kind", samplingKind(value), "size", samplingSize(value), "expanded", false));
                break;
            }
            remaining -= cost;
            items.add(value);
        }
        page.put("format", "array");
        page.put("items", items);
        page.put("total", list.size());
        page.put("nextOffset", offset + items.size());
        page.put("complete", offset + items.size() == list.size());
    }

    private static int samplingCost(Object value, int budget) {
        if (budget < 1) return 1;
        if (value instanceof String text) return 1 + text.length() / 16;
        int count = 1;
        if (value instanceof List<?> list) {
            for (Object item : list) {
                count += samplingCost(item, budget - count);
                if (count > budget) break;
            }
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                count += 1 + String.valueOf(entry.getKey()).length() / 16 + samplingCost(entry.getValue(), budget - count - 1);
                if (count > budget) break;
            }
        }
        return count;
    }

    private record SamplingPlan(FlowResourceMutationStamp stamp, WorldGenProject project, TerrainPipeline pipeline) {
    }

    public FlowJobReference<Map<String, Object>> previewProject(String projectId, String previewId, String playerUuid, String environment, long seed, String owner) {
        FlowJobReference<Map<String, Object>> job = jobs.create("worldgen_preview", owner);
        WorldGenProject project = project(projectId);
        if (project == null) {
            jobs.fail(job, "WORLDGEN_PROJECT_MISSING", "WorldGen Project Missing", Map.of("projectId", value(projectId)));
            return job;
        }
        String resolvedPreviewId;
        try {
            resolvedPreviewId = previewManager.requirePreviewId(previewId == null || previewId.isBlank() ? projectId : previewId);
        } catch (Throwable failure) {
            jobs.fail(job, "WORLDGEN_PREVIEW_ID_INVALID", message(failure, "WorldGen Preview Identity Is Unsafe"),
                Map.of("projectId", value(projectId)));
            return job;
        }
        AtomicReference<BukkitTask> scheduled = new AtomicReference<>();
        AtomicBoolean taskStarted = new AtomicBoolean();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        CompletableFuture<Void> termination = new CompletableFuture<>();
        Object previewLock = new Object();
        Runnable cancellation = () -> {
            cancellationRequested.set(true);
            BukkitTask task = scheduled.get();
            if (task != null) {
                try {
                    task.cancel();
                } catch (RuntimeException ignored) {
                }
            }
            synchronized (previewLock) {
                if (!taskStarted.get()) {
                    termination.complete(null);
                    return;
                }
                try {
                    previewManager.stopPreview(resolvedPreviewId, () -> termination.complete(null), termination::completeExceptionally);
                } catch (Throwable failure) {
                    termination.completeExceptionally(failure);
                }
            }
        };
        try {
            if (!jobs.bindAndStart(job, cancellation, termination)) {
                jobs.cancel(job);
                termination.complete(null);
                return job;
            }
            jobs.update(job, 0.1, Map.of("projectId", projectId, "previewId", resolvedPreviewId, "phase", "validating"));
            World.Environment parsedEnvironment = parseEnvironment(environment);
            boolean launched = jobs.launch(job, () -> {
                try {
                    BukkitTask task = Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                        synchronized (previewLock) {
                            taskStarted.set(true);
                            if (cancellationRequested.get() || job.isCancellationRequested()) {
                                termination.complete(null);
                                return;
                            }
                            try {
                                previewManager.createPreview(resolvedPreviewId, playerUuid, project, parsedEnvironment, seed, preview -> {
                                    try {
                                        if (cancellationRequested.get() || job.isCancellationRequested()) {
                                            return;
                                        }
                                        Map<String, Object> result = new LinkedHashMap<>();
                                        result.put("projectId", projectId);
                                        result.put("previewId", resolvedPreviewId);
                                        result.put("worldName", preview.worldName());
                                        result.put("seed", preview.world().getSeed());
                                        if (preview.datapackBuild() != null) {
                                            result.putAll(buildValue(preview.datapackBuild()));
                                        }
                                        jobs.succeed(job, result);
                                    } catch (Throwable failure) {
                                        jobs.fail(job, "WORLDGEN_PREVIEW_FAILED", message(failure, "WorldGen Preview Failed"),
                                            Map.of("projectId", projectId, "previewId", resolvedPreviewId));
                                    }
                                }, failure -> jobs.fail(job, "WORLDGEN_PREVIEW_FAILED", message(failure, "WorldGen Preview Failed"),
                                    Map.of("projectId", projectId, "previewId", resolvedPreviewId)),
                                     () -> termination.complete(null), termination::completeExceptionally,
                                     outcome -> cancelPreviewJobAfterPhysical(job));
                            } catch (Throwable failure) {
                                jobs.fail(job, "WORLDGEN_PREVIEW_FAILED", message(failure, "WorldGen Preview Failed"),
                                    Map.of("projectId", projectId, "previewId", resolvedPreviewId));
                                try {
                                    previewManager.stopPreview(resolvedPreviewId, () -> termination.complete(null), termination::completeExceptionally);
                                } catch (Throwable cleanupFailure) {
                                    failure.addSuppressed(cleanupFailure);
                                    termination.completeExceptionally(failure);
                                }
                            }
                        }
                    });
                    scheduled.set(task);
                    if (cancellationRequested.get() || job.isCancellationRequested()) {
                        task.cancel();
                    }
                } catch (Throwable failure) {
                    jobs.fail(job, "WORLDGEN_PREVIEW_SCHEDULING_FAILED", message(failure, "WorldGen Preview Scheduling Failed"),
                        Map.of("projectId", projectId, "previewId", resolvedPreviewId));
                    termination.completeExceptionally(failure);
                }
            });
            if (!launched) {
                cancellation.run();
            }
        } catch (Throwable failure) {
            jobs.fail(job, "WORLDGEN_PREVIEW_SCHEDULING_FAILED", message(failure, "WorldGen Preview Scheduling Failed"),
                Map.of("projectId", projectId, "previewId", resolvedPreviewId));
            cancellation.run();
        }
        return job;
    }

    public FlowJobReference<Map<String, Object>> stopPreview(String previewId, String owner) {
        FlowJobReference<Map<String, Object>> job = jobs.create("worldgen_preview_stop", owner);
        if (previewId == null || previewId.isBlank()) {
            jobs.fail(job, "WORLDGEN_PREVIEW_ID_REQUIRED", "WorldGen Preview ID Required", Map.of());
            return job;
        }
        final String resolvedPreviewId;
        try {
            resolvedPreviewId = previewManager.requirePreviewId(previewId);
        } catch (Throwable failure) {
            jobs.fail(job, "WORLDGEN_PREVIEW_ID_INVALID", message(failure, "WorldGen Preview Identity Is Unsafe"), Map.of());
            return job;
        }
        CompletableFuture<Void> termination = new CompletableFuture<>();
        Runnable stop = () -> {
            try {
                previewManager.stopPreview(resolvedPreviewId,
                    () -> {
                        jobs.succeed(job, Map.of("previewId", resolvedPreviewId, "stopped", true));
                        termination.complete(null);
                    }, failure -> {
                        jobs.fail(job, "WORLDGEN_PREVIEW_STOP_FAILED", message(failure, "WorldGen Preview Stop Failed"), Map.of("previewId", resolvedPreviewId));
                        termination.completeExceptionally(failure);
                    });
            } catch (Throwable failure) {
                termination.completeExceptionally(failure);
            }
        };
        try {
            if (!jobs.bindAndStart(job, stop, termination)) {
                jobs.cancel(job);
                termination.complete(null);
                return job;
            }
            if (!jobs.launch(job, stop)) {
                stop.run();
            }
        } catch (Throwable failure) {
            jobs.fail(job, "WORLDGEN_PREVIEW_STOP_SCHEDULING_FAILED", message(failure, "WorldGen Preview Stop Scheduling Failed"),
                Map.of("previewId", resolvedPreviewId));
            termination.completeExceptionally(failure);
        }
        return job;
    }

    private void cancelPreviewJobAfterPhysical(FlowJobReference<?> job) {
        if (job == null) {
            return;
        }
        if (job.getState() != FlowJobReference.State.CANCELLING) {
            job.requestCancellation();
        }
        jobs.completeCancellationAfterPhysical(job);
    }

    private FlowJobReference<Map<String, Object>> submitBuild(String projectId, String kind, String owner, String worldName) {
        FlowJobReference<Map<String, Object>> job = jobs.create(kind, owner);
        WorldGenProject project = project(projectId);
        if (project == null) {
            jobs.fail(job, "WORLDGEN_PROJECT_MISSING", "WorldGen Project Missing", Map.of("projectId", value(projectId)));
            return job;
        }
        AtomicReference<BukkitTask> scheduled = new AtomicReference<>();
        AtomicReference<AtomicBoolean> taskStarted = new AtomicReference<>(new AtomicBoolean());
        AtomicReference<WorldGenGeneratedOutputController.Handoff> handoff = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        AtomicBoolean cancellationHandled = new AtomicBoolean();
        CompletableFuture<Void> termination = new CompletableFuture<>();
        Runnable cancellation = () -> {
            if (!cancellationHandled.compareAndSet(false, true)) {
                return;
            }
            try {
                cancellationRequested.set(true);
                BukkitTask task = scheduled.get();
                if (task != null) {
                    task.cancel();
                    if (!taskStarted.get().get()) {
                        WorldGenGeneratedOutputController.Handoff generatedLease = handoff.getAndSet(null);
                        if (generatedLease != null) {
                            generatedLease.close();
                        }
                        termination.complete(null);
                    }
                } else {
                    WorldGenGeneratedOutputController.Handoff generatedLease = handoff.getAndSet(null);
                    if (generatedLease != null) {
                        generatedLease.close();
                    }
                    termination.complete(null);
                }
            } catch (Throwable failure) {
                termination.completeExceptionally(failure);
            }
        };
        try {
            if (!jobs.bindAndStart(job, cancellation, termination)) {
                jobs.cancel(job);
                termination.complete(null);
                return job;
            }
            jobs.update(job, 0.1, Map.of("projectId", projectId, "phase", "validating"));
            boolean launched = jobs.launch(job, () -> {
                taskStarted.set(new AtomicBoolean());
                BukkitTask task = Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                taskStarted.get().set(true);
                try {
                    if (cancellationRequested.get() || job.isCancellationRequested()) {
                        termination.complete(null);
                        return;
                    }
                    WorldGenCompileDiagnostics diagnostics = PipelineCompiler.diagnoseProject(project, storage.legacyCompatibilityEnabled());
                    if (!diagnostics.isSuccess()) {
                        jobs.fail(job, "WORLDGEN_VALIDATION_FAILED", "WorldGen Validation Failed", diagnosticsValue(projectId, diagnostics));
                        termination.complete(null);
                        return;
                    }
                    jobs.update(job, 0.35, Map.of("projectId", projectId, "phase", "compiling"));
                    CompiledBuild compiled = compileGenerated(project);
                    WorldGenDatapackBuild build = compiled.build();
                    handoff.set(compiled.handoff());
                    if (cancellationRequested.get() || job.isCancellationRequested()) {
                        WorldGenGeneratedOutputController.Handoff generatedLease = handoff.getAndSet(null);
                        if (generatedLease != null) {
                            generatedLease.close();
                        }
                        termination.complete(null);
                        return;
                    }
                    if (!"worldgen_install".equals(kind)) {
                        try {
                            jobs.succeed(job, buildValue(build));
                        } finally {
                            WorldGenGeneratedOutputController.Handoff generatedLease = handoff.getAndSet(null);
                            if (generatedLease != null) {
                                generatedLease.close();
                            }
                            termination.complete(null);
                        }
                        return;
                    }
                    jobs.update(job, 0.75, Map.of("projectId", projectId, "worldName", worldName, "phase", "installing"));
                    AtomicBoolean installStarted = new AtomicBoolean();
                    WorldGenGeneratedOutputController.Handoff generatedLease = handoff.get();
                    generatedLease.onCancel(() -> {
                        BukkitTask install = scheduled.get();
                        if (install != null) {
                            install.cancel();
                        }
                    });
                    BukkitTask installTask = Bukkit.getScheduler().runTask(plugin, () -> {
                        installStarted.set(true);
                        try {
                            generatedLease.throwIfCancellationRequested();
                            completeInstall(job, build, worldName, generatedLease);
                        } finally {
                            if (handoff.compareAndSet(generatedLease, null)) {
                                generatedLease.close();
                            }
                            termination.complete(null);
                        }
                    });
                    scheduled.set(installTask);
                    taskStarted.set(installStarted);
                    if (cancellationRequested.get()) {
                        installTask.cancel();
                        if (!installStarted.get()) {
                            if (handoff.compareAndSet(generatedLease, null)) {
                                generatedLease.close();
                            }
                            termination.complete(null);
                        }
                    }
                } catch (Throwable failure) {
                    try {
                        jobs.fail(job, "WORLDGEN_COMPILE_FAILED", message(failure, "WorldGen Compile Failed"), Map.of("projectId", projectId));
                    } finally {
                        WorldGenGeneratedOutputController.Handoff generatedLease = handoff.getAndSet(null);
                        if (generatedLease != null) {
                            generatedLease.close();
                        }
                        termination.complete(null);
                    }
                }
                });
                scheduled.set(task);
                if (cancellationRequested.get()) {
                    task.cancel();
                }
            });
            if (!launched) {
                cancellation.run();
            }
        } catch (Throwable failure) {
            try {
                jobs.fail(job, "WORLDGEN_JOB_SCHEDULING_FAILED", message(failure, "WorldGen Job Scheduling Failed"), Map.of("projectId", projectId));
            } finally {
                termination.complete(null);
            }
        }
        return job;
    }

    private void completeInstall(FlowJobReference<Map<String, Object>> job, WorldGenDatapackBuild build, String worldName,
                                 WorldGenGeneratedOutputController.Handoff generatedLease) {
        if (job.isCancellationRequested()) {
            return;
        }
        if (generatedLease.isCancellationRequested()) {
            return;
        }
        WorldGenDatapackInstaller.InstallResult install = installer.installWithHandoff(
            build, worldName, generatedLease.mutationLease());
        if (!install.installed()) {
            jobs.fail(job, "WORLDGEN_INSTALL_FAILED", install.message(), Map.of("projectId", build.getProjectId(), "worldName", value(worldName)));
            return;
        }
        Map<String, Object> result = new LinkedHashMap<>(buildValue(build));
        result.put("worldName", value(worldName));
        result.put("installed", true);
        result.put("enabled", install.enabled());
        result.put("message", install.message());
        jobs.succeed(job, result);
    }

    private WorldGenProject project(String projectId) {
        WorldGenProject stored = storage.getProject(projectId);
        if (stored == null) {
            return null;
        }
        WorldGenProject copy = WorldGenSerializer.deserializeProject(WorldGenSerializer.serializeProject(stored));
        if (copy != null) {
            copy.rebuildIndices();
        }
        return copy;
    }

    private CompiledBuild compileGenerated(WorldGenProject project) {
        WorldGenBuildRecipe recipe = WorldGenBuildRecipe.capture(project);
        WorldGenGeneratedOutputController.Handoff handoff = generatedOutput.acquireHandoff("worldgen-operation-compile");
        try {
            WorldGenGeneratedOutputController.TransactionResult<WorldGenDatapackBuild> transaction = handoff.transact(
                stage -> compiler.compile(project, stage, recipe));
            WorldGenDatapackBuild build = transaction.value();
            build.setFolder(transaction.activePath(build.getFolder()));
            return new CompiledBuild(build, handoff);
        } catch (IOException | RuntimeException | Error exception) {
            handoff.close();
            throw new IllegalStateException("WorldGen Compile Failed: " + exception.getMessage(), exception);
        }
    }

    private record CompiledBuild(WorldGenDatapackBuild build, WorldGenGeneratedOutputController.Handoff handoff) {
    }


    private Map<String, Object> diagnosticsValue(String projectId, WorldGenCompileDiagnostics diagnostics) {
        List<Map<String, Object>> entries = diagnostics.getDiagnostics().stream().map(entry -> Map.<String, Object>of(
            "stage", value(entry.stage()),
            "severity", value(entry.severity()),
            "message", value(entry.message())
        )).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectId", value(projectId));
        result.put("valid", diagnostics.isSuccess());
        result.put("elapsedMillis", diagnostics.getElapsedMillis());
        result.put("diagnostics", entries);
        return result;
    }

    private Map<String, Object> buildValue(WorldGenDatapackBuild build) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectId", value(build.getProjectId()));
        result.put("namespace", value(build.getNamespace()));
        result.put("packName", value(build.getPackName()));
        result.put("generationMode", value(build.getGenerationMode()));
        result.put("dimensionKey", value(build.getDimensionKey()));
        result.put("minecraftVersion", value(build.getMinecraftVersion()));
        result.put("packFormat", build.getPackFormat());
        result.put("packFormatMinor", build.getPackFormatMinor());
        result.put("datapackVersion", build.getDatapackVersion());
        result.put("revision", build.getRevision());
        result.put("fileCount", build.getFileCount());
        result.put("warnings", List.copyOf(build.getWarnings()));
        return result;
    }

    private World.Environment parseEnvironment(String value) {
        if (value == null || value.isBlank() || "CUSTOM".equalsIgnoreCase(value)) {
            return World.Environment.NORMAL;
        }
        try {
            return World.Environment.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return World.Environment.NORMAL;
        }
    }

    private String message(Throwable failure, String fallback) {
        return failure != null && failure.getMessage() != null && !failure.getMessage().isBlank() ? failure.getMessage() : fallback;
    }

    private String value(String value) {
        return value == null ? "" : value;
    }
}
