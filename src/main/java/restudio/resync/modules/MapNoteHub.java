package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.World;
import restudio.resync.Log;
import restudio.resync.core.Session;
import restudio.resync.protocol.MapNotes;
import restudio.resync.protocol.MapNotes.Action;
import restudio.resync.protocol.MapNotes.Frame;
import restudio.resync.protocol.MapNotes.Kind;
import restudio.resync.protocol.MapNotes.Note;
import restudio.resync.server.ServerIdentityStore;
import restudio.resync.storage.StorageSafety;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

final class MapNoteHub implements AutoCloseable {
    private static final int MAX_NOTES = 256;
    private static final int MAX_POINTS = 8192;
    private final ModuleContext context;
    private final RetraceAccess access;
    private final Path root;
    private final BiConsumer<Session, byte[]> send;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(512),
        Thread.ofPlatform().daemon().name("ReSync-Map-Notes").factory());
    private final ScheduledFuture<?> timer;
    private final Map<UUID, Board> boards = new HashMap<>();
    private final Map<UUID, Viewer> viewers = new HashMap<>();

    private record Viewer(Session session, UUID ticket, Board board, long seen) {}
    private record Key(Kind kind, UUID id) {}

    private static final class Board {
        final Path directory;
        final Map<Key, Frame> live = new LinkedHashMap<>();
        long sequence;
        int points;

        Board(Path directory) {
            this.directory = directory;
        }

        Path file(Key key) {
            return directory.resolve(key.kind.name() + "-" + key.id + ".note");
        }

        void apply(Key key, Frame frame) {
            Frame previous = live.remove(key);
            if (previous != null) points -= previous.note().points().size();
            if (frame.action() == Action.PUT) {
                live.put(key, frame);
                points += frame.note().points().size();
            }
            sequence = Math.max(sequence, frame.revision());
        }

        Frame load(Path path) throws IOException {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MapNotes.MAX_BYTES)
                throw new IOException("Invalid Map Note File");
            Frame frame = MapNotes.decode(Files.readAllBytes(path));
            Note note = frame.note();
            if (note == null || !note.persist() || !file(new Key(note.kind(), note.id())).equals(path)) throw new IOException("Invalid Map Note");
            return frame;
        }
    }

    MapNoteHub(ModuleContext context, Path root, BiConsumer<Session, byte[]> send) {
        this.context = context;
        this.root = root;
        this.send = send;
        access = new RetraceAccess(context);
        timer = context.getScheduler().scheduleWithFixedDelay(() -> submit(this::expire), 10, 10, TimeUnit.SECONDS);
    }

    void receive(Session session, byte[] bytes) {
        Frame request;
        try {
            request = MapNotes.decode(bytes);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        context.scheduleIfEnabled(() -> {
            boolean allowed = access.allows(session, "inspect");
            World world = allowed ? Bukkit.getWorld(request.world()) : null;
            if (allowed && world == null) world = Bukkit.getWorlds().stream().filter(w -> w.getKey().toString().equals(request.world())).findFirst().orElse(null);
            Note note = request.note();
            if (world != null && request.action() == Action.PUT && note.kind() == Kind.PREVIEW) {
                var space = RetraceRuntime.space(world);
                var b = note.bounds();
                if (!note.cut().authority().equals(context.getRequiredService(ServerIdentityStore.class).serverId().value())
                    || !space.name().equals(note.cut().dimension()) || space.id() != note.cut().incarnation()
                    || b.minY() < space.bounds().minY() || b.maxY() > space.bounds().maxY() || note.millis() > 253402300799999L) {
                    fail(session, request, "History View Has Changed");
                    return;
                }
            }
            UUID id = world == null ? null : world.getUID();
            if (!submit(() -> handle(session, request, id))) fail(session, request, "Map Is Busy");
        });
    }

    private boolean submit(Runnable work) {
        try {
            worker.execute(work);
            return true;
        } catch (RejectedExecutionException full) {
            return false;
        }
    }

    private Board open(UUID id) throws IOException {
        Board board = boards.get(id);
        if (board != null) return board;
        board = new Board(root.resolve("map-notes").resolve(id.toString()));
        StorageSafety.createDirectoriesNoSymlinks(root, board.directory);
        try (var files = Files.newDirectoryStream(board.directory, "*.note")) {
            for (Path path : files) {
                try {
                    Frame frame = board.load(path);
                    board.apply(new Key(frame.note().kind(), frame.note().id()), frame);
                } catch (IOException | IllegalArgumentException invalid) {
                    Log.warn("Skipped Invalid Map Note " + path.getFileName());
                }
            }
        }
        boards.put(id, board);
        return board;
    }

    private void handle(Session session, Frame request, UUID id) {
        Viewer viewer = viewers.get(request.ticket());
        if (viewer != null && viewer.session != session) {
            fail(session, request, "Map View Already In Use");
            return;
        }
        if (request.action() == Action.CLOSE || id == null) {
            if (viewer != null) leave(viewer);
            if (id == null) fail(session, request, "World Or Map Access Unavailable");
            return;
        }
        if (!session.getConnection().isOpen() || context.getSessionManager().getSession(session.getConnection()) != session) return;
        try {
            if (request.action() == Action.WATCH) {
                if (viewer == null && viewers.values().stream().filter(v -> v.session == session).count() >= 8) {
                    fail(session, request, "Close Another Map First");
                    return;
                }
                Board board = open(id);
                if (viewer != null && viewer.board != board) leave(viewer);
                viewer = new Viewer(session, request.ticket(), board, System.nanoTime());
                viewers.put(viewer.ticket, viewer);
                for (Frame frame : board.live.values()) deliver(viewer, frame);
                deliver(viewer, new Frame(Action.READY, viewer.ticket, request.world()));
            } else if (viewer == null || viewer.board != boards.get(id)) {
                if (viewer != null) leave(viewer);
                fail(session, request, "Map View Expired");
            } else if (request.action() == Action.KEEP) {
                viewers.put(viewer.ticket, new Viewer(session, viewer.ticket, viewer.board, System.nanoTime()));
                deliver(viewer, request);
            } else if (request.note() != null) {
                change(viewer, request);
            }
        } catch (IOException | RuntimeException error) {
            Log.warn("Map Annotation Failed: " + error.getMessage());
            fail(session, request, "Could Not Save Or Load Map Notes");
        }
    }

    private void change(Viewer viewer, Frame request) throws IOException {
        Note note = request.note();
        Key key = new Key(note.kind(), note.id());
        Board board = viewer.board;
        Frame current = board.live.get(key);
        if (!note.liveUpdate() && !note.persist()) {
            fail(viewer.session, request, "This Annotation Is Local");
            return;
        }
        if (current == null && note.kind() != Kind.PREVIEW && Files.exists(board.file(key), LinkOption.NOFOLLOW_LINKS)) current = board.load(board.file(key));
        boolean remove = request.action() == Action.REMOVE;
        if (current != null) {
            if (current.mutation().equals(request.mutation())) {
                deliver(viewer, current);
                return;
            }
            if (current.note().persist() != note.persist() || (note.persist()
                    ? !remove || current.revision() != request.revision() || current.action() == Action.REMOVE
                    : !current.ticket().equals(viewer.ticket) || !remove && note.kind() != Kind.PREVIEW)) {
                deliver(viewer, current);
                fail(viewer.session, request, "Annotation Already Changed");
                return;
            }
            if (remove) note = current.note();
        } else if (remove || request.revision() != 0) {
            fail(viewer.session, request, "Annotation Already Removed");
            return;
        } else if (board.live.size() >= MAX_NOTES || board.points + note.points().size() > MAX_POINTS) {
            fail(viewer.session, request, "Map Is Full • Remove A Drawing First");
            return;
        }
        String author = viewer.session.getCollaborationIdentity().displayName();
        if (author.isBlank() || author.length() > 96) author = "Viewer";
        Frame next = new Frame(request.action(), viewer.ticket, request.world(), request.mutation(), board.sequence + 1, author, note);
        if (note.persist()) StorageSafety.writeBytesAtomicStrict(board.file(key), MapNotes.encode(next));
        publish(board, key, next);
    }

    private void publish(Board board, Key key, Frame frame) {
        board.apply(key, frame);
        for (Viewer other : viewers.values()) {
            if (other.board == board && (frame.note().liveUpdate() || other.ticket.equals(frame.ticket()))) deliver(other, frame);
        }
    }

    private void deliver(Viewer viewer, Frame frame) {
        if (!viewer.session.getConnection().isOpen()) return;
        try {
            send.accept(viewer.session, MapNotes.encode(frame.forViewer(viewer.ticket)));
        } catch (RuntimeException error) {
            Log.warn("Map Viewer Update Failed: " + error.getMessage());
        }
    }

    private void fail(Session session, Frame request, String error) {
        send.accept(session, MapNotes.encode(new Frame(Action.ERROR, request.ticket(), request.world(), request.mutation(), 0, error, null)));
    }

    private void leave(Viewer viewer) {
        viewers.remove(viewer.ticket);
        Board board = viewer.board;
        for (Frame frame : new ArrayList<>(board.live.values())) {
            Note note = frame.note();
            if (!note.persist() && frame.ticket().equals(viewer.ticket)) {
                publish(board, new Key(note.kind(), note.id()), new Frame(Action.REMOVE, viewer.ticket, frame.world(),
                    UUID.randomUUID(), board.sequence + 1, frame.author(), note));
            }
        }
    }

    private void expire() {
        long now = System.nanoTime();
        for (Viewer viewer : new ArrayList<>(viewers.values())) {
            if (!viewer.session.getConnection().isOpen() || now - viewer.seen > TimeUnit.SECONDS.toNanos(45)) leave(viewer);
        }
    }

    void disconnect(Session session) {
        submit(() -> {
            for (Viewer viewer : new ArrayList<>(viewers.values())) if (viewer.session == session) leave(viewer);
        });
    }

    @Override public void close() {
        timer.cancel(false);
        worker.shutdown();
    }
}
