package restudio.resync.hologram;

import restudio.resync.hologram.HologramDefinition.Animation;
import restudio.resync.hologram.HologramDefinition.Transform;
import restudio.resync.hologram.HologramDefinition.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class HologramPose {
    public record Projection(Vector anchor, Frame content) { }
    public static final class Frame {
        private final long version;
        private final float[] matrix;

        private Frame(long version, float[] matrix) { this.version = version; this.matrix = matrix; }
        public long version() { return version; }
        public float[] matrix() { return matrix.clone(); }
        public float x() { return matrix[12]; }
        public float y() { return matrix[13]; }
        public float z() { return matrix[14]; }
    }

    private final Map<String, Track> sections = new HashMap<>();
    private final Map<String, Track> lines = new HashMap<>();
    private final Map<String, Group> pageGroups = new HashMap<>();
    private final List<Group> groups = new ArrayList<>();
    private float yaw = Float.NaN;
    private float pitch = Float.NaN;
    private long orientationVersion;
    private float[] orientation = identity();
    private long nextVersion;

    public HologramPose(HologramDefinition definition) {
        for (var section : definition.sections()) {
            Track parent = new Track(section.id() + '/', null, section.transform(), section.animation());
            sections.put(section.id(), parent);
            for (var line : section.lines()) lines.put(section.id() + '/' + line.id(), new Track(section.id() + '/' + line.id(), parent, line.transform(), line.animation()));
        }
        for (var page : definition.pages()) {
            List<Track> members = new ArrayList<>();
            for (String section : page.sections()) for (var line : definition.sections().stream().filter(value -> value.id().equals(section)).findFirst().orElseThrow().lines()) {
                members.add(lines.get(section + '/' + line.id()));
            }
            Group group = new Group(members);
            groups.add(group);
            for (String section : page.sections()) pageGroups.put(section, group);
        }
    }

    public void update(double tick, float yaw, float pitch) {
        updateBases(tick, yaw, pitch, Map.of());
    }

    public void updateBase(double tick, float yaw, float pitch, String section, String line, Transform pose) {
        updateBases(tick, yaw, pitch, section == null || pose == null ? Map.of() : Map.of(section + '/' + (line == null ? "" : line), pose));
    }

    public void updateBases(double tick, float yaw, float pitch, Map<String, Transform> edits) {
        if (this.yaw != yaw || this.pitch != pitch) {
            this.yaw = yaw; this.pitch = pitch;
            orientation = multiply(rotation(1, (float) -Math.toRadians(yaw)), rotation(0, (float) Math.toRadians(pitch)));
            orientationVersion++;
        }
        sections.values().forEach(track -> track.update(tick, edits.get(track.key)));
        lines.values().forEach(track -> track.update(tick, edits.get(track.key)));
        groups.forEach(Group::update);
    }

    public Frame section(String id) { return sections.get(id).frame; }
    public Frame line(String section, String line) { return lines.get(section + '/' + line).frame; }

    public Projection project(String section, String line, HologramPages.State page, boolean world) {
        Track track = line == null || line.isBlank() ? sections.get(section) : lines.get(section + '/' + line);
        if (track == null || track.frame == null) throw new IllegalArgumentException("Hologram pose is unavailable");
        Group group = pageGroups.get(section);
        long centerVersion = group == null || page.transform().equals(Transform.IDENTITY) ? 0 : group.version;
        if (track.projected != null && track.projectedFrame == track.frame.version && track.projectedCenter == centerVersion
            && track.projectedWorld == world && page.equals(track.projectedPage)) return track.projected;
        Vector center = group == null ? Vector.ZERO : group.center;
        float[] base = track.frame.matrix;
        Transform transition = page.transform();
        float[] content;
        Vector anchor;
        if (world) {
            float[] local = base.clone();
            local[12] = 0; local[13] = 0; local[14] = 0;
            content = multiply(matrix(transition), local);
            anchor = new Vector(center.x() + (base[12] - center.x()) * transition.scale().x(),
                center.y() + (base[13] - center.y()) * transition.scale().y(), center.z() + (base[14] - center.z()) * transition.scale().z());
        } else {
            float[] around = matrix(transition);
            around[12] += center.x() - around[0] * center.x() - around[4] * center.y() - around[8] * center.z();
            around[13] += center.y() - around[1] * center.x() - around[5] * center.y() - around[9] * center.z();
            around[14] += center.z() - around[2] * center.x() - around[6] * center.y() - around[10] * center.z();
            content = multiply(around, base);
            anchor = Vector.ZERO;
        }
        track.projected = new Projection(anchor, new Frame(++nextVersion, content));
        track.projectedFrame = track.frame.version;
        track.projectedCenter = centerVersion;
        track.projectedPage = page;
        track.projectedWorld = world;
        return track.projected;
    }

    private static final class Group {
        private final List<Track> members;
        private final long[] versions;
        private long version;
        private Vector center = Vector.ZERO;

        private Group(List<Track> members) {
            this.members = List.copyOf(members);
            versions = new long[members.size()];
        }

        private void update() {
            boolean changed = false;
            for (int index = 0; index < members.size(); index++) {
                long next = members.get(index).frame.version;
                if (versions[index] != next) { versions[index] = next; changed = true; }
            }
            if (!changed) return;
            float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
            float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
            for (Track track : members) {
                minX = Math.min(minX, track.frame.x()); minY = Math.min(minY, track.frame.y()); minZ = Math.min(minZ, track.frame.z());
                maxX = Math.max(maxX, track.frame.x()); maxY = Math.max(maxY, track.frame.y()); maxZ = Math.max(maxZ, track.frame.z());
            }
            center = members.isEmpty() ? Vector.ZERO : new Vector((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
            version++;
        }
    }

    private final class Track {
        private final String key;
        private final Track parent;
        private final float[] base;
        private final Animation animation;
        private double age = Double.NEGATIVE_INFINITY;
        private long parentVersion = Long.MIN_VALUE;
        private Transform sampled;
        private Transform edit;
        private float[] currentBase;
        private float[] local;
        private Frame frame;
        private Projection projected;
        private long projectedFrame, projectedCenter;
        private boolean projectedWorld;
        private HologramPages.State projectedPage;

        private Track(String key, Track parent, Transform transform, Animation animation) {
            this.key = key; this.parent = parent; this.animation = animation; base = matrix(transform); currentBase = base; local = base;
        }

        private void update(double tick, Transform pose) {
            boolean changed = frame == null;
            if (!Objects.equals(edit, pose)) {
                edit = pose;
                currentBase = pose == null ? base : matrix(pose);
                local = sampled == null ? currentBase : multiply(currentBase, matrix(sampled));
                changed = true;
            }
            if (!animation.frames().isEmpty() && age != tick
                && !(animation.mode().equals("once") && age >= animation.durationTicks() && tick >= age)) {
                Transform value = animation.at(tick);
                age = tick;
                if (!value.equals(sampled)) { sampled = value; local = multiply(currentBase, matrix(value)); changed = true; }
            }
            long version = parent == null ? orientationVersion : parent.frame.version();
            if (changed || version != parentVersion) {
                parentVersion = version;
                frame = new Frame(++nextVersion, multiply(parent == null ? orientation : parent.frame.matrix, local));
            }
        }
    }

    private static float[] matrix(Transform transform) {
        Vector translation = transform.translation(), angles = transform.rotation(), scale = transform.scale();
        float[] result = identity();
        result[12] = (float) translation.x(); result[13] = (float) translation.y(); result[14] = (float) translation.z();
        result = multiply(result, rotation(0, (float) Math.toRadians(angles.x())));
        result = multiply(result, rotation(1, (float) Math.toRadians(angles.y())));
        result = multiply(result, rotation(2, (float) Math.toRadians(angles.z())));
        for (int row = 0; row < 4; row++) { result[row] *= (float) scale.x(); result[4 + row] *= (float) scale.y(); result[8 + row] *= (float) scale.z(); }
        return result;
    }

    private static float[] rotation(int axis, float angle) {
        float[] result = identity();
        float sin = (float) Math.sin(angle), cos = (float) Math.cos(angle);
        int first = (axis + 1) % 3, second = (axis + 2) % 3;
        result[first * 4 + first] = cos; result[second * 4 + second] = cos;
        result[first * 4 + second] = sin; result[second * 4 + first] = -sin;
        return result;
    }

    private static float[] multiply(float[] left, float[] right) {
        float[] result = new float[16];
        for (int column = 0; column < 4; column++) for (int row = 0; row < 4; row++) {
            for (int index = 0; index < 4; index++) result[column * 4 + row] += left[index * 4 + row] * right[column * 4 + index];
        }
        return result;
    }

    private static float[] identity() { return new float[]{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1}; }
}
