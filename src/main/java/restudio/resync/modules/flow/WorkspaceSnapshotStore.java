package restudio.resync.modules.flow;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.core.CollaborationIdentity;
import restudio.resync.core.Session;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Author;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Reference;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Request;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Response;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class WorkspaceSnapshotStore {
    private final Map<Key, Member> members = new LinkedHashMap<>();
    private long bytes;

    synchronized boolean join(Object scope, Session session, Object authority) {
        Key key = new Key(scope, session);
        Member member = members.get(key);
        boolean changed = member == null || !Objects.equals(member.authority, authority);
        if (member != null && changed) remove(key);
        members.computeIfAbsent(key, ignored -> new Member(authority));
        return changed;
    }

    synchronized boolean matches(Object scope, Session session, Object authority) {
        Member member = members.get(new Key(scope, session));
        return member != null && Objects.equals(member.authority, authority);
    }

    synchronized Set<Session> owners(Object scope) {
        Set<Session> owners = new LinkedHashSet<>();
        members.keySet().forEach(key -> { if (key.scope == scope) owners.add(key.session); });
        return Set.copyOf(owners);
    }

    synchronized void unpin(Object scope, Session session) {
        Member member = members.get(new Key(scope, session));
        if (member != null) { member.pins = Set.of(); member.frame = null; }
    }

    synchronized LegacyPlan legacy(Object scope, Session session, JsonObject frame) {
        Key key = new Key(scope, session);
        Member member = members.get(key);
        if (member == null || member.frame != frame) return null;
        Map<String, Stored> values = new LinkedHashMap<>();
        for (String pin : member.pins) {
            Stored stored = member.values.get(pin);
            if (stored == null) return null;
            values.put(stored.reference.id(), stored);
        }
        return new LegacyPlan(key, member, frame, Map.copyOf(values));
    }

    synchronized boolean compatible(LegacyPlan plan) {
        if (members.get(plan.key) != plan.member || plan.member.frame == null) return false;
        JsonObject current = plan.member.frame;
        return current == plan.frame || current.has("presentationRef") && plan.frame.has("presentationRef")
            && current.get("presentationRef").equals(plan.frame.get("presentationRef"))
            && plan.member.pins.size() == plan.values.size() && plan.member.pins.stream().allMatch(pin -> {
                Stored stored = plan.member.values.get(pin);
                return stored != null && plan.values.get(stored.reference.id()) == stored;
            });
    }

    synchronized Response list(Object scope, Session session, Set<Session> admitted) {
        retain(scope, admitted);
        Member member = members.get(new Key(scope, session));
        return response("list", "", member, member != null, member == null ? "Workspace Membership Has Changed" : "",
            references(scope), null, 0, "");
    }

    synchronized Result exchange(Object scope, Session session, Set<Session> admitted, Request request) {
        retain(scope, admitted);
        Member member = members.get(new Key(scope, session));
        if (member == null) return result(request, null, "Workspace Membership Has Changed");
        if (request == null || !bounded(request.requestId(), 128, false) || !bounded(request.op(), 16, false)) {
            return result(request, member, "Invalid Snapshot Request");
        }
        if (request.op().equals("hello")) {
            if (request.generation() != null && !request.generation().isEmpty() && !member.generation.equals(request.generation())) {
                return result(request, member, "Workspace Membership Has Changed");
            }
            return new Result(response("hello", request.requestId(), member, true, "", references(scope), null, 0, ""), false);
        }
        if (!member.generation.equals(request.generation())) return result(request, member, "Workspace Membership Has Changed");
        if (request.op().equals("list")) {
            return new Result(response("list", request.requestId(), member, true, "", references(scope), null, 0, ""), false);
        }
        if (!bounded(request.viewId(), 255, true) || !bounded(request.targetType(), 64, false)
            || !bounded(request.targetId(), 160, false) || !bounded(request.id(), 255, false)) {
            return result(request, member, "Invalid Snapshot Target");
        }
        String target = request.targetType() + '\u0000' + request.targetId() + '\u0000' + request.viewId() + '\u0000' + request.id();
        return switch (request.op()) {
            case "put" -> put(session, member, target, request);
            case "get" -> get(scope, member, target, request);
            case "drop" -> drop(member, target, request);
            case "frame" -> frame(member, request);
            default -> result(request, member, "Unknown Snapshot Operation");
        };
    }

    synchronized void leave(Object scope, Session session) {
        remove(new Key(scope, session));
    }

    synchronized void retire(Object scope) {
        for (Key key : List.copyOf(members.keySet())) if (key.scope == scope) remove(key);
    }

    synchronized void clear() {
        members.clear();
        bytes = 0;
    }

    private Result put(Session session, Member member, String target, Request request) {
        if (request.index() < 0 || request.total() < 1 || request.total() > WorkspaceSnapshotProtocol.MAX_CHUNKS
            || request.index() >= request.total() || request.bytes() < 0 || request.bytes() > WorkspaceSnapshotProtocol.MAX_PAYLOAD_BYTES
            || request.data() == null) return result(request, member, "Invalid Snapshot Chunk");
        int size = request.data().getBytes(StandardCharsets.UTF_8).length;
        if (size > WorkspaceSnapshotProtocol.MAX_CHUNK_BYTES) return result(request, member, "Snapshot Chunk Is Too Large");
        Stored stored = member.values.get(target);
        if (stored != null && stored.reference.id().equals(request.id())) {
            if (stored.reference.total() != request.total() || stored.reference.bytes() != request.bytes()
                || !stored.chunks.get(request.index()).equals(request.data())) return result(request, member, "Snapshot Identity Has Changed");
            return new Result(response("put", request.requestId(), member, true, "", List.of(), stored.reference, request.index(), ""), false);
        }
        Upload upload = member.upload;
        if (request.index() == 0 && (upload == null || !upload.matches(target, request))) {
            discard(member);
            if (!member.values.containsKey(target) && slots() >= WorkspaceSnapshotProtocol.MAX_REFERENCES) {
                return result(request, member, "Too Many Shared Snapshots");
            }
            upload = new Upload(target, request);
            member.upload = upload;
        }
        if (upload == null || !upload.matches(target, request)) return result(request, member, "Snapshot Upload Has Changed");
        if (request.index() < upload.chunks.size()) {
            if (!upload.chunks.get(request.index()).equals(request.data())) return result(request, member, "Snapshot Chunk Has Changed");
            return new Result(response("put", request.requestId(), member, true, "", List.of(), null, request.index(), ""), false);
        }
        if (request.index() != upload.chunks.size()) return result(request, member, "Snapshot Chunk Is Out Of Order");
        if (upload.bytes + size > upload.expected || bytes + size > WorkspaceSnapshotProtocol.MAX_RETAINED_BYTES) {
            return result(request, member, "Shared Snapshot Memory Is Full");
        }
        upload.chunks.add(request.data());
        upload.bytes += size;
        upload.updated = System.nanoTime();
        bytes += size;
        if (upload.chunks.size() != upload.total) {
            return new Result(response("put", request.requestId(), member, true, "", List.of(), null, request.index(), ""), false);
        }
        if (upload.bytes != upload.expected) {
            discard(member);
            return result(request, member, "Snapshot Is Incomplete");
        }
        CollaborationIdentity identity = session.getCollaborationIdentity();
        if (identity == null) identity = CollaborationIdentity.client(session.getSessionId());
        Reference reference = new Reference(session.getSessionId(), new Author(identity.subjectId(), identity.displayName(), identity.avatar(), identity.source()),
            request.targetType(), request.targetId(), request.viewId(), request.id(), upload.total, upload.bytes);
        Stored previous = member.values.put(target, new Stored(reference, List.copyOf(upload.chunks)));
        if (previous != null) bytes -= previous.reference.bytes();
        member.upload = null;
        return new Result(response("put", request.requestId(), member, true, "", List.of(), reference, request.index(), ""), true);
    }

    private Result get(Object scope, Member member, String target, Request request) {
        if (!bounded(request.ownerSessionId(), 255, false)) return result(request, member, "Invalid Snapshot Owner");
        Stored stored = null;
        for (Map.Entry<Key, Member> entry : members.entrySet()) {
            if (entry.getKey().scope == scope && entry.getKey().session.getSessionId().equals(request.ownerSessionId())) {
                stored = entry.getValue().values.get(target);
                break;
            }
        }
        if (stored == null || !stored.reference.id().equals(request.id()) || request.index() < 0 || request.index() >= stored.chunks.size()) {
            return result(request, member, "Shared Snapshot Is Unavailable");
        }
        return new Result(response("get", request.requestId(), member, true, "", List.of(), stored.reference,
            request.index(), stored.chunks.get(request.index())), false);
    }

    private Result drop(Member member, String target, Request request) {
        if (member.pins.contains(target)) return result(request, member, "Shared Snapshot Is Referenced");
        Stored stored = member.values.get(target);
        if (stored != null && !stored.reference.id().equals(request.id())) return result(request, member, "Snapshot Identity Has Changed");
        if (member.upload != null && member.upload.target.equals(target) && member.upload.id.equals(request.id())) discard(member);
        if (stored != null) {
            member.values.remove(target);
            bytes -= stored.reference.bytes();
            stored.retired = true;
            for (Stored value : member.values.values()) {
                Projection projection = value.projection;
                if (projection != null && projection.inputs.contains(stored)) value.projection = null;
            }
        }
        return new Result(response("drop", request.requestId(), member, true, "", List.of(), null, 0, ""), stored != null);
    }

    private Result frame(Member member, Request request) {
        if (request.data() == null || request.data().getBytes(StandardCharsets.UTF_8).length > WorkspaceSnapshotProtocol.MAX_FRAME_BYTES) {
            return result(request, member, "Workspace Frame Is Too Large");
        }
        try {
            JsonElement decoded = JsonParser.parseString(request.data());
            if (!decoded.isJsonObject()) return result(request, member, "Invalid Workspace Frame");
            JsonObject state = decoded.getAsJsonObject();
            Set<String> references = new LinkedHashSet<>();
            if (state.has("snapshotRefs")) {
                if (!state.get("snapshotRefs").isJsonArray() || state.getAsJsonArray("snapshotRefs").size() > WorkspaceSnapshotProtocol.MAX_REFERENCES) {
                    return result(request, member, "Invalid Snapshot References");
                }
                for (JsonElement value : state.getAsJsonArray("snapshotRefs")) {
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || !bounded(value.getAsString(), 255, false)) {
                        return result(request, member, "Invalid Snapshot Reference");
                    }
                    references.add(value.getAsString());
                }
            }
            if (state.has("presentationRef")) {
                JsonElement value = state.get("presentationRef");
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || !bounded(value.getAsString(), 255, false)) {
                    return result(request, member, "Invalid Presentation Reference");
                }
                references.add(value.getAsString());
            }
            if (references.size() > WorkspaceSnapshotProtocol.MAX_REFERENCES) return result(request, member, "Too Many Snapshot References");
            Set<String> pins = new LinkedHashSet<>();
            String target = request.targetType() + '\u0000' + request.targetId() + '\u0000' + request.viewId() + '\u0000';
            for (String id : references) {
                String key = target + id;
                if (!member.values.containsKey(key)) return result(request, member, "Workspace Frame Snapshot Is Unavailable");
                pins.add(key);
            }
            member.pins = Set.copyOf(pins);
            member.frame = state;
            return new Result(response("frame", request.requestId(), member, true, "", List.of(), null, 0, ""), false, state);
        } catch (RuntimeException failure) {
            return result(request, member, "Invalid Workspace Frame");
        }
    }

    private void retain(Object scope, Set<Session> admitted) {
        long now = System.nanoTime();
        for (Key key : List.copyOf(members.keySet())) {
            Member member = members.get(key);
            if (key.scope == scope && !admitted.contains(key.session)) remove(key);
            else if (member.upload != null && now - member.upload.updated >= TimeUnit.SECONDS.toNanos(30)) discard(member);
        }
    }

    private List<Reference> references(Object scope) {
        List<Reference> references = new ArrayList<>();
        members.forEach((key, member) -> {
            if (key.scope == scope) member.values.values().forEach(value -> references.add(value.reference));
        });
        return List.copyOf(references);
    }

    private int slots() {
        int count = 0;
        for (Member member : members.values()) {
            count += member.values.size();
            if (member.upload != null && !member.values.containsKey(member.upload.target)) count++;
        }
        return count;
    }

    private void remove(Key key) {
        Member member = members.remove(key);
        if (member == null) return;
        discard(member);
        member.values.values().forEach(value -> { value.retired = true; bytes -= value.reference.bytes(); });
    }

    private void discard(Member member) {
        if (member.upload != null) bytes -= member.upload.bytes;
        member.upload = null;
    }

    private Result result(Request request, Member member, String error) {
        return new Result(response(request == null ? "" : boundedReply(request.op(), 16), request == null ? "" : boundedReply(request.requestId(), 128),
            member, false, error, List.of(), null, request == null ? 0 : request.index(), ""), false);
    }

    private Response response(String op, String requestId, Member member, boolean ok, String error, List<Reference> references,
                              Reference reference, int index, String data) {
        return new Response(WorkspaceSnapshotProtocol.VERSION, op, requestId, member == null ? "" : member.generation,
            ok, error, references, reference, index, data);
    }

    private boolean bounded(String value, int limit, boolean empty) {
        return value != null && value.length() <= limit && value.indexOf('\u0000') < 0 && (empty || !value.isBlank());
    }

    private static String boundedReply(String value, int limit) { return value != null && value.length() <= limit ? value : ""; }

    record Result(Response response, boolean changed, JsonObject frame) {
        private Result(Response response, boolean changed) { this(response, changed, null); }
    }

    private record Key(Object scope, Session session) {}

    static final class LegacyPlan {
        private final Key key;
        private final Member member;
        private final JsonObject frame;
        private final Map<String, Stored> values;

        private LegacyPlan(Key key, Member member, JsonObject frame, Map<String, Stored> values) {
            this.key = key;
            this.member = member;
            this.frame = frame;
            this.values = values;
        }

        JsonObject project(boolean prepare) {
            JsonObject body = new JsonObject();
            if (frame.has("presentationRef")) {
                Stored presentation = values.get(frame.get("presentationRef").getAsString());
                if (presentation == null) throw new IllegalStateException("Presentation Snapshot Is Unavailable");
                JsonObject expanded = presentation.presentation(values, prepare);
                if (expanded == null) return null;
                expanded.entrySet().forEach(entry -> body.add(entry.getKey(), entry.getValue()));
            } else {
                for (Stored stored : values.values()) {
                    if (prepare) stored.decode();
                    else if (stored.decoded == null) return null;
                }
                JsonObject expanded = expand(frame, values, 0).getAsJsonObject();
                expanded.remove("snapshotRefs");
                return expanded;
            }
            for (Map.Entry<String, JsonElement> entry : frame.entrySet()) {
                if (!entry.getKey().equals("presentationRef") && !entry.getKey().equals("snapshotRefs")) body.add(entry.getKey(), entry.getValue());
            }
            return body;
        }

        private static JsonElement expand(JsonElement value, Map<String, Stored> values, int depth) {
            if (depth > 128) throw new IllegalArgumentException("Shared Presentation Is Too Deep");
            if (value.isJsonObject()) {
                JsonObject result = new JsonObject();
                JsonObject object = value.getAsJsonObject();
                for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                    if (!entry.getKey().equals("itemsRef")) result.add(entry.getKey(), expand(entry.getValue(), values, depth + 1));
                }
                if (object.has("itemsRef")) {
                    Stored catalog = values.get(object.get("itemsRef").getAsString());
                    if (catalog == null) throw new IllegalStateException("Presentation Catalog Is Unavailable");
                    JsonElement items = catalog.decoded;
                    if (items == null) throw new IllegalStateException("Presentation Catalog Is Not Ready");
                    if (!items.isJsonArray()) throw new IllegalArgumentException("Presentation Catalog Is Invalid");
                    result.add("items", items);
                }
                return result;
            }
            if (value.isJsonArray()) {
                JsonArray result = new JsonArray();
                value.getAsJsonArray().forEach(item -> result.add(expand(item, values, depth + 1)));
                return result;
            }
            return value;
        }
    }

    private static final class Stored {
        private final Reference reference;
        private final List<String> chunks;
        private volatile JsonElement decoded;
        private volatile Projection projection;
        private volatile RuntimeException decodeFailure;
        private volatile boolean retired;

        private Stored(Reference reference, List<String> chunks) { this.reference = reference; this.chunks = chunks; }

        private synchronized JsonElement decode() {
            if (decodeFailure != null) throw decodeFailure;
            if (decoded == null) {
                try { decoded = JsonParser.parseString(String.join("", chunks)); }
                catch (RuntimeException failure) { decodeFailure = failure; throw failure; }
            }
            return decoded;
        }

        private JsonObject presentation(Map<String, Stored> values, boolean prepare) {
            Set<Stored> inputs = Set.copyOf(values.values());
            Projection current = projection;
            if (current != null && current.inputs.equals(inputs)) return current.value();
            if (!prepare) return null;
            for (Stored stored : values.values()) stored.decode();
            synchronized (this) {
                current = projection;
                if (current == null || !current.inputs.equals(inputs)) {
                    try {
                        if (!decoded.isJsonObject()) throw new IllegalArgumentException("Shared Presentation Is Invalid");
                        current = new Projection(inputs, LegacyPlan.expand(decoded, values, 0).getAsJsonObject(), null);
                    } catch (RuntimeException failure) { current = new Projection(inputs, null, failure); }
                    projection = current;
                }
                if (inputs.stream().anyMatch(stored -> stored.retired)) {
                    if (projection == current) projection = null;
                    throw new IllegalStateException("Shared Presentation Has Changed");
                }
                return current.value();
            }
        }
    }

    private record Projection(Set<Stored> inputs, JsonObject document, RuntimeException failure) {
        private JsonObject value() {
            if (failure != null) throw failure;
            return document;
        }
    }

    private static final class Member {
        private final String generation = UUID.randomUUID().toString();
        private final Object authority;
        private final Map<String, Stored> values = new LinkedHashMap<>();
        private Upload upload;
        private Set<String> pins = Set.of();
        private JsonObject frame;

        private Member(Object authority) { this.authority = authority; }
    }

    private static final class Upload {
        private final String target;
        private final String id;
        private final int total;
        private final long expected;
        private final List<String> chunks = new ArrayList<>();
        private long bytes;
        private long updated = System.nanoTime();

        private Upload(String target, Request request) {
            this.target = target;
            id = request.id();
            total = request.total();
            expected = request.bytes();
        }

        private boolean matches(String target, Request request) {
            return this.target.equals(target) && id.equals(request.id()) && total == request.total() && expected == request.bytes();
        }
    }
}
