package restudio.resync.protocol;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Cut;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

public final class MapNotes {
    public static final int VERSION = 2;
    public static final int MAX_POINTS = 512;
    public static final int MAX_BYTES = 8192;
    private static final int MAGIC = 0xD6;

    private MapNotes() {}

    public enum Action { WATCH, KEEP, CLOSE, PUT, REMOVE, READY, ERROR }
    public enum Kind { WAYPOINT, DRAWING, PREVIEW }

    public record Point(int x, int z, int dx, int dz, boolean start) {
        public Point(int x, int z) { this(x, z, 128, 128, false); }
        public double worldX() { return x + dx / 256.0; }
        public double worldZ() { return z + dz / 256.0; }

        public Point {
            check((dx | dz) >= 0 && dx < 256 && dz < 256);
            check(x >= -30_000_000 && x < 30_000_000 && z >= -30_000_000 && z < 30_000_000);
        }
    }

    public record Note(UUID id, Kind kind, boolean persist, boolean liveUpdate, String label, List<Point> points, Bounds bounds, Cut cut, long millis) {
        public Note {
            check(id != null && kind != null && label != null && label.length() <= 48 && millis >= 0);
            for (int i = 0; i < label.length(); i++) check(label.charAt(i) >= 32 && label.charAt(i) != 127);
            points = List.copyOf(points);
            if (kind == Kind.PREVIEW) {
                check(!persist && cut != null && bounds != null && points.isEmpty());
                check(bounds.minX() >= -30_000_000 && bounds.maxX() < 30_000_000 && bounds.minZ() >= -30_000_000 && bounds.maxZ() < 30_000_000);
            } else {
                check(cut == null && bounds == null && millis == 0);
                check(kind == Kind.WAYPOINT ? points.size() == 1 : points.size() >= 2 && points.size() <= MAX_POINTS);
            }
        }
    }

    public record Frame(Action action, UUID ticket, String world, UUID mutation, long revision, String author, Note note) {
        public Frame {
            check(action != null && ticket != null && world != null && !world.isBlank() && author != null && revision >= 0);
            check((action == Action.PUT || action == Action.REMOVE) == (note != null));
            if (note != null) check(mutation != null);
        }

        public Frame(Action action, UUID ticket, String world) {
            this(action, ticket, world, null, 0, "", null);
        }

        public Frame forViewer(UUID viewer) {
            return new Frame(action, viewer, world, mutation, revision, author, note);
        }
    }

    public static boolean matches(byte[] bytes) {
        return bytes != null && bytes.length >= 2 && (bytes[0] & 255) == MAGIC;
    }

    public static byte[] encode(Frame frame) {
        var out = new ReBit.Writer(MAX_BYTES);
        out.octet(MAGIC);
        out.octet(VERSION);
        out.octet(frame.action.ordinal());
        uuid(out, frame.ticket);
        text(out, frame.world, 1024);
        out.octet(frame.mutation == null ? 0 : 1);
        if (frame.mutation != null) uuid(out, frame.mutation);
        out.number(frame.revision);
        text(out, frame.author, 512);
        Note note = frame.note;
        if (note != null) {
            uuid(out, note.id);
            out.octet(note.kind.ordinal());
            out.octet((note.persist ? 1 : 0) | (note.liveUpdate ? 2 : 0));
            text(out, note.label, 192);
            if (note.kind == Kind.PREVIEW) {
                Bounds b = note.bounds;
                out.signed(b.minX());
                out.signed(b.minY());
                out.signed(b.minZ());
                out.signed(b.maxX());
                out.signed(b.maxY());
                out.signed(b.maxZ());
                Cut c = note.cut;
                uuid(out, c.authority());
                out.fixed64(c.incarnation());
                text(out, c.dimension(), 1024);
                out.number(c.tick());
                out.number(c.sequence());
                out.number(note.millis);
            } else {
                out.number(note.points.size());
                for (Point point : note.points) {
                    out.signed(point.x);
                    out.signed(point.z);
                    out.octet(point.dx);
                    out.octet(point.dz);
                    out.octet(point.start ? 1 : 0);
                }
            }
        }
        return out.toByteArray();
    }

    public static Frame decode(byte[] bytes) {
        var in = new ReBit.Reader(bytes, MAX_BYTES);
        check(in.next() == MAGIC);
        int version = in.next();
        check(version == 1 || version == VERSION);
        Action action = Action.values()[in.size(Action.values().length - 1)];
        UUID ticket = uuid(in);
        String world = text(in, 1024);
        UUID mutation = in.size(1) == 1 ? uuid(in) : null;
        long revision = in.number();
        String author = text(in, 512);
        Note note = null;
        if (action == Action.PUT || action == Action.REMOVE) {
            UUID id = uuid(in);
            Kind kind = Kind.values()[in.size(Kind.values().length - 1)];
            int flags = in.size(3);
            String label = text(in, 192);
            if (kind == Kind.PREVIEW) {
                var bounds = new Bounds(coord(in), coord(in), coord(in), coord(in), coord(in), coord(in));
                Cut cut = new Cut(uuid(in), in.fixed64(), text(in, 1024), in.number(), in.number());
                note = new Note(id, kind, (flags & 1) != 0, (flags & 2) != 0, label, List.of(), bounds, cut, in.number());
            } else {
                int count = in.size(MAX_POINTS);
                var points = new ArrayList<Point>(count);
                for (int i = 0; i < count; i++) {
                    int x = coord(in), z = coord(in);
                    points.add(version == 1 ? new Point(x, z) : new Point(x, z, in.next(), in.next(), in.size(1) == 1));
                }
                note = new Note(id, kind, (flags & 1) != 0, (flags & 2) != 0, label, points, null, null, 0);
            }
        }
        check(in.remaining() == 0);
        return new Frame(action, ticket, world, mutation, revision, author, note);
    }

    private static int coord(ReBit.Reader in) {
        long value = in.signed();
        check((int) value == value);
        return (int) value;
    }

    private static void uuid(ReBit.Writer out, UUID id) {
        String text = id.toString();
        long bits = 0;
        for (int i = 0; i < text.length(); i++) {
            char digit = text.charAt(i);
            if (digit == '-') continue;
            bits = (bits << 4) | Character.digit(digit, 16);
            if (i == 17) out.fixed64(bits);
        }
        out.fixed64(bits);
    }

    private static UUID uuid(ReBit.Reader in) {
        long high = in.fixed64();
        long low = in.fixed64();
        char[] text = new char[36];
        for (int i = 35; i >= 0; i--) {
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                text[i] = '-';
            } else if (i > 18) {
                text[i] = Character.forDigit((int) low & 15, 16);
                low >>>= 4;
            } else {
                text[i] = Character.forDigit((int) high & 15, 16);
                high >>>= 4;
            }
        }
        return UUID.fromString(new String(text));
    }

    private static void text(ReBit.Writer out, String text, int limit) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        check(bytes.length <= limit);
        out.number(bytes.length);
        out.bytes(bytes);
    }

    private static String text(ReBit.Reader in, int limit) {
        byte[] bytes = in.bytes(in.size(limit));
        String value = new String(bytes, StandardCharsets.UTF_8);
        check(Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8)));
        return value;
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid Map Annotation");
    }
}
