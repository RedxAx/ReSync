package restudio.resync.flow.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import restudio.flow.data.ScoreboardDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class ScoreboardTickEvent extends PlayerEvent {
    private static final HandlerList HANDLERS = new HandlerList();
    private final ScoreboardDefinition scoreboard;
    private final long tickNumber;
    private final int intervalTicks;

    public ScoreboardTickEvent(Player player, ScoreboardDefinition scoreboard, long tickNumber, int intervalTicks) {
        super(Objects.requireNonNull(player, "Scoreboard player is required"));
        this.scoreboard = copy(Objects.requireNonNull(scoreboard, "Scoreboard definition is required"));
        this.tickNumber = tickNumber;
        this.intervalTicks = Math.max(1, intervalTicks);
    }

    public String getScoreboardId() {
        return scoreboard.getId();
    }

    public ScoreboardDefinition getScoreboard() {
        return copy(scoreboard);
    }

    public long getTickNumber() {
        return tickNumber;
    }

    public int getIntervalTicks() {
        return intervalTicks;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    private static ScoreboardDefinition copy(ScoreboardDefinition source) {
        ScoreboardDefinition copy = new ScoreboardDefinition(source.getId(), source.getTitle());
        copy.setEnabled(source.isEnabled());
        copy.setObjectiveId(source.getObjectiveId());
        copy.setDisplaySlot(ScoreboardDefinition.SLOT_SIDEBAR);
        List<String> lines = source.getLines();
        copy.setLines(lines == null ? new ArrayList<>() : new ArrayList<>(lines.subList(0, Math.min(15, lines.size()))));
        return copy;
    }
}
