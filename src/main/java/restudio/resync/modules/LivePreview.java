package restudio.resync.modules;

import com.google.gson.Gson;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import restudio.resync.modules.PlayerPreviewScene.Actor;
import restudio.resync.modules.PlayerPreviewScene.Camera;
import restudio.resync.modules.RecordedScene.Frame;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

final class LivePreview {
    private static final Gson JSON = new Gson();
    private final PlayerPreviewScene source;
    private PlayerPreviewScene projection;
    private FutureTask<Result> pending;
    private int tick;
    private long epoch;
    private long started;
    private Location eye;

    LivePreview(PlayerPreviewScene source) {
        this.source = source;
    }

    static ThreadPoolExecutor workers() {
        var pool = new ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
            Thread.ofPlatform().daemon().name("ReSync-Preview-", 1).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    record Delivery(int tick, Location eye, byte[] frame, List<Actor> actors) {}

    private record Result(byte[] frame, List<Actor> actors, long loaded, boolean retained) {}

    private record Render(PlayerPreviewScene scene, Frame frame, Camera camera, UnaryOperator<byte[]> encode) implements Callable<Result> {
        @Override public Result call() {
            var values = scene.project(frame, camera);
            byte[] packet = values == null ? null : encode.apply(JSON.toJson(values).getBytes(StandardCharsets.UTF_8));
            return new Result(packet, scene.visibleActors(), scene.loaded(), scene.retained());
        }
    }

    void cancel() {
        if (pending != null) pending.cancel(false);
        pending = null;
        projection = null;
        eye = null;
        source.discard();
    }

    Delivery poll(Player player, int now, long motionEpoch) {
        if (pending == null) return null;
        if (epoch != motionEpoch || !source.inWorld(player.getWorld().getUID()) || now - tick > 20 || System.nanoTime() - started > 2_000_000_000L) {
            cancel();
            return null;
        }
        if (!pending.isDone()) return null;
        if (pending.state() != Future.State.SUCCESS) {
            Throwable failure = pending.isCancelled() ? null : pending.exceptionNow();
            if (source.localTerrain() && failure instanceof IllegalArgumentException) source.disableLocalTerrain();
            else {
                cancel();
                if (failure != null) throw new IllegalStateException("Preview Projection Failed", failure);
            }
            return null;
        }
        Result result = pending.resultNow();
        if (!source.authorized(player, result.loaded, result.actors)) {
            cancel();
            return null;
        }
        var delivery = new Delivery(tick, eye, result.frame, result.actors);
        source.follow(result.retained);
        pending = null;
        eye = null;
        return delivery;
    }

    void submit(ThreadPoolExecutor workers, Player player, int now, long motionEpoch, double x, double y, double z, boolean control, UnaryOperator<byte[]> encode) {
        if (pending != null || workers.getQueue().remainingCapacity() == 0) return;
        Frame frame = source.record(player, now, motionEpoch, x, y, z);
        if (frame == null) return;
        if (projection == null) projection = source.projector();
        tick = now;
        started = System.nanoTime();
        epoch = motionEpoch;
        eye = control && source.firstPerson() ? player.getEyeLocation() : null;
        pending = new FutureTask<>(new Render(projection, frame, source.camera(), encode));
        try {
            workers.execute(pending);
        } catch (RejectedExecutionException full) {
            cancel();
        }
    }
}
