package restudio.resync.modules.chat.event;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

public final class ReSyncChatDeliveryEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Player player;
    private final Component component;
    private final String channel;
    private final long acceptedNanos;
    private final long timestamp;

    public ReSyncChatDeliveryEvent(Player player, Component component, String channel, long acceptedNanos, long timestamp) {
        super(!Bukkit.isPrimaryThread());
        this.player = player;
        this.component = component;
        this.channel = channel;
        this.acceptedNanos = acceptedNanos;
        this.timestamp = timestamp;
    }

    public Player getPlayer() { return player; }
    public Component getComponent() { return component; }
    public String getChannel() { return channel; }
    public long getAcceptedNanos() { return acceptedNanos; }
    public long getTimestamp() { return timestamp; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
