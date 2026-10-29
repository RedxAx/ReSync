package restudio.resync.flow.workspace;

import java.util.List;

public final class WorkspaceSnapshotProtocol {
    public static final String CAPABILITY = "live_workspace_snapshots_v1";
    public static final int VERSION = 1;
    public static final int MAX_CHUNK_BYTES = 24576;
    public static final int MAX_FRAME_BYTES = 16384;
    public static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;
    public static final long MAX_RETAINED_BYTES = 128L * 1024 * 1024;
    public static final int MAX_REFERENCES = 64;
    public static final int MAX_CHUNKS = 32768;

    private WorkspaceSnapshotProtocol() {}

    public record Request(String op, String requestId, String generation, String ownerSessionId, String targetType,
                          String targetId, String viewId, String id, int index, int total, long bytes, String data) {}

    public record Author(String subjectId, String displayName, String avatar, String source) {}

    public record Reference(String ownerSessionId, Author author, String targetType, String targetId, String viewId,
                            String id, int total, long bytes) {}

    public record Response(int version, String op, String requestId, String generation, boolean ok, String error,
                           List<Reference> references, Reference reference, int index, String data) {
        public Response {
            references = references == null ? List.of() : List.copyOf(references);
        }
    }
}
