package restudio.resync.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import restudio.resync.migration.AtomicFiles;
import restudio.resync.migration.MigrationPaths;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class FileNetworkHubStore implements NetworkHubStore {
    private static final int FORMAT_VERSION = 1;
    private static final String FORMAT = "resync-network-hub";
    private static final int MAXIMUM_STORE_BYTES = 268_435_456;
    private static final int MAXIMUM_RECORDS = 1_000_000;
    private static final int MAXIMUM_AUDITS = 4096;
    private static final int MINIMUM_CHECKPOINT_BYTES = 65_536;
    private static final int MAXIMUM_LOG_BYTES = 4_194_304;
    private static final int MAXIMUM_COMMITS = 256;
    private static final byte RECORD_SEPARATOR = 0x1e;
    private static final Set<NetworkTransferStatus> TERMINAL_TRANSFERS = Set.of(NetworkTransferStatus.COMMITTED, NetworkTransferStatus.ABORTED, NetworkTransferStatus.TIMED_OUT);
    private static final Gson JSON = new GsonBuilder().registerTypeAdapter(byte[].class, new TypeAdapter<byte[]>() {
        @Override
        public void write(JsonWriter writer, byte[] bytes) throws IOException {
            writer.value(Base64.getEncoder().encodeToString(bytes));
        }

        @Override
        public byte[] read(JsonReader reader) throws IOException {
            String encoded = reader.nextString();
            if (encoded.length() > MAXIMUM_STORE_BYTES) {
                throw new IOException("Network Payload Is Too Large");
            }
            try {
                return Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException exception) {
                throw new IOException("Network Payload Is Not Base64", exception);
            }
        }
    }.nullSafe()).disableHtmlEscaping().create();
    private final Path file;
    private final ThreadPoolExecutor executor;
    private final int queueCapacity;
    private final int maximumVariableBytes;
    private final int maximumEventBytes;
    private final int maximumSnapshotBytes;
    private final Object submissionMonitor = new Object();
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile Thread worker;
    private boolean closing;
    private State resident;
    private int checkpointBytes;
    private int logBytes;
    private int commits;
    private String previousDigest;
    private BasicFileAttributes stamp;
    private FileChannel leaseChannel;
    private FileLock lease;

    public FileNetworkHubStore(Path file) {
        this(file, 1024, 1_048_576, 4_194_304, 16_777_216);
    }

    public FileNetworkHubStore(Path file, int queueCapacity) {
        this(file, queueCapacity, 1_048_576, 4_194_304, 16_777_216);
    }

    public FileNetworkHubStore(Path file, int queueCapacity, int maximumVariableBytes, int maximumEventBytes, int maximumSnapshotBytes) {
        this.file = MigrationPaths.requirePath(file, "Network Store File");
        this.queueCapacity = Math.clamp(queueCapacity, 32, Integer.MAX_VALUE - 1);
        this.maximumVariableBytes = Math.max(0, maximumVariableBytes);
        this.maximumEventBytes = Math.max(0, maximumEventBytes);
        this.maximumSnapshotBytes = Math.max(0, maximumSnapshotBytes);
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(this.queueCapacity + 1), runnable -> {
            Thread thread = new Thread(runnable, "resync-network-store");
            thread.setDaemon(true);
            worker = thread;
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public CompletableFuture<Void> open() {
        return submit("Open Network Store", () -> {
            if (resident != null) {
                return null;
            }
            if (lease != null) throw new IOException("Network Store Requires Close And Reopen");
            MigrationPaths.requireWritableParent(file);
            Files.createDirectories(file.getParent());
            acquireLease();
            try {
                load();
            } catch (Exception | Error failure) {
                try {
                    releaseLease();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
            return null;
        });
    }

    private void acquireLease() throws IOException {
        Path lock = file.resolveSibling(file.getFileName() + ".lock");
        MigrationPaths.requireWritableParent(lock);
        leaseChannel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            lease = leaseChannel.tryLock();
            if (lease == null) {
                throw new IOException("Network Store Is Already Open: " + file);
            }
        } catch (IOException | OverlappingFileLockException failure) {
            leaseChannel.close();
            throw new IOException("Network Store Is Already Open: " + file, failure);
        }
    }

    private void releaseLease() throws IOException {
        try (FileChannel channel = leaseChannel; FileLock lock = lease) {
            lease = null;
            leaseChannel = null;
        }
    }

    private void load() throws IOException {
        for (String name : List.of("network.db", "network.db-wal", "network.db-shm", "network.db-journal")) {
            Path legacy = file.resolveSibling(name);
            if (!legacy.equals(file) && Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) {
                throw legacyDatabase(legacy);
            }
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            persist(new State().freeze());
            return;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAXIMUM_STORE_BYTES) {
            throw new IOException("Network Store Must Be A Bounded Regular File");
        }
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAXIMUM_STORE_BYTES + 1);
        }
        if (bytes.length > MAXIMUM_STORE_BYTES) {
            throw new IOException("Network Store Exceeds " + MAXIMUM_STORE_BYTES + " Bytes");
        }
        if (bytes.length >= 16 && new String(bytes, 0, 16, StandardCharsets.US_ASCII).equals("SQLite format 3\u0000")) {
            throw legacyDatabase(file);
        }
        int end = 0;
        while (end < bytes.length && bytes[end] != RECORD_SEPARATOR) end++;
        JsonObject document = parse(bytes, 0, end).getAsJsonObject();
        for (String name : List.of("format", "version", "sequence", "nodes", "enrollments", "credentials", "metrics", "variables", "events", "acknowledgements", "resources", "transfers", "leases", "snapshots", "audits")) {
            if (!document.has(name) || document.get(name).isJsonNull()) {
                throw new IOException("Network Store Is Missing " + name);
            }
        }
        if (end < bytes.length) replay(document, bytes, end);
        State loaded = JSON.fromJson(document, State.class);
        validate(loaded);
        if (end < bytes.length) {
            persist(loaded.freeze());
        } else {
            install(loaded.freeze(), bytes);
        }
    }

    private static JsonElement parse(byte[] bytes, int start, int end) throws IOException {
        return JsonParser.parseString(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, start, end - start)).toString());
    }

    private static void replay(JsonObject document, byte[] bytes, int start) throws IOException {
        if (start < MINIMUM_CHECKPOINT_BYTES || bytes.length - start > MAXIMUM_LOG_BYTES) {
            throw new IOException("Invalid Network Store Log Size");
        }
        String previous = digest(bytes, start);
        Set<String> tables = new State().tables().keySet();
        int count = 0;
        while (start < bytes.length) {
            if (bytes[start] != RECORD_SEPARATOR || ++count > MAXIMUM_COMMITS) {
                throw new IOException("Invalid Network Store Record Boundary");
            }
            int end = start + 1;
            while (end < bytes.length && bytes[end] != '\n') {
                if (bytes[end] == RECORD_SEPARATOR) throw new IOException("Incomplete Network Store Record Before Another Commit");
                end++;
            }
            if (end == bytes.length) {
                if (start + 1 == end) return;
                if (bytes[start + 1] != '[') throw new IOException("Invalid Network Store Record");
                int length = 0;
                for (int i = start + 2; i < end; i++) {
                    if (bytes[i] == ',') {
                        if (end - i - 1 >= length) throw new IOException("Invalid Network Store Commit Terminator");
                        break;
                    }
                    if (bytes[i] < '0' || bytes[i] > '9') throw new IOException("Invalid Network Store Record Length");
                    length = length * 10 + bytes[i] - '0';
                    if (length > MAXIMUM_LOG_BYTES) throw new IOException("Network Store Record Is Too Large");
                }
                return;
            }
            JsonArray record = parse(bytes, start + 1, end).getAsJsonArray();
            JsonObject change = record.get(2).getAsJsonObject();
            Commit commit = Commit.encode(change);
            if (!Arrays.equals(bytes, start, end + 1, commit.bytes(), 0, commit.bytes().length)
                || !previous.equals(change.get("previous").getAsString())
                || change.get("sequence").getAsLong() != Math.incrementExact(document.get("sequence").getAsLong())) {
                throw new IOException("Network Store Commit Checksum Or Sequence Mismatch");
            }
            for (var entry : change.getAsJsonObject("changes").entrySet()) {
                String name = entry.getKey();
                if (!tables.contains(name)) throw new IOException("Unknown Network Store Table");
                JsonObject table = document.getAsJsonObject(name);
                for (var row : entry.getValue().getAsJsonObject().entrySet()) {
                    if (row.getValue().isJsonNull()) {
                        if (table.remove(row.getKey()) == null) throw new IOException("Missing Network Store Record");
                    } else {
                        table.add(row.getKey(), row.getValue());
                    }
                }
            }
            document.getAsJsonArray("audits").addAll(change.getAsJsonArray("audits"));
            document.add("sequence", change.get("sequence"));
            previous = commit.digest();
            start = end + 1;
        }
    }

    @Override
    public CompletableFuture<NetworkNode> registerNode(NetworkNode node) {
        return submit("Register Network Node", () -> {
            requireOpen();
            String key = key(node.networkId(), node.nodeId());
            NetworkNode old = resident.nodes.get(key);
            NetworkNode stored = new NetworkNode(node.networkId(), node.nodeId(), node.displayName(), node.role(),
                node.capabilities().stream().map(String::trim).filter(value -> !value.isBlank()).collect(Collectors.toSet()),
                old != null && old.revokedAt() > 0 ? NetworkNodeStatus.REVOKED : node.status(), node.heartbeatAt(), old == null ? node.revokedAt() : old.revokedAt());
            if (!stored.equals(old)) mutate(state -> state.nodes.put(key, stored));
            return stored;
        });
    }

    @Override
    public CompletableFuture<NetworkNode> updateNodeStatus(String networkId, String nodeId, NetworkNodeStatus status, long heartbeatAt) {
        if (status == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Node Status Is Required"));
        }
        return write("Update Network Node", state -> {
            String key = nodeKey(networkId, nodeId);
            NetworkNode node = state.nodes.get(key);
            if (node == null || node.revokedAt() != 0) {
                throw new NetworkStoreException("Network Node Is Missing Or Revoked");
            }
            NetworkNode changed = new NetworkNode(node.networkId(), node.nodeId(), node.displayName(), node.role(), node.capabilities(), status, heartbeatAt, node.revokedAt());
            state.nodes.put(key, changed);
            return changed;
        });
    }

    @Override
    public CompletableFuture<Void> revokeNode(String networkId, String nodeId, long revokedAt) {
        return write("Revoke Network Node", state -> {
            String key = nodeKey(networkId, nodeId);
            NetworkNode node = state.nodes.get(key);
            if (node == null) {
                throw new NetworkStoreException("Network Node Does Not Exist");
            }
            state.nodes.put(key, new NetworkNode(node.networkId(), node.nodeId(), node.displayName(), node.role(), node.capabilities(), NetworkNodeStatus.REVOKED, node.heartbeatAt(), revokedAt));
            Credential credential = state.credentials.get(key);
            if (credential != null) {
                state.credentials.put(key, new Credential(credential.hash(), credential.issuedAt(), revokedAt));
            }
            audit(state, networkId, nodeId, "node.revoked", nodeId, "", revokedAt);
            return null;
        });
    }

    @Override
    public CompletableFuture<List<NetworkNode>> listNodes(String networkId) {
        return read("List Network Nodes", state -> {
            String network = required(networkId, "Network ID");
            return state.nodes.values().stream().filter(node -> node.networkId().equals(network))
                .sorted(Comparator.comparing(NetworkNode::role).thenComparing(NetworkNode::displayName).thenComparing(NetworkNode::nodeId)).toList();
        });
    }

    @Override
    public CompletableFuture<Void> seedEnrollment(String networkId, String nodeId, byte[] tokenHash, long expiresAt, long createdAt) {
        byte[] token = tokenHash == null ? null : tokenHash.clone();
        return submit("Seed Network Enrollment", () -> {
            requireOpen();
            copyHash(token, "Enrollment Token Hash");
            String key = nodeKey(networkId, nodeId);
            Enrollment old = resident.enrollments.get(key);
            boolean same = old != null && NetworkCredentials.matches(old.hash(), token);
            if (same && old.expiresAt() == expiresAt) return null;
            mutate(state -> state.enrollments.put(key, new Enrollment(token, expiresAt, same ? old.consumedAt() : 0, same ? old.createdAt() : createdAt)));
            return null;
        });
    }

    @Override
    public CompletableFuture<Boolean> enrollNode(String networkId, String nodeId, byte[] tokenHash, byte[] credentialHash, long now) {
        byte[] token = tokenHash == null ? null : tokenHash.clone();
        byte[] credential = credentialHash == null ? null : credentialHash.clone();
        return submit("Enroll Network Node", () -> {
            requireOpen();
            copyHash(token, "Enrollment Token Hash");
            copyHash(credential, "Node Credential Hash");
            String key = nodeKey(networkId, nodeId);
            NetworkNode node = resident.nodes.get(key);
            if (node == null || node.revokedAt() != 0) return false;
            Enrollment expected = resident.enrollments.get(key);
            if (expected == null || expected.consumedAt() > 0 || expected.expiresAt() > 0 && expected.expiresAt() <= now || !NetworkCredentials.matches(expected.hash(), token)) {
                return false;
            }
            return mutate(state -> {
                state.enrollments.put(key, new Enrollment(expected.hash(), expected.expiresAt(), now, expected.createdAt()));
                state.credentials.put(key, new Credential(credential, now, 0));
                audit(state, required(networkId, "Network ID"), required(nodeId, "Node ID"), "node.enrolled", nodeId, "", now);
                return true;
            });
        });
    }

    @Override
    public CompletableFuture<Boolean> authenticateNode(String networkId, String nodeId, byte[] credentialHash) {
        byte[] credential = credentialHash == null ? null : credentialHash.clone();
        return read("Authenticate Network Node", state -> {
            copyHash(credential, "Node Credential Hash");
            String key = nodeKey(networkId, nodeId);
            NetworkNode node = state.nodes.get(key);
            if (node == null || node.revokedAt() != 0) return false;
            Credential stored = state.credentials.get(key);
            return NetworkCredentials.matches(stored == null || stored.revokedAt() != 0 ? null : stored.hash(), credential);
        });
    }

    @Override
    public CompletableFuture<NetworkVariable> compareAndSetVariable(NetworkVariable variable, long expectedRevision) {
        if (expectedRevision < 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Expected Revision Cannot Be Negative"));
        }
        NetworkPayloads.requireLimit(variable.value(), maximumVariableBytes);
        return write("Set Network Variable", state -> {
            String key = variableKey(variable.networkId(), variable.scope(), variable.scopeId(), variable.key());
            NetworkVariable old = state.variables.get(key);
            long revision = old == null || old.expired(variable.updatedAt()) ? 0 : old.revision();
            if (revision != expectedRevision) {
                throw new NetworkVariableConflictException(expectedRevision, revision);
            }
            NetworkVariable changed = new NetworkVariable(variable.networkId(), variable.scope(), variable.scopeId(), variable.key(), variable.type(), variable.value(), Math.incrementExact(revision), variable.expiresAt(), variable.originNodeId(), variable.updatedAt());
            state.variables.put(key, changed);
            audit(state, variable.networkId(), variable.originNodeId(), "variable.changed", variable.scope().name() + ":" + variable.scopeId() + ":" + variable.key(), Long.toString(changed.revision()), variable.updatedAt());
            return changed;
        });
    }

    @Override
    public CompletableFuture<Optional<NetworkVariable>> getVariable(String networkId, NetworkVariableScope scope, String scopeId, String key, long now) {
        return submit("Read Network Variable", () -> {
            requireOpen();
            String identity = variableKey(networkId, scope, scopeId, key);
            NetworkVariable variable = resident.variables.get(identity);
            if (variable != null && variable.expired(now)) {
                mutate(state -> state.variables.remove(identity));
                return Optional.empty();
            }
            return Optional.ofNullable(variable);
        });
    }

    @Override
    public CompletableFuture<List<NetworkVariable>> listVariables(String networkId, NetworkVariableScope scope, String scopeId, long now) {
        return submit("List Network Variables", () -> {
            requireOpen();
            String network = required(networkId, "Network ID");
            NetworkVariableScope resolved = scope == null ? NetworkVariableScope.NETWORK : scope;
            String scopeKey = normalized(scopeId);
            purgeExpiredVariablesNow(now);
            return resident.variables.values().stream().filter(value -> value.networkId().equals(network) && value.scope() == resolved && value.scopeId().equals(scopeKey)).sorted(Comparator.comparing(NetworkVariable::key)).toList();
        });
    }

    @Override
    public CompletableFuture<Integer> purgeExpiredVariables(long now) {
        return submit("Purge Network Variables", () -> {
            requireOpen();
            return purgeExpiredVariablesNow(now);
        });
    }

    private int purgeExpiredVariablesNow(long now) throws Exception {
        if (resident.variables.values().stream().noneMatch(value -> value.expired(now))) {
            return 0;
        }
        return mutate(state -> {
            int count = state.variables.size();
            state.variables.values().removeIf(value -> value.expired(now));
            return count - state.variables.size();
        });
    }

    @Override
    public CompletableFuture<NetworkEvent> publishEvent(NetworkEvent event) {
        return publishEvent(event, OptionalLong.empty());
    }

    public CompletableFuture<NetworkEvent> publishAuditedEvent(NetworkEvent event, long now) {
        return publishEvent(event, OptionalLong.of(now));
    }

    private CompletableFuture<NetworkEvent> publishEvent(NetworkEvent event, OptionalLong auditTime) {
        NetworkPayloads.requireLimit(event.payload(), maximumEventBytes);
        return submit("Publish Network Event", () -> {
            requireOpen();
            NetworkEvent old = resident.events.get(event.eventId());
            if (old != null) {
                if (!old.equals(event)) {
                    throw new NetworkStoreException("Event ID Is Already Used By Different Data");
                }
                return old;
            }
            return mutate(state -> {
                state.events.put(event.eventId(), event);
                auditTime.ifPresent(now -> audit(state, event.networkId(), event.originNodeId(), "event.published", event.channel() + ":" + event.subject(), NetworkPayloads.sha256(event.payload()), now));
                return event;
            });
        });
    }

    @Override
    public CompletableFuture<List<NetworkEvent>> pendingEvents(String networkId, String consumerId, int limit, long now) {
        return read("Read Network Events", state -> {
            String network = required(networkId, "Network ID");
            String consumer = required(consumerId, "Consumer ID");
            return state.events.values().stream().filter(event -> event.networkId().equals(network) && (event.expiresAt() == 0 || event.expiresAt() > now)
                && !state.acknowledgements.containsKey(key(event.eventId(), consumer))).sorted(Comparator.comparingLong(NetworkEvent::createdAt).thenComparing(NetworkEvent::eventId)).limit(Math.clamp(limit, 1, 1000)).toList();
        });
    }

    @Override
    public CompletableFuture<Void> acknowledgeEvent(String eventId, String consumerId, long acknowledgedAt) {
        return write("Acknowledge Network Event", state -> {
            String event = required(eventId, "Event ID");
            if (state.events.containsKey(event)) {
                String consumer = required(consumerId, "Consumer ID");
                state.acknowledgements.put(key(event, consumer), new Acknowledgement(event, consumer, acknowledgedAt));
            }
            return null;
        });
    }

    public CompletableFuture<Boolean> eventAcknowledged(String networkId, String eventId, String consumerId) {
        return read("Read Network Event Acknowledgement", state -> {
            NetworkEvent event = state.events.get(eventId);
            return event != null && event.networkId().equals(networkId) && state.acknowledgements.containsKey(key(eventId, consumerId));
        });
    }

    @Override
    public CompletableFuture<Integer> purgeEvents(long before, long now) {
        return submit("Purge Network Events", () -> {
            requireOpen();
            Set<String> expired = resident.events.values().stream().filter(event -> event.createdAt() < before || event.expiresAt() > 0 && event.expiresAt() <= now)
                .map(NetworkEvent::eventId).collect(Collectors.toSet());
            if (expired.isEmpty()) return 0;
            return mutate(state -> {
                expired.forEach(state.events::remove);
                state.acknowledgements.values().removeIf(ack -> expired.contains(ack.eventId()));
                return expired.size();
            });
        });
    }

    @Override
    public CompletableFuture<NetworkResource> compareAndSetResource(String networkId, String originNodeId, NetworkResourceMutation mutation, long updatedAt) {
        if (mutation == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Network Resource Mutation Is Required"));
        }
        return write("Set Network Resource", state -> {
            String network = required(networkId, "Network ID");
            String origin = required(originNodeId, "Resource Origin Node ID");
            byte[] payload = mutation.payload();
            NetworkPayloads.requireLimit(payload, NetworkResourceCodec.MAXIMUM_RESOURCE_BYTES);
            String key = resourceKey(network, mutation.type(), mutation.resourceId());
            NetworkResource old = state.resources.get(key);
            long revision = old == null ? 0 : old.revision();
            if (revision != mutation.expectedRevision()) {
                throw new NetworkResourceConflictException(mutation.expectedRevision(), revision);
            }
            NetworkResource changed = new NetworkResource(network, mutation.type(), mutation.resourceId(), Math.incrementExact(revision), NetworkPayloads.sha256(payload), payload, mutation.deleted(), origin, updatedAt);
            state.resources.put(key, changed);
            state.resourceMetadata = null;
            audit(state, network, origin, mutation.deleted() ? "resource.deleted" : "resource.saved", mutation.type() + ":" + mutation.resourceId(), Long.toString(changed.revision()), updatedAt);
            return changed;
        });
    }

    @Override
    public CompletableFuture<Optional<NetworkResource>> getResource(String networkId, String type, String resourceId) {
        return read("Read Network Resource", state -> Optional.ofNullable(state.resources.get(resourceKey(networkId, type, resourceId))));
    }

    public CompletableFuture<List<NetworkResource>> liveResources(String networkId, String type) {
        return read("Read Network Resources", state -> {
            String network = required(networkId, "Network ID");
            String requested = normalized(type).toLowerCase(Locale.ROOT);
            return state.resources.values().stream().filter(resource -> resource.networkId().equals(network) && resource.type().equals(requested) && !resource.deleted())
                .sorted(Comparator.comparing(NetworkResource::resourceId)).toList();
        });
    }

    @Override
    public CompletableFuture<NetworkResourcePage> listResources(String networkId, NetworkResourceQuery query) {
        NetworkResourceQuery requested = query == null ? NetworkResourceQuery.firstPage() : query;
        return read("List Network Resources", state -> {
            String network = required(networkId, "Network ID");
            List<NetworkResourceMetadata> metadata = state.resourceMetadata(network);
            int start = 0;
            int end = metadata.size();
            while (start < end) {
                int middle = (start + end) >>> 1;
                NetworkResourceMetadata value = metadata.get(middle);
                int type = value.type().compareTo(requested.afterType());
                if (type < 0 || type == 0 && value.resourceId().compareTo(requested.afterResourceId()) <= 0) start = middle + 1;
                else end = middle;
            }
            end = Math.min(metadata.size(), start + requested.limit());
            List<NetworkResourceMetadata> values = metadata.subList(start, end);
            NetworkResourceMetadata cursor = end < metadata.size() ? values.getLast() : null;
            return new NetworkResourcePage(values, cursor == null ? "" : cursor.type(), cursor == null ? "" : cursor.resourceId());
        });
    }

    @Override
    public CompletableFuture<PlayerTransfer> beginTransfer(String transferId, String networkId, UUID playerId, String sourceNodeId, String targetNodeId, long deadline, long now) {
        return write("Begin Player Transfer", state -> {
            String network = required(networkId, "Network ID");
            String source = required(sourceNodeId, "Source Node ID");
            String target = required(targetNodeId, "Target Node ID");
            requirePlayer(playerId);
            if (source.equals(target)) {
                throw new IllegalArgumentException("Transfer Target Must Differ From Source");
            }
            String id = required(transferId, "Transfer ID");
            PlayerTransfer duplicate = state.transfers.get(id);
            if (duplicate != null) {
                if (!duplicate.networkId().equals(network) || !duplicate.playerId().equals(playerId) || !duplicate.sourceNodeId().equals(source) || !duplicate.targetNodeId().equals(target)) {
                    throw new NetworkStoreException("Transfer ID Is Already Used By A Different Transfer");
                }
                return duplicate;
            }
            long admittedAt = Math.max(now, System.currentTimeMillis());
            requireDeadline(deadline, admittedAt);
            if (activeTransfer(state, network, playerId, admittedAt).isPresent()) {
                throw new NetworkStoreException("Player Already Has An Active Transfer");
            }
            String leaseKey = playerKey(network, playerId);
            PlayerLease existing = state.leases.get(leaseKey);
            if (existing != null && !existing.ownerNodeId().isBlank() && !existing.ownerNodeId().equals(source)) {
                throw new NetworkStoreException("Player State Is Owned By " + existing.ownerNodeId());
            }
            long epoch = existing == null ? 1 : Math.incrementExact(existing.fenceEpoch());
            state.leases.put(leaseKey, new PlayerLease(network, playerId, source, target, epoch, deadline, now));
            PlayerTransfer transfer = new PlayerTransfer(id, network, playerId, source, target, epoch, NetworkTransferStatus.SOURCE_LEASED, "", "", deadline, now, now);
            state.transfers.put(id, transfer);
            audit(state, network, source, "transfer.started", id, target, now);
            return transfer;
        });
    }

    @Override
    public CompletableFuture<PlayerStateSnapshot> commitSnapshot(String transferId, PlayerStateSnapshot snapshot) {
        NetworkPayloads.requireLimit(snapshot.payload(), maximumSnapshotBytes);
        if (!NetworkPayloads.sha256(snapshot.payload()).equalsIgnoreCase(snapshot.payloadHash())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Snapshot Payload Hash Does Not Match"));
        }
        return write("Commit Player Snapshot", state -> {
            PlayerTransfer transfer = requireTransfer(state, transferId);
            requireTransferFence(state, transfer);
            if (atOrAfter(transfer.status(), NetworkTransferStatus.SNAPSHOT_COMMITTED) && transfer.snapshotId().equals(snapshot.snapshotId())) {
                PlayerStateSnapshot stored = requireSnapshot(state, snapshot.snapshotId());
                if (!sameSnapshot(stored, snapshot)) {
                    throw new NetworkStoreException("Snapshot ID Is Already Used By Different Data");
                }
                return stored;
            }
            requireTransferStatus(transfer, NetworkTransferStatus.SOURCE_LEASED);
            if (!transfer.networkId().equals(snapshot.networkId()) || !transfer.playerId().equals(snapshot.playerId()) || transfer.fenceEpoch() != snapshot.fenceEpoch() || !transfer.sourceNodeId().equals(snapshot.originNodeId())) {
                throw new NetworkStoreException("Snapshot Does Not Match The Active Transfer Lease");
            }
            insertSnapshot(state, snapshot);
            updateTransfer(state, transfer, NetworkTransferStatus.SNAPSHOT_COMMITTED, snapshot.snapshotId(), "", snapshot.createdAt());
            audit(state, snapshot.networkId(), snapshot.originNodeId(), "snapshot.committed", snapshot.snapshotId(), snapshot.payloadHash(), snapshot.createdAt());
            return snapshot;
        });
    }

    @Override
    public CompletableFuture<PlayerTransfer> markTargetReady(String transferId, long now) {
        return transition(transferId, NetworkTransferStatus.SNAPSHOT_COMMITTED, NetworkTransferStatus.TARGET_READY, now);
    }

    @Override
    public CompletableFuture<PlayerTransfer> markConnected(String transferId, long now) {
        return transition(transferId, NetworkTransferStatus.TARGET_READY, NetworkTransferStatus.CONNECTED, now);
    }

    @Override
    public CompletableFuture<PlayerTransfer> acknowledgeApplied(String transferId, String snapshotId, long now) {
        return write("Acknowledge Player State", state -> {
            PlayerTransfer transfer = requireTransfer(state, transferId);
            requireTransferFence(state, transfer);
            if (atOrAfter(transfer.status(), NetworkTransferStatus.APPLIED) && transfer.snapshotId().equals(snapshotId)) {
                return transfer;
            }
            requireTransferStatus(transfer, NetworkTransferStatus.CONNECTED);
            if (!transfer.snapshotId().equals(required(snapshotId, "Snapshot ID"))) {
                throw new NetworkStoreException("Applied Snapshot Does Not Match The Committed Transfer Snapshot");
            }
            return updateTransfer(state, transfer, NetworkTransferStatus.APPLIED, transfer.snapshotId(), "", now);
        });
    }

    @Override
    public CompletableFuture<PlayerTransfer> commitTransfer(String transferId, long now) {
        return write("Commit Player Transfer", state -> {
            PlayerTransfer transfer = requireTransfer(state, transferId);
            if (transfer.status() == NetworkTransferStatus.COMMITTED) {
                return transfer;
            }
            requireTransferFence(state, transfer);
            requireTransferStatus(transfer, NetworkTransferStatus.APPLIED);
            state.leases.put(playerKey(transfer.networkId(), transfer.playerId()), new PlayerLease(transfer.networkId(), transfer.playerId(), transfer.targetNodeId(), "", transfer.fenceEpoch(), 0, now));
            PlayerTransfer committed = updateTransfer(state, transfer, NetworkTransferStatus.COMMITTED, transfer.snapshotId(), "", now);
            audit(state, transfer.networkId(), transfer.targetNodeId(), "transfer.committed", transfer.transferId(), transfer.snapshotId(), now);
            return committed;
        });
    }

    @Override
    public CompletableFuture<PlayerTransfer> abortTransfer(String transferId, String failure, long now) {
        return write("Abort Player Transfer", state -> {
            PlayerTransfer transfer = requireTransfer(state, transferId);
            if (TERMINAL_TRANSFERS.contains(transfer.status())) {
                return transfer;
            }
            clearPendingOwner(state, transfer, now, true);
            PlayerTransfer aborted = updateTransfer(state, transfer, NetworkTransferStatus.ABORTED, transfer.snapshotId(), normalized(failure), now);
            audit(state, transfer.networkId(), transfer.sourceNodeId(), "transfer.aborted", transfer.transferId(), aborted.failure(), now);
            return aborted;
        });
    }

    @Override
    public CompletableFuture<Optional<PlayerTransfer>> getTransfer(String transferId) {
        return read("Read Player Transfer", state -> Optional.ofNullable(state.transfers.get(required(transferId, "Transfer ID"))));
    }

    @Override
    public CompletableFuture<Optional<PlayerTransfer>> getActiveTransfer(String networkId, UUID playerId, long now) {
        return read("Read Active Player Transfer", state -> activeTransfer(state, required(networkId, "Network ID"), requirePlayer(playerId), now));
    }

    @Override
    public CompletableFuture<List<PlayerTransfer>> recoverableTransfers(String networkId, long now) {
        return read("Recover Player Transfers", state -> {
            String network = required(networkId, "Network ID");
            return state.transfers.values().stream().filter(value -> value.networkId().equals(network) && !TERMINAL_TRANSFERS.contains(value.status()))
                .sorted(Comparator.comparingLong(PlayerTransfer::deadline).thenComparingLong(PlayerTransfer::createdAt)).toList();
        });
    }

    @Override
    public CompletableFuture<Integer> expireTransfers(String networkId, long now) {
        return expirePendingTransfers(networkId, now).thenApply(List::size);
    }

    public CompletableFuture<List<PlayerTransfer>> expirePendingTransfers(String networkId, long now) {
        return submit("Expire Player Transfers", () -> {
            requireOpen();
            String network = required(networkId, "Network ID");
            List<PlayerTransfer> expired = resident.transfers.values().stream().filter(value -> value.networkId().equals(network) && value.deadline() > 0 && value.deadline() <= now && !TERMINAL_TRANSFERS.contains(value.status())).toList();
            if (expired.isEmpty()) return List.of();
            return mutate(state -> expired.stream().map(transfer -> {
                clearPendingOwner(state, transfer, now, false);
                PlayerTransfer timedOut = updateTransfer(state, transfer, NetworkTransferStatus.TIMED_OUT, transfer.snapshotId(), "Transfer Deadline Expired", now);
                audit(state, transfer.networkId(), transfer.sourceNodeId(), "transfer.timed_out", transfer.transferId(), transfer.targetNodeId(), now);
                return timedOut;
            }).toList());
        });
    }

    @Override
    public CompletableFuture<Optional<PlayerLease>> getLease(String networkId, UUID playerId) {
        return read("Read Player Lease", state -> Optional.ofNullable(state.leases.get(playerKey(networkId, playerId))));
    }

    @Override
    public CompletableFuture<List<PlayerLease>> listLeases(String networkId) {
        return read("List Player Leases", state -> {
            String network = required(networkId, "Network ID");
            return state.leases.values().stream().filter(value -> value.networkId().equals(network)).sorted(Comparator.comparing(value -> value.playerId().toString())).toList();
        });
    }

    @Override
    public CompletableFuture<PlayerLease> claimOwnership(String networkId, UUID playerId, String nodeId, long now) {
        return submit("Claim Player Ownership", () -> {
            requireOpen();
            String network = required(networkId, "Network ID");
            String node = required(nodeId, "Node ID");
            String key = playerKey(network, playerId);
            PlayerLease existing = resident.leases.get(key);
            if (existing != null) {
                if (!existing.pendingNodeId().isBlank()) {
                    throw new NetworkStoreException("Player Ownership Has A Pending Transfer");
                }
                return existing;
            }
            return mutate(state -> {
                PlayerLease lease = new PlayerLease(network, playerId, node, "", 1, 0, now);
                state.leases.put(key, lease);
                audit(state, network, node, "ownership.claimed", NetworkPayloads.sha256(playerId.toString().getBytes(StandardCharsets.UTF_8)), "1", now);
                return lease;
            });
        });
    }

    @Override
    public CompletableFuture<PlayerStateSnapshot> saveOwnerSnapshot(PlayerStateSnapshot snapshot) {
        NetworkPayloads.requireLimit(snapshot.payload(), maximumSnapshotBytes);
        if (!NetworkPayloads.sha256(snapshot.payload()).equalsIgnoreCase(snapshot.payloadHash())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Snapshot Payload Hash Does Not Match"));
        }
        return write("Save Owned Player Snapshot", state -> {
            PlayerStateSnapshot duplicate = state.snapshots.get(snapshot.snapshotId());
            if (duplicate != null) {
                if (!sameSnapshot(duplicate, snapshot)) {
                    throw new NetworkStoreException("Snapshot ID Is Already Used By Different Data");
                }
                return duplicate;
            }
            PlayerLease lease = state.leases.get(playerKey(snapshot.networkId(), snapshot.playerId()));
            if (lease == null) {
                throw new NetworkStoreException("Player Ownership Does Not Exist");
            }
            if (!lease.ownerNodeId().equals(snapshot.originNodeId()) || !lease.pendingNodeId().isBlank() || lease.fenceEpoch() != snapshot.fenceEpoch()) {
                throw new NetworkStoreException("Snapshot Writer Does Not Own The Current Fence");
            }
            insertSnapshot(state, snapshot);
            audit(state, snapshot.networkId(), snapshot.originNodeId(), "snapshot.saved", snapshot.snapshotId(), snapshot.payloadHash(), snapshot.createdAt());
            return snapshot;
        });
    }

    @Override
    public CompletableFuture<Optional<PlayerStateSnapshot>> latestSnapshot(String networkId, UUID playerId, String family) {
        return read("Read Latest Player Snapshot", state -> {
            String network = required(networkId, "Network ID");
            requirePlayer(playerId);
            String name = required(family, "State Family");
            return Optional.ofNullable(state.latestFamilies.get(key(network, playerId.toString(), name)));
        });
    }

    @Override
    public CompletableFuture<Optional<PlayerStateSnapshot>> latestSnapshotInRealm(String networkId, UUID playerId, String realmId) {
        return read("Read Latest Realm Snapshot", state -> {
            String network = required(networkId, "Network ID");
            requirePlayer(playerId);
            String realm = required(realmId, "State Realm");
            return Optional.ofNullable(state.latestRealms.getOrDefault(playerKey(network, playerId), Map.of()).get(realm));
        });
    }

    @Override
    public CompletableFuture<PlayerTransfer> beginRestore(String transferId, String networkId, UUID playerId, String targetNodeId, String snapshotId, long deadline, long now) {
        return write("Begin Player Snapshot Restore", state -> {
            String network = required(networkId, "Network ID");
            String target = required(targetNodeId, "Target Node ID");
            requirePlayer(playerId);
            String id = required(transferId, "Transfer ID");
            PlayerTransfer duplicate = state.transfers.get(id);
            if (duplicate != null) {
                if (!duplicate.networkId().equals(network) || !duplicate.playerId().equals(playerId) || !duplicate.targetNodeId().equals(target)) {
                    throw new NetworkStoreException("Transfer ID Is Already Used By A Different Restore");
                }
                return duplicate;
            }
            long admittedAt = Math.max(now, System.currentTimeMillis());
            requireDeadline(deadline, admittedAt);
            if (activeTransfer(state, network, playerId, admittedAt).isPresent()) {
                throw new NetworkStoreException("Player Already Has An Active Transfer");
            }
            String leaseKey = playerKey(network, playerId);
            PlayerLease lease = state.leases.get(leaseKey);
            if (lease == null) {
                throw new NetworkStoreException("Player Ownership Does Not Exist");
            }
            if (lease.ownerNodeId().isBlank() || !lease.pendingNodeId().isBlank()) {
                throw new NetworkStoreException("Player Ownership Cannot Be Restored To This Target");
            }
            PlayerStateSnapshot source = requireSnapshot(state, snapshotId);
            if (!source.networkId().equals(network) || !source.playerId().equals(playerId)) {
                throw new NetworkStoreException("Restore Snapshot Does Not Match This Player");
            }
            long epoch = Math.incrementExact(lease.fenceEpoch());
            PlayerStateSnapshot restored = new PlayerStateSnapshot(UUID.randomUUID().toString(), network, playerId, epoch, source.family(), source.payload(), source.payloadHash(), source.schemaVersion(), source.dataVersion(), source.originNodeId(), now, false);
            insertSnapshot(state, restored);
            state.leases.put(leaseKey, new PlayerLease(network, playerId, lease.ownerNodeId(), target, epoch, deadline, now));
            PlayerTransfer transfer = new PlayerTransfer(id, network, playerId, lease.ownerNodeId(), target, epoch, NetworkTransferStatus.SNAPSHOT_COMMITTED, restored.snapshotId(), "", deadline, now, now);
            state.transfers.put(id, transfer);
            audit(state, network, target, "snapshot.restore.started", id, restored.snapshotId(), now);
            return transfer;
        });
    }

    @Override
    public CompletableFuture<List<PlayerStateSnapshot>> listSnapshots(String networkId, UUID playerId, int offset, int limit) {
        return read("List Player Snapshots", state -> {
            String network = required(networkId, "Network ID");
            requirePlayer(playerId);
            return state.snapshots.values().stream().filter(value -> value.networkId().equals(network) && value.playerId().equals(playerId))
                .sorted(Comparator.comparing(PlayerStateSnapshot::pinned).reversed().thenComparing(Comparator.comparingLong(PlayerStateSnapshot::createdAt).reversed()))
                .skip(Math.clamp(offset, 0, 1_000_000)).limit(Math.clamp(limit, 1, 1000)).toList();
        });
    }

    @Override
    public CompletableFuture<Optional<PlayerStateSnapshot>> getSnapshot(String snapshotId) {
        return read("Read Player Snapshot", state -> Optional.ofNullable(state.snapshots.get(required(snapshotId, "Snapshot ID"))));
    }

    @Override
    public CompletableFuture<Void> pinSnapshot(String snapshotId, boolean pinned) {
        return write("Pin Player Snapshot", state -> {
            PlayerStateSnapshot old = requireSnapshot(state, snapshotId);
            state.snapshots.put(old.snapshotId(), new PlayerStateSnapshot(old.snapshotId(), old.networkId(), old.playerId(), old.fenceEpoch(), old.family(), old.payload(), old.payloadHash(), old.schemaVersion(), old.dataVersion(), old.originNodeId(), old.createdAt(), pinned));
            state.snapshotsIndexed = false;
            return null;
        });
    }

    @Override
    public CompletableFuture<Integer> purgeSnapshots(String networkId, long before, int retainPerPlayerFamily, long now) {
        return submit("Purge Player Snapshots", () -> {
            requireOpen();
            String network = required(networkId, "Network ID");
            int retain = Math.clamp(retainPerPlayerFamily, 1, 1000);
            if (resident.snapshots.size() <= retain) return 0;
            Set<String> active = new HashSet<>();
            resident.transfers.values().stream().filter(value -> value.networkId().equals(network) && !value.snapshotId().isEmpty() && !TERMINAL_TRANSFERS.contains(value.status())).forEach(value -> active.add(value.snapshotId()));
            Map<String, Integer> positions = new HashMap<>();
            List<String> expired = new ArrayList<>();
            resident.snapshots.values().stream().filter(value -> value.networkId().equals(network)).sorted(Comparator.comparingLong(PlayerStateSnapshot::createdAt).reversed()).forEach(snapshot -> {
                int position = positions.merge(key(snapshot.playerId().toString(), snapshot.family()), 1, Integer::sum);
                if (!snapshot.pinned() && snapshot.createdAt() < before && position > retain && !active.contains(snapshot.snapshotId())) {
                    expired.add(snapshot.snapshotId());
                }
            });
            if (expired.isEmpty()) return 0;
            return mutate(state -> {
                expired.forEach(state.snapshots::remove);
                state.snapshotsIndexed = false;
                audit(state, network, "hub", "snapshot.retention", "expired", Integer.toString(expired.size()), now);
                return expired.size();
            });
        });
    }

    @Override
    public CompletableFuture<Path> backup(Path target) {
        return submit("Back Up Network Store", () -> {
            requireOpen();
            Path backup = MigrationPaths.requirePath(target, "Network Backup");
            if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
                throw new NetworkStoreException("Network Backup Already Exists");
            }
            AtomicFiles.writeNew(backup, checkpoint(resident));
            return backup;
        });
    }

    @Override
    public CompletableFuture<Void> appendAudit(String networkId, String actorNodeId, String action, String subject, String detail, long createdAt) {
        return write("Append Network Audit", state -> {
            audit(state, required(networkId, "Network ID"), required(actorNodeId, "Audit Actor"), required(action, "Audit Action"), normalized(subject), normalized(detail), createdAt);
            return null;
        });
    }

    @Override
    public void close() {
        synchronized (submissionMonitor) {
            if (!closing) {
                closing = true;
                executor.execute(() -> {
                    try {
                        try {
                            if (resident != null && commits > 0) persist(resident);
                        } finally {
                            resident = null;
                            releaseLease();
                        }
                        closed.complete(null);
                    } catch (IOException | RuntimeException failure) {
                        closed.completeExceptionally(failure);
                    }
                });
                executor.shutdown();
            }
        }
        if (Thread.currentThread() == worker && !closed.isDone()) {
            throw new NetworkStoreException("Network Store Is Draining. Retry Close From Another Thread");
        }
        try {
            closed.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            throw new NetworkStoreException("Network Store Is Still Draining. Retry Close", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new NetworkStoreException("Network Store Close Wait Interrupted. Retry Close", exception);
        } catch (ExecutionException exception) {
            throw new NetworkStoreException("Close Network Store Failed", exception.getCause());
        }
    }

    private CompletableFuture<PlayerTransfer> transition(String transferId, NetworkTransferStatus expected, NetworkTransferStatus target, long now) {
        return write("Advance Player Transfer", state -> {
            PlayerTransfer transfer = requireTransfer(state, transferId);
            requireTransferFence(state, transfer);
            if (atOrAfter(transfer.status(), target)) {
                return transfer;
            }
            requireTransferStatus(transfer, expected);
            return updateTransfer(state, transfer, target, transfer.snapshotId(), "", now);
        });
    }

    private static PlayerTransfer updateTransfer(State state, PlayerTransfer transfer, NetworkTransferStatus status, String snapshotId, String failure, long now) {
        PlayerTransfer changed = new PlayerTransfer(transfer.transferId(), transfer.networkId(), transfer.playerId(), transfer.sourceNodeId(), transfer.targetNodeId(), transfer.fenceEpoch(), status, snapshotId, failure, transfer.deadline(), transfer.createdAt(), now);
        state.transfers.put(changed.transferId(), changed);
        return changed;
    }

    private static void requireTransferFence(State state, PlayerTransfer transfer) {
        if (TERMINAL_TRANSFERS.contains(transfer.status())) {
            return;
        }
        PlayerLease current = state.leases.get(playerKey(transfer.networkId(), transfer.playerId()));
        if (current == null || current.fenceEpoch() != transfer.fenceEpoch() || !current.ownerNodeId().equals(transfer.sourceNodeId()) || !current.pendingNodeId().equals(transfer.targetNodeId())) {
            throw new NetworkStoreException("Player Transfer Lease Is Stale");
        }
        long now = System.currentTimeMillis();
        if (transfer.deadline() > 0 && transfer.deadline() <= now) {
            clearPendingOwner(state, transfer, now, true);
            PlayerTransfer expired = updateTransfer(state, transfer, NetworkTransferStatus.TIMED_OUT, transfer.snapshotId(), "Transfer Deadline Expired", now);
            audit(state, transfer.networkId(), transfer.sourceNodeId(), "transfer.timed_out", transfer.transferId(), transfer.targetNodeId(), now);
            throw new ExpiredTransfer(expired);
        }
    }

    private static void requireTransferStatus(PlayerTransfer transfer, NetworkTransferStatus expected) {
        if (transfer.status() != expected) {
            throw new NetworkStoreException("Player Transfer Is " + transfer.status().name() + " Instead Of " + expected.name());
        }
    }

    private static boolean atOrAfter(NetworkTransferStatus current, NetworkTransferStatus expected) {
        if (TERMINAL_TRANSFERS.contains(current)) {
            return current == expected || current == NetworkTransferStatus.COMMITTED;
        }
        return current.ordinal() >= expected.ordinal();
    }

    private static PlayerTransfer requireTransfer(State state, String transferId) {
        PlayerTransfer transfer = state.transfers.get(required(transferId, "Transfer ID"));
        if (transfer == null) {
            throw new NetworkStoreException("Player Transfer Does Not Exist");
        }
        return transfer;
    }

    private static Optional<PlayerTransfer> activeTransfer(State state, String network, UUID player, long now) {
        return state.transfers.values().stream().filter(value -> value.networkId().equals(network) && value.playerId().equals(player) && !TERMINAL_TRANSFERS.contains(value.status()) && (value.deadline() == 0 || value.deadline() > now))
            .max(Comparator.comparingLong(PlayerTransfer::createdAt));
    }

    private static void requireDeadline(long deadline, long now) {
        if (deadline <= now) {
            throw new IllegalArgumentException("Transfer Deadline Must Be In The Future");
        }
    }

    private static void clearPendingOwner(State state, PlayerTransfer transfer, long now, boolean required) {
        String key = playerKey(transfer.networkId(), transfer.playerId());
        PlayerLease lease = state.leases.get(key);
        if (lease == null || lease.fenceEpoch() != transfer.fenceEpoch()) {
            if (required) {
                throw new NetworkStoreException("Player Transfer Lease Is Stale");
            }
            return;
        }
        state.leases.put(key, new PlayerLease(lease.networkId(), lease.playerId(), lease.ownerNodeId(), "", lease.fenceEpoch(), 0, now));
    }

    private static PlayerStateSnapshot requireSnapshot(State state, String snapshotId) {
        PlayerStateSnapshot snapshot = state.snapshots.get(required(snapshotId, "Snapshot ID"));
        if (snapshot == null) {
            throw new NetworkStoreException("Player Snapshot Does Not Exist");
        }
        return snapshot;
    }

    private static void insertSnapshot(State state, PlayerStateSnapshot snapshot) {
        state.snapshotsIndexed = false;
        if (state.snapshots.putIfAbsent(snapshot.snapshotId(), snapshot) != null) {
            throw new NetworkStoreException("Snapshot ID Is Already Used By Different Data");
        }
    }

    private static boolean sameSnapshot(PlayerStateSnapshot first, PlayerStateSnapshot second) {
        return first.snapshotId().equals(second.snapshotId()) && first.networkId().equals(second.networkId()) && first.playerId().equals(second.playerId()) && first.fenceEpoch() == second.fenceEpoch() && first.family().equals(second.family()) && Arrays.equals(first.payload(), second.payload()) && first.payloadHash().equals(second.payloadHash()) && first.schemaVersion() == second.schemaVersion() && first.dataVersion() == second.dataVersion() && first.originNodeId().equals(second.originNodeId()) && first.createdAt() == second.createdAt();
    }

    private void validateSnapshot(PlayerStateSnapshot snapshot) {
        NetworkPayloads.requireLimit(snapshot.payload(), maximumSnapshotBytes);
        if (!NetworkPayloads.sha256(snapshot.payload()).equalsIgnoreCase(snapshot.payloadHash())) {
            throw new IllegalArgumentException("Snapshot Payload Hash Does Not Match");
        }
    }

    private static void audit(State state, String networkId, String actorNodeId, String action, String subject, String detail, long createdAt) {
        state.audits.add(new Audit(networkId, auditText(actorNodeId, 128), auditText(action, 128),
            auditText(subject, 256), auditText(detail, 1024), createdAt));
        state.addedAudits++;
        if (state.audits.size() > MAXIMUM_AUDITS) {
            state.audits.subList(0, state.audits.size() - MAXIMUM_AUDITS).clear();
        }
    }

    private static String auditText(String value, int maximum) {
        String text = normalized(value);
        if (text.length() <= maximum) return text;
        int end = Character.isHighSurrogate(text.charAt(maximum - 1)) ? maximum - 1 : maximum;
        return text.substring(0, end);
    }

    private void requireOpen() {
        if (resident == null || lease == null || !lease.isValid()) {
            throw new NetworkStoreException("Network Store Is Not Open");
        }
    }

    private <T> CompletableFuture<T> read(String action, Function<State, T> operation) {
        return submit(action, () -> {
            requireOpen();
            return operation.apply(resident);
        });
    }

    private <T> CompletableFuture<T> write(String action, Function<State, T> operation) {
        return submit(action, () -> mutate(operation));
    }

    private <T> T mutate(Function<State, T> operation) throws Exception {
        requireOpen();
        State candidate = new State(resident, false);
        T result;
        try {
            result = operation.apply(candidate);
        } catch (ExpiredTransfer exception) {
            commit(candidate);
            throw exception;
        }
        commit(candidate);
        return result;
    }

    private void commit(State candidate) throws IOException {
        candidate.sequence = Math.incrementExact(resident.sequence);
        requireBounds(candidate);
        State frozen = candidate.freeze();
        if (checkpointBytes >= MINIMUM_CHECKPOINT_BYTES && commits < MAXIMUM_COMMITS) {
            Commit commit = Commit.encode(candidate.changes(resident, previousDigest));
            int remaining = Math.min(MAXIMUM_LOG_BYTES, MAXIMUM_STORE_BYTES - checkpointBytes) - logBytes;
            if (commit.bytes().length <= remaining) {
                append(commit.bytes());
                previousDigest = commit.digest();
                logBytes += commit.bytes().length;
                commits++;
                resident = frozen;
                return;
            }
        }
        persist(frozen);
    }

    private void append(byte[] bytes) throws IOException {
        verifyFile();
        int position = checkpointBytes + logBytes;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() != position) throw new IOException("Network Store Changed While Open");
            channel.position(position);
            try {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    if (channel.write(buffer) <= 0) throw new IOException("Network Store Append Made No Progress");
                }
                channel.force(true);
            } catch (IOException | RuntimeException failure) {
                try {
                    channel.truncate(position);
                    channel.force(true);
                    stamp = attributes();
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                    resident = null;
                }
                throw failure;
            }
        }
        stamp = attributes();
    }

    private BasicFileAttributes attributes() throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private void verifyFile() throws IOException {
        BasicFileAttributes current = attributes();
        if (!current.isRegularFile() || !Objects.equals(stamp.fileKey(), current.fileKey()) || stamp.size() != current.size()
            || !stamp.lastModifiedTime().equals(current.lastModifiedTime())) {
            throw new IOException("Network Store Changed While Open");
        }
    }

    private static String digest(byte[] bytes, int length) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update(bytes, 0, length);
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private record Commit(String digest, byte[] bytes) {
        private static Commit encode(JsonObject change) {
            String body = change.toString();
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            String hash = FileNetworkHubStore.digest(data, data.length);
            byte[] tail = ("\"" + hash + "\"," + body + "]\n").getBytes(StandardCharsets.UTF_8);
            byte[] header = ("[" + tail.length + ",").getBytes(StandardCharsets.US_ASCII);
            return new Commit(hash, ByteBuffer.allocate(1 + header.length + tail.length).put(RECORD_SEPARATOR).put(header).put(tail).array());
        }
    }

    private static byte[] checkpoint(State candidate) throws IOException {
        byte[] bytes = JSON.toJson(candidate).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAXIMUM_STORE_BYTES) {
            throw new IOException("Network Store Exceeds " + MAXIMUM_STORE_BYTES + " Bytes. Purge Expired Events, Variables And Unpinned Player Snapshots");
        }
        return bytes;
    }

    private void persist(State candidate) throws IOException {
        byte[] bytes = checkpoint(candidate);
        if (resident != null && previousDigest != null) verifyFile();
        AtomicFiles.write(file, bytes);
        install(candidate, bytes);
    }

    private void install(State candidate, byte[] bytes) throws IOException {
        stamp = bytes.length < MINIMUM_CHECKPOINT_BYTES ? null : attributes();
        checkpointBytes = bytes.length;
        logBytes = 0;
        commits = 0;
        previousDigest = checkpointBytes < MINIMUM_CHECKPOINT_BYTES ? null : digest(bytes, bytes.length);
        resident = candidate;
    }

    private <T> CompletableFuture<T> submit(String action, Operation<T> operation) {
        CompletableFuture<T> future = new CompletableFuture<>();
        synchronized (submissionMonitor) {
            if (closing) {
                return CompletableFuture.failedFuture(new NetworkStoreException("Network Store Is Closing"));
            }
            if (executor.getQueue().size() >= queueCapacity) {
                return CompletableFuture.failedFuture(new NetworkStoreException(action + " Queue Is Full"));
            }
            try {
                executor.execute(() -> {
                    try {
                        future.complete(operation.run());
                    } catch (CompletionException exception) {
                        future.completeExceptionally(exception.getCause() == null ? exception : exception.getCause());
                    } catch (Exception exception) {
                        future.completeExceptionally(exception instanceof NetworkStoreException || exception instanceof IllegalArgumentException ? exception : new NetworkStoreException(action + " Failed", exception));
                    }
                });
            } catch (RuntimeException exception) {
                future.completeExceptionally(new NetworkStoreException(action + " Queue Is Full", exception));
            }
        }
        return future;
    }

    private void validate(State state) throws IOException {
        if (state == null || !FORMAT.equals(state.format) || state.version != FORMAT_VERSION || state.sequence < 0) {
            throw new IOException("Network Store Format Or Version Is Not Supported");
        }
        requireBounds(state);
        validateKeys(state.nodes, value -> key(value.networkId(), value.nodeId()));
        validateKeys(state.metrics, value -> key(value.networkId(), value.nodeId()));
        validateKeys(state.variables, value -> variableKey(value.networkId(), value.scope(), value.scopeId(), value.key()));
        validateKeys(state.events, NetworkEvent::eventId);
        validateKeys(state.resources, value -> resourceKey(value.networkId(), value.type(), value.resourceId()));
        validateKeys(state.transfers, PlayerTransfer::transferId);
        validateKeys(state.leases, value -> playerKey(value.networkId(), value.playerId()));
        validateKeys(state.snapshots, PlayerStateSnapshot::snapshotId);
        validateKeys(state.acknowledgements, value -> key(value.eventId(), value.consumerId()));
        for (Enrollment value : state.enrollments.values()) {
            copyHash(value.hash(), "Enrollment Token Hash");
        }
        for (Credential value : state.credentials.values()) {
            copyHash(value.hash(), "Node Credential Hash");
        }
        for (NetworkVariable value : state.variables.values()) {
            NetworkPayloads.requireLimit(value.value(), maximumVariableBytes);
            if (value.revision() < 1) {
                throw new IOException("Network Variable Revision Must Be Positive");
            }
        }
        for (NetworkEvent value : state.events.values()) {
            NetworkPayloads.requireLimit(value.payload(), maximumEventBytes);
        }
        for (NetworkResource value : state.resources.values()) {
            NetworkPayloads.requireLimit(value.payload(), NetworkResourceCodec.MAXIMUM_RESOURCE_BYTES);
        }
        for (PlayerStateSnapshot value : state.snapshots.values()) {
            validateSnapshot(value);
        }
        for (Acknowledgement value : state.acknowledgements.values()) {
            required(value.eventId(), "Event ID");
            required(value.consumerId(), "Consumer ID");
            if (!state.events.containsKey(value.eventId())) {
                throw new IOException("Network Event Acknowledgement Has No Event");
            }
        }
        for (PlayerTransfer value : state.transfers.values()) {
            if (!TERMINAL_TRANSFERS.contains(value.status())) {
                PlayerLease lease = state.leases.get(playerKey(value.networkId(), value.playerId()));
                if (lease == null || lease.fenceEpoch() < value.fenceEpoch()) {
                    throw new IOException("Network Transfer Has No Matching Ownership Fence");
                }
                if (atOrAfter(value.status(), NetworkTransferStatus.SNAPSHOT_COMMITTED)) {
                    PlayerStateSnapshot snapshot = requireSnapshot(state, value.snapshotId());
                    if (!snapshot.networkId().equals(value.networkId()) || !snapshot.playerId().equals(value.playerId()) || snapshot.fenceEpoch() != value.fenceEpoch()) {
                        throw new IOException("Network Transfer Snapshot Does Not Match Its Fence");
                    }
                }
            }
        }
        for (Audit value : state.audits) {
            required(value.networkId(), "Audit Network");
            Objects.requireNonNull(value.actorNodeId(), "Audit Actor");
            required(value.action(), "Audit Action");
            Objects.requireNonNull(value.subject(), "Audit Subject");
            Objects.requireNonNull(value.detail(), "Audit Detail");
        }
    }

    private static void requireBounds(State state) throws IOException {
        long records = state.metrics.size();
        for (Map<?, ?> map : state.tables().values()) {
            records += map.size();
            if (records > MAXIMUM_RECORDS) {
                throw new IOException("Network Store Record Limit Exceeded");
            }
        }
    }

    private static <T> void validateKeys(Map<String, T> values, Function<T, String> identity) throws IOException {
        for (var entry : values.entrySet()) {
            if (!entry.getKey().equals(identity.apply(entry.getValue()))) {
                throw new IOException("Network Store Record Key Does Not Match Its Identity");
            }
        }
    }

    private static IOException legacyDatabase(Path path) {
        return new IOException("Legacy Network Database Exists At " + path + ". Export its network nodes, credentials, variables, events, resources, leases, transfers, player snapshots and audit records offline into the version 1 network JSON format, then move the database and its sidecars out of the network store path before retrying. SQLite is no longer loaded.");
    }

    private static byte[] copyHash(byte[] hash, String label) {
        if (hash == null || hash.length != 32) {
            throw new IllegalArgumentException(label + " Must Be SHA-256");
        }
        return hash.clone();
    }

    private static String key(String... values) {
        StringBuilder key = new StringBuilder();
        for (String value : values) {
            key.append(value.length()).append(':').append(value);
        }
        return key.toString();
    }

    private static String nodeKey(String networkId, String nodeId) {
        return key(required(networkId, "Network ID"), required(nodeId, "Node ID"));
    }

    private static String playerKey(String networkId, UUID playerId) {
        return key(required(networkId, "Network ID"), requirePlayer(playerId).toString());
    }

    private static String variableKey(String networkId, NetworkVariableScope scope, String scopeId, String name) {
        return key(required(networkId, "Network ID"), (scope == null ? NetworkVariableScope.NETWORK : scope).name(), normalized(scopeId), required(name, "Variable Key"));
    }

    private static String resourceKey(String networkId, String type, String resourceId) {
        return key(required(networkId, "Network ID"), required(type, "Resource Type").toLowerCase(Locale.ROOT), required(resourceId, "Resource ID"));
    }

    private static UUID requirePlayer(UUID playerId) {
        if (playerId == null) {
            throw new IllegalArgumentException("Player ID Is Required");
        }
        return playerId;
    }

    private static String required(String value, String label) {
        return NetworkValues.required(value, label);
    }

    private static String normalized(String value) {
        return NetworkValues.normalized(value);
    }

    private record Enrollment(byte[] hash, long expiresAt, long consumedAt, long createdAt) {
        private Enrollment {
            hash = copyHash(hash, "Enrollment Token Hash");
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }
    }

    private record Credential(byte[] hash, long issuedAt, long revokedAt) {
        private Credential {
            hash = copyHash(hash, "Node Credential Hash");
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }
    }

    private record Acknowledgement(String eventId, String consumerId, long acknowledgedAt) {
    }

    private record Audit(String networkId, String actorNodeId, String action, String subject, String detail, long createdAt) {
    }

    private static final class State {
        private String format = FORMAT;
        private int version = FORMAT_VERSION;
        private long sequence;
        private Map<String, NetworkNode> nodes = new LinkedHashMap<>();
        private Map<String, Enrollment> enrollments = new LinkedHashMap<>();
        private Map<String, Credential> credentials = new LinkedHashMap<>();
        private Map<String, NetworkNodeMetrics> metrics = Map.of();
        private Map<String, NetworkVariable> variables = new LinkedHashMap<>();
        private Map<String, NetworkEvent> events = new LinkedHashMap<>();
        private Map<String, Acknowledgement> acknowledgements = new LinkedHashMap<>();
        private Map<String, NetworkResource> resources = new LinkedHashMap<>();
        private Map<String, PlayerTransfer> transfers = new LinkedHashMap<>();
        private Map<String, PlayerLease> leases = new LinkedHashMap<>();
        private Map<String, PlayerStateSnapshot> snapshots = new LinkedHashMap<>();
        private List<Audit> audits = new ArrayList<>();
        private transient int addedAudits;
        private transient Map<String, List<NetworkResourceMetadata>> resourceMetadata;
        private transient Map<String, PlayerStateSnapshot> latestFamilies = Map.of();
        private transient Map<String, Map<String, PlayerStateSnapshot>> latestRealms = Map.of();
        private transient boolean snapshotsIndexed;

        private State() {
        }

        private State(State source, boolean frozen) {
            sequence = source.sequence;
            nodes = copy(source.nodes, frozen);
            enrollments = copy(source.enrollments, frozen);
            credentials = copy(source.credentials, frozen);
            variables = copy(source.variables, frozen);
            events = copy(source.events, frozen);
            acknowledgements = copy(source.acknowledgements, frozen);
            resources = copy(source.resources, frozen);
            resourceMetadata = source.resourceMetadata;
            transfers = copy(source.transfers, frozen);
            leases = copy(source.leases, frozen);
            snapshots = copy(source.snapshots, frozen);
            List<Audit> retained = source.audits.subList(Math.max(0, source.audits.size() - MAXIMUM_AUDITS), source.audits.size());
            audits = frozen ? List.copyOf(retained) : new ArrayList<>(retained);
            latestFamilies = source.latestFamilies;
            latestRealms = source.latestRealms;
            snapshotsIndexed = source.snapshotsIndexed;
        }

        private State freeze() {
            indexSnapshots();
            return new State(this, true);
        }

        private Map<String, Map<String, ?>> tables() {
            return Map.of("nodes", nodes, "enrollments", enrollments, "credentials", credentials, "variables", variables,
                "events", events, "acknowledgements", acknowledgements, "resources", resources, "transfers", transfers,
                "leases", leases, "snapshots", snapshots);
        }

        private JsonObject changes(State previous, String digest) {
            JsonObject changes = new JsonObject();
            var before = previous.tables();
            tables().forEach((name, current) -> {
                Map<String, ?> old = before.get(name);
                JsonObject rows = new JsonObject();
                current.forEach((key, value) -> {
                    if (old.get(key) != value) rows.add(key, JSON.toJsonTree(value));
                });
                old.keySet().forEach(key -> {
                    if (!current.containsKey(key)) rows.add(key, JsonNull.INSTANCE);
                });
                if (!rows.entrySet().isEmpty()) changes.add(name, rows);
            });
            JsonObject change = new JsonObject();
            change.addProperty("previous", digest);
            change.addProperty("sequence", sequence);
            change.add("changes", changes);
            change.add("audits", JSON.toJsonTree(audits.subList(Math.max(0, audits.size() - addedAudits), audits.size())));
            return change;
        }

        private List<NetworkResourceMetadata> resourceMetadata(String network) {
            if (resourceMetadata == null) {
                resourceMetadata = resources.values().stream().sorted(Comparator.comparing(NetworkResource::type).thenComparing(NetworkResource::resourceId))
                    .collect(Collectors.groupingBy(NetworkResource::networkId, Collectors.mapping(NetworkResource::metadata, Collectors.toUnmodifiableList())));
            }
            return resourceMetadata.getOrDefault(network, List.of());
        }

        private void indexSnapshots() {
            if (snapshotsIndexed) return;
            Map<String, PlayerStateSnapshot> families = new LinkedHashMap<>();
            Map<String, Map<String, PlayerStateSnapshot>> realms = new LinkedHashMap<>();
            for (PlayerStateSnapshot snapshot : snapshots.values()) {
                families.merge(key(snapshot.networkId(), snapshot.playerId().toString(), snapshot.family()), snapshot, State::latest);
                Map<String, PlayerStateSnapshot> playerRealms = realms.computeIfAbsent(playerKey(snapshot.networkId(), snapshot.playerId()),
                    ignored -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER));
                String family = snapshot.family();
                for (int separator = family.indexOf('/'); separator >= 0; separator = family.indexOf('/', separator + 1)) {
                    playerRealms.merge(family.substring(0, separator), snapshot, State::latest);
                }
            }
            latestFamilies = Map.copyOf(families);
            Map<String, Map<String, PlayerStateSnapshot>> frozenRealms = new LinkedHashMap<>();
            realms.forEach((player, values) -> frozenRealms.put(player, Collections.unmodifiableMap(values)));
            latestRealms = Map.copyOf(frozenRealms);
            snapshotsIndexed = true;
        }

        private static PlayerStateSnapshot latest(PlayerStateSnapshot first, PlayerStateSnapshot second) {
            int comparison = Long.compare(first.fenceEpoch(), second.fenceEpoch());
            if (comparison == 0) comparison = Long.compare(first.createdAt(), second.createdAt());
            return comparison < 0 ? second : first;
        }

        private static <T> Map<String, T> copy(Map<String, T> source, boolean frozen) {
            return frozen ? Collections.unmodifiableMap(new LinkedHashMap<>(source)) : new LinkedHashMap<>(source);
        }
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run() throws Exception;
    }

    public static final class ExpiredTransfer extends NetworkStoreException {
        private final PlayerTransfer transfer;

        private ExpiredTransfer(PlayerTransfer transfer) {
            super("Player Transfer Deadline Expired");
            this.transfer = transfer;
        }

        public PlayerTransfer transfer() {
            return transfer;
        }
    }
}
