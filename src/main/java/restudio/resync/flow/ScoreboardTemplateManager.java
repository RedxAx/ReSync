package restudio.resync.flow;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.protocol.score.BlankScoreFormat;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDisplayScoreboard;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResetScore;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateScore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import restudio.flow.data.ScoreboardDefinition;
import restudio.resync.core.Session;
import restudio.resync.flow.event.ScoreboardTickEvent;
import restudio.resync.flow.util.ReSyncPlaceholderUtil;
import restudio.resync.flow.util.TextFormatter;
import restudio.resync.player.PlayerSessionLinkService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class ScoreboardTemplateManager {
    private static final String[] LINE_ENTRIES = {"§0", "§1", "§2", "§3", "§4", "§5", "§6", "§7", "§8", "§9", "§a", "§b", "§c", "§d", "§e"};
    private static final Pattern ANIMATION_PATTERN = Pattern.compile("%resync_animation[:_][^%]+%", Pattern.CASE_INSENSITIVE);
    private static final Map<UUID, ActiveScoreboardState> ACTIVE_SCOREBOARDS = new ConcurrentHashMap<>();
    private static final Map<UUID, PacketScoreboardState> PACKET_SCOREBOARDS = new ConcurrentHashMap<>();
    private static final Set<UUID> TICKING_SCOREBOARDS = ConcurrentHashMap.newKeySet();
    private static volatile EditTargetStateSender editTargetStateSender;
    private static volatile PlayerSessionLinkService sessionLinkService;
    private static volatile ScoreboardRuntimeCapability runtimeCapability = ScoreboardRuntimeCapability.unavailable();
    private static final Map<String, ResidentScoreboard> RESIDENT_SCOREBOARDS = new ConcurrentHashMap<>();
    private static long residentSequence = Long.MIN_VALUE;
    private static String residentDefaultId;
    private static boolean residentDefaultUsePapi;
    private static boolean residentAnimated;

    private ScoreboardTemplateManager() {
    }

    public static void configureEditStateBridge(EditTargetStateSender sender, PlayerSessionLinkService linkService) {
        editTargetStateSender = sender;
        sessionLinkService = linkService;
    }

    public static void clearEditStateBridge() {
        editTargetStateSender = null;
        sessionLinkService = null;
    }

    public static void configureRuntimeCapability(ScoreboardRuntimeCapability capability) {
        runtimeCapability = capability != null ? capability : ScoreboardRuntimeCapability.unavailable();
        clearResident();
    }

    public static void clearRuntimeCapability() {
        runtimeCapability = ScoreboardRuntimeCapability.unavailable();
        clearResident();
    }

    public static String getDefaultScoreboardId() {
        FlowStorage storage = getFlowStorage();
        return storage != null ? storage.getDefaultScoreboardId() : null;
    }

    public static boolean isDefaultScoreboardUsePapi() {
        FlowStorage storage = getFlowStorage();
        return storage != null && storage.isDefaultScoreboardUsePapi();
    }

    public static boolean clearDefaultScoreboard() {
        FlowStorage storage = getFlowStorage();
        if (storage == null) {
            return false;
        }
        storage.clearDefaultScoreboard();
        return true;
    }

    public static boolean setDefaultScoreboard(String id, boolean usePapi) {
        FlowStorage storage = getFlowStorage();
        if (storage == null || id == null || id.isBlank()) {
            return false;
        }
        ScoreboardDefinition definition = getRuntimeScoreboard(id);
        if (definition == null) {
            return false;
        }
        storage.setDefaultScoreboard(id, usePapi);
        applyTemplateToAll(definition, usePapi);
        return true;
    }

    public static void hideActive(Player player) {
        if (player == null) {
            return;
        }
        removePacketScoreboard(player);
        ACTIVE_SCOREBOARDS.remove(player.getUniqueId());
        publishState(player, null);
    }

    public static boolean showTemplate(Player player, String scoreboardId, boolean usePapi) {
        if (scoreboardId == null || scoreboardId.isBlank()) {
            return false;
        }
        return showTemplate(player, getRuntimeScoreboard(scoreboardId), usePapi);
    }

    public static boolean showTemplate(Player player, ScoreboardDefinition definition, boolean usePapi) {
        if (player == null || definition == null || !definition.isEnabled()) {
            return false;
        }
        return activateTemplate(player, definition, usePapi);
    }

    public static void refreshActiveTemplates(FlowStorage storage) {
        refreshActiveTemplates(storage, true);
    }

    public static void refreshActiveTemplates(FlowStorage storage, boolean tickFlows) {
        if (storage == null) {
            return;
        }
        refreshResident(storage);
        String defaultId = residentDefaultId;
        ScoreboardDefinition defaultDefinition = defaultId == null || defaultId.isBlank() ? null : residentScoreboard(defaultId);
        int interval = Math.max(1, storage.getTabRefreshIntervalTicks());
        for (Player player : Bukkit.getOnlinePlayers()) {
            ActiveScoreboardState state = ACTIVE_SCOREBOARDS.get(player.getUniqueId());
            if (state != null) {
                ScoreboardDefinition definition = residentScoreboard(state.scoreboardId());
                if (definition != null && definition.isEnabled()) {
                    refreshTemplate(player, definition, state, tickFlows, interval);
                } else {
                    hideActive(player);
                }
            } else if (defaultDefinition != null && defaultDefinition.isEnabled()) {
                activateTemplate(player, defaultDefinition, residentDefaultUsePapi);
            }
        }
    }

    public static void refreshActiveTemplates(FlowStorage storage, String scoreboardId) {
        clearResident();
        if (storage == null || scoreboardId == null || scoreboardId.isBlank()) {
            return;
        }
        ScoreboardDefinition definition = getRuntimeScoreboard(scoreboardId);
        if (definition == null) {
            return;
        }
        if (!definition.isEnabled()) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                ActiveScoreboardState state = ACTIVE_SCOREBOARDS.get(player.getUniqueId());
                if (state != null && scoreboardId.equalsIgnoreCase(state.scoreboardId())) hideActive(player);
            }
            return;
        }
        String defaultId = storage.getDefaultScoreboardId();
        int interval = Math.max(1, storage.getTabRefreshIntervalTicks());
        for (Player player : Bukkit.getOnlinePlayers()) {
            ActiveScoreboardState state = ACTIVE_SCOREBOARDS.get(player.getUniqueId());
            if (state != null && scoreboardId.equalsIgnoreCase(state.scoreboardId())) {
                ActiveScoreboardState refreshed = new ActiveScoreboardState(state.scoreboardId(), state.usePapi());
                if (ACTIVE_SCOREBOARDS.replace(player.getUniqueId(), state, refreshed)) {
                    refreshTemplate(player, definition, refreshed, true, interval);
                }
            } else if (state == null && scoreboardId.equalsIgnoreCase(defaultId)) {
                activateTemplate(player, definition, storage.isDefaultScoreboardUsePapi());
            }
        }
    }

    public static void clearActiveTemplateReferences(String scoreboardId, boolean clearPlayers) {
        if (scoreboardId == null || scoreboardId.isBlank()) {
            return;
        }
        List<Player> affected = new ArrayList<>();
        for (Map.Entry<UUID, ActiveScoreboardState> entry : ACTIVE_SCOREBOARDS.entrySet()) {
            ActiveScoreboardState state = entry.getValue();
            if (state != null && scoreboardId.equalsIgnoreCase(state.scoreboardId())) {
                Player player = Bukkit.getPlayer(entry.getKey());
                if (player != null) {
                    affected.add(player);
                }
                ACTIVE_SCOREBOARDS.remove(entry.getKey());
            }
        }
        if (clearPlayers) {
            for (Player player : affected) {
                hideActive(player);
            }
        } else {
            for (Player player : affected) {
                publishState(player, null);
            }
        }
    }

    public static void applyDefaultOnJoin(Player player) {
        if (player == null) {
            return;
        }
        FlowStorage storage = getFlowStorage();
        if (storage == null) {
            return;
        }
        String id = storage.getDefaultScoreboardId();
        if (id == null || id.isBlank()) {
            return;
        }
        ScoreboardDefinition definition = getRuntimeScoreboard(id);
        if (definition != null && definition.isEnabled()) {
            activateTemplate(player, definition, storage.isDefaultScoreboardUsePapi());
        }
    }

    public static void clearTrackedPlayer(Player player) {
        if (player == null) {
            return;
        }
        ACTIVE_SCOREBOARDS.remove(player.getUniqueId());
        PACKET_SCOREBOARDS.remove(player.getUniqueId());
        publishState(player, null);
    }

    public static void sendActiveState(Player player, Session session) {
        if (player == null || session == null) {
            return;
        }
        sendState(session, findActiveScoreboardId(player));
    }

    private static void applyTemplateToAll(ScoreboardDefinition definition, boolean usePapi) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            activateTemplate(player, definition, usePapi);
        }
    }

    private static boolean activateTemplate(Player player, ScoreboardDefinition definition, boolean usePapi) {
        if (player == null || definition == null || !definition.isEnabled() || !packetsAvailable()) {
            return false;
        }
        UUID playerId = player.getUniqueId();
        ActiveScoreboardState previous = ACTIVE_SCOREBOARDS.get(playerId);
        ActiveScoreboardState state = new ActiveScoreboardState(definition.getId(), usePapi);
        ACTIVE_SCOREBOARDS.put(playerId, state);
        FlowStorage storage = getFlowStorage();
        int interval = storage == null ? 1 : Math.max(1, storage.getTabRefreshIntervalTicks());
        boolean first = previous == null || !previous.scoreboardId().equals(definition.getId());
        if (!refreshTemplate(player, definition, state, first, interval)) {
            if (ACTIVE_SCOREBOARDS.remove(playerId, state) && previous != null && player.isOnline()) {
                ACTIVE_SCOREBOARDS.putIfAbsent(playerId, previous);
            }
            return false;
        }
        publishState(player, definition.getId());
        return true;
    }

    private static boolean refreshTemplate(Player player, ScoreboardDefinition definition, ActiveScoreboardState state, boolean tickFlows, int interval) {
        UUID playerId = player.getUniqueId();
        if (!player.isOnline() || !packetsAvailable() || ACTIVE_SCOREBOARDS.get(playerId) != state) {
            return false;
        }
        ScoreboardRuntimeCapability capability = runtimeCapability;
        if (tickFlows && ScoreboardTickEvent.getHandlerList().getRegisteredListeners().length != 0 && TICKING_SCOREBOARDS.add(playerId)) {
            try {
                Bukkit.getPluginManager().callEvent(new ScoreboardTickEvent(player, definition, Bukkit.getCurrentTick(), interval));
            } finally {
                TICKING_SCOREBOARDS.remove(playerId);
            }
        }
        return player.isOnline() && runtimeCapability == capability && ACTIVE_SCOREBOARDS.get(playerId) == state
            && applyTemplate(player, definition, state.usePapi());
    }

    static boolean hasAnimatedTemplates(FlowStorage storage) {
        if (storage == null) {
            return false;
        }
        refreshResident(storage);
        return residentAnimated;
    }

    static void clearResident() {
        residentSequence = Long.MIN_VALUE;
        residentDefaultId = null;
        residentDefaultUsePapi = false;
        residentAnimated = false;
        RESIDENT_SCOREBOARDS.clear();
    }

    private static void refreshResident(FlowStorage storage) {
        long sequence;
        try {
            sequence = storage.committedSequence();
        } catch (RuntimeException ignored) {
            clearResident();
            return;
        }
        if (sequence == residentSequence) {
            return;
        }
        String defaultId = storage.getDefaultScoreboardId();
        boolean defaultUsePapi = storage.isDefaultScoreboardUsePapi();
        RESIDENT_SCOREBOARDS.clear();
        residentSequence = sequence;
        residentDefaultId = defaultId;
        residentDefaultUsePapi = defaultUsePapi;
        residentAnimated = false;
        for (ActiveScoreboardState state : ACTIVE_SCOREBOARDS.values()) {
            if (state != null && hasAnimation(residentScoreboard(state.scoreboardId()))) {
                residentAnimated = true;
                break;
            }
        }
        if (!residentAnimated && defaultId != null && !defaultId.isBlank()) {
            residentAnimated = hasAnimation(residentScoreboard(defaultId));
        }
    }

    private static ScoreboardDefinition residentScoreboard(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        ResidentScoreboard cached = RESIDENT_SCOREBOARDS.get(id);
        if (cached != null) {
            return cached.definition();
        }
        ScoreboardDefinition definition = getRuntimeScoreboard(id);
        RESIDENT_SCOREBOARDS.put(id, new ResidentScoreboard(definition));
        return definition;
    }

    private static boolean applyTemplate(Player player, ScoreboardDefinition definition, boolean usePapi) {
        if (!packetsAvailable()) {
            return false;
        }
        UUID playerId = player.getUniqueId();
        PacketScoreboardState board = PACKET_SCOREBOARDS.get(playerId);
        Component title = TextFormatter.parseResolved(ReSyncPlaceholderUtil.apply(player, definition.getTitle(), true));
        List<String> sourceLines = definition.getLines() != null ? definition.getLines() : List.of();
        int lineCount = Math.min(sourceLines.size(), LINE_ENTRIES.length);
        if (board == null) {
            board = new PacketScoreboardState(objectiveId(player), 0);
            for (int index = 0; index < LINE_ENTRIES.length; index++) {
                send(player, new WrapperPlayServerTeams(teamId(board, index), WrapperPlayServerTeams.TeamMode.REMOVE, (WrapperPlayServerTeams.ScoreBoardTeamInfo) null));
                send(player, new WrapperPlayServerResetScore(LINE_ENTRIES[index], board.objectiveId()));
            }
            send(player, new WrapperPlayServerScoreboardObjective(board.objectiveId(), WrapperPlayServerScoreboardObjective.ObjectiveMode.REMOVE, Component.empty(),
                WrapperPlayServerScoreboardObjective.RenderType.INTEGER));
            send(player, new WrapperPlayServerScoreboardObjective(board.objectiveId(), WrapperPlayServerScoreboardObjective.ObjectiveMode.CREATE, title,
                WrapperPlayServerScoreboardObjective.RenderType.INTEGER, BlankScoreFormat.INSTANCE));
            send(player, new WrapperPlayServerDisplayScoreboard(1, board.objectiveId()));
        } else {
            send(player, new WrapperPlayServerScoreboardObjective(board.objectiveId(), WrapperPlayServerScoreboardObjective.ObjectiveMode.UPDATE, title,
                WrapperPlayServerScoreboardObjective.RenderType.INTEGER, BlankScoreFormat.INSTANCE));
        }
        for (int index = 0; index < lineCount; index++) {
            String entry = LINE_ENTRIES[index];
            Component line = TextFormatter.parseResolved(ReSyncPlaceholderUtil.apply(player, sourceLines.get(index), true));
            send(player, new WrapperPlayServerUpdateScore(entry, WrapperPlayServerUpdateScore.Action.CREATE_OR_UPDATE_ITEM, board.objectiveId(), lineCount - index,
                null, BlankScoreFormat.INSTANCE));
            send(player, teamPacket(board, index, index < board.lineCount() ? WrapperPlayServerTeams.TeamMode.UPDATE : WrapperPlayServerTeams.TeamMode.CREATE, line, entry));
        }
        for (int index = lineCount; index < board.lineCount(); index++) {
            send(player, new WrapperPlayServerTeams(teamId(board, index), WrapperPlayServerTeams.TeamMode.REMOVE, (WrapperPlayServerTeams.ScoreBoardTeamInfo) null));
            send(player, new WrapperPlayServerResetScore(LINE_ENTRIES[index], board.objectiveId()));
        }
        PACKET_SCOREBOARDS.put(playerId, new PacketScoreboardState(board.objectiveId(), lineCount));
        return true;
    }

    private static WrapperPlayServerTeams teamPacket(PacketScoreboardState board, int index, WrapperPlayServerTeams.TeamMode mode, Component line, String entry) {
        WrapperPlayServerTeams.ScoreBoardTeamInfo teamInfo = new WrapperPlayServerTeams.ScoreBoardTeamInfo(Component.empty(), line, Component.empty(),
            WrapperPlayServerTeams.NameTagVisibility.ALWAYS, WrapperPlayServerTeams.CollisionRule.ALWAYS, NamedTextColor.WHITE, WrapperPlayServerTeams.OptionData.NONE);
        return new WrapperPlayServerTeams(teamId(board, index), mode, teamInfo, mode == WrapperPlayServerTeams.TeamMode.CREATE ? List.of(entry) : List.of());
    }

    private static void removePacketScoreboard(Player player) {
        PacketScoreboardState board = PACKET_SCOREBOARDS.remove(player.getUniqueId());
        if (board == null || !packetsAvailable()) {
            return;
        }
        for (int index = 0; index < board.lineCount(); index++) {
            send(player, new WrapperPlayServerTeams(teamId(board, index), WrapperPlayServerTeams.TeamMode.REMOVE, (WrapperPlayServerTeams.ScoreBoardTeamInfo) null));
            send(player, new WrapperPlayServerResetScore(LINE_ENTRIES[index], board.objectiveId()));
        }
        send(player, new WrapperPlayServerScoreboardObjective(board.objectiveId(), WrapperPlayServerScoreboardObjective.ObjectiveMode.REMOVE, Component.empty(),
            WrapperPlayServerScoreboardObjective.RenderType.INTEGER));
    }

    private static boolean packetsAvailable() {
        PacketEventsAPI<?> api = PacketEvents.getAPI();
        return api != null && api.isInitialized();
    }

    private static void send(Player player, PacketWrapper<?> packet) {
        PacketEvents.getAPI().getPlayerManager().sendPacket(player, packet);
    }

    private static String objectiveId(Player player) {
        return "rs" + player.getUniqueId().toString().replace("-", "").substring(0, 14);
    }

    private static String teamId(PacketScoreboardState board, int index) {
        return board.objectiveId() + ':' + index;
    }

    private static boolean hasAnimation(ScoreboardDefinition definition) {
        if (definition == null) {
            return false;
        }
        if (hasAnimation(definition.getTitle())) {
            return true;
        }
        return definition.getLines() != null && definition.getLines().stream().anyMatch(ScoreboardTemplateManager::hasAnimation);
    }

    private static boolean hasAnimation(String value) {
        return value != null && ANIMATION_PATTERN.matcher(value).find();
    }

    private static FlowStorage getFlowStorage() {
        return FlowRuntimeAccess.getStorage();
    }

    public static ScoreboardDefinition getRuntimeScoreboard(String id) {
        return runtimeCapability.get(id);
    }

    public static List<String> listRuntimeScoreboardIds() {
        return runtimeCapability.listIds();
    }

    private static String findActiveScoreboardId(Player player) {
        ActiveScoreboardState state = ACTIVE_SCOREBOARDS.get(player.getUniqueId());
        return state != null ? state.scoreboardId() : null;
    }

    private static void publishState(Player player, String scoreboardId) {
        PlayerSessionLinkService links = sessionLinkService;
        if (player == null || links == null) {
            return;
        }
        sendState(links.getLinkedSession(player.getUniqueId()), scoreboardId);
    }

    private static void sendState(Session session, String scoreboardId) {
        EditTargetStateSender sender = editTargetStateSender;
        if (sender == null || session == null) {
            return;
        }
        sender.send(session, scoreboardId != null && !scoreboardId.isBlank(), "scoreboard", scoreboardId, null);
    }

    @FunctionalInterface
    public interface EditTargetStateSender {
        void send(Session session, boolean editable, String type, String resourceId, String flowId);
    }

    private static final class ActiveScoreboardState {
        private final String scoreboardId;
        private final boolean usePapi;

        private ActiveScoreboardState(String scoreboardId, boolean usePapi) {
            this.scoreboardId = scoreboardId;
            this.usePapi = usePapi;
        }

        private String scoreboardId() {
            return scoreboardId;
        }

        private boolean usePapi() {
            return usePapi;
        }
    }

    private record ResidentScoreboard(ScoreboardDefinition definition) {
    }

    private record PacketScoreboardState(String objectiveId, int lineCount) {
    }
}
