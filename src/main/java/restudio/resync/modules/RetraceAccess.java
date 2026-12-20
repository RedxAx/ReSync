package restudio.resync.modules;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import restudio.resync.core.ConnectionState;
import restudio.resync.core.Session;
import restudio.resync.protocol.Retrace.Action;

import java.util.UUID;

final class RetraceAccess {
    private final ModuleContext context;

    RetraceAccess(ModuleContext context) {
        this.context = context;
    }

    boolean allows(Session session, String permission) {
        if (session == null || session.getIdentity() == null || !Bukkit.isPrimaryThread()) return false;
        var connection = session.getConnection();
        if (connection.getState() != ConnectionState.AUTHENTICATED || !connection.isOpen()
            || !connection.hasProtocolResourceAccess() || context.getSessionManager().getSession(connection) != session) return false;
        if (connection.getWebSocket() != null) return true;
        var identity = session.getCollaborationIdentity();
        if (!"minecraft".equals(identity.source())) return false;
        UUID id;
        try {
            id = UUID.fromString(identity.subjectId());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        if (context.getSessionManager().getSessionByPlayer(id) != session) return false;
        Player player = Bukkit.getPlayer(id);
        return player != null && player.isOnline() && (player.isOp() || player.hasPermission("resync.api.access"))
            && player.hasPermission("resync.retrace." + permission);
    }

    boolean allows(Session session, Action action) {
        return switch (action) {
            case DISCOVER, CAPABILITIES -> allows(session, "inspect") || allows(session, "manage") || allows(session, "replay");
            case INSPECT, COMPARE, SECTION, SURFACE, SURFACES, SURFACE_PATCH, SURFACE_SEEK, SECTIONS, SLICES, RESOLVE, ACTIVITY, HEATMAP, HEATMAP_FINE, PLAYER_ACTIVITY, PLAYER_HEATMAP, TIMELINE, PLAYER_TIMELINE, TICKS, PLAYER_TICKS -> allows(session, "inspect");
            case TRANSFERS -> allows(session, "inspect") && allows(session, "containers");
            case PREVIEW, EXECUTE, UNDO, REDO, RECEIPT, REPAIR_TIMELINE, REPAIR_SELECTION, REPAIR_JOBS, REPAIR_JOB, REPAIR_APPLY, REPAIR_UNDO, REPAIR_REDO, REPAIR_PAUSE, REPAIR_RESUME, REPAIR_CANCEL -> allows(session, "repair") && allows(session, "inspect");
            case REPAIR_FORCE_APPLY -> allows(session, "force") && allows(session, Action.REPAIR_APPLY);
            case EXPORT -> allows(session, "export") && allows(session, "replay") && allows(session, "containers");
            case RESTORE -> allows(session, "manage") && allows(session, "export") && allows(session, "replay") && allows(session, "containers");
            case POLICY, MARK, PIN -> allows(session, "manage") && allows(session, "replay") && allows(session, "containers");
            case GET_POLICY -> allows(session, "manage");
        };
    }

    boolean recording(Session session, String action) {
        if ("capture_settings".equals(action)) return allows(session, Action.GET_POLICY);
        if ("save_capture_settings".equals(action)) return allows(session, Action.POLICY);
        if (action == null || !allows(session, "replay")) return false;
        return switch (action) {
            case "delete", "start", "stop" -> allows(session, "manage") && allows(session, "containers");
            case "page", "open", "find" -> allows(session, "containers");
            case "list", "server_list", "status" -> true;
            default -> false;
        };
    }

    boolean liveContainers(Session session) {
        return allows(session, "inspect") && allows(session, "live-containers");
    }
}
