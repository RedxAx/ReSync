package restudio.resync.runtime;

import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.protocol.advancements.Advancement;
import com.github.retrooper.packetevents.protocol.advancements.AdvancementDisplay;
import com.github.retrooper.packetevents.protocol.advancements.AdvancementHolder;
import com.github.retrooper.packetevents.protocol.advancements.AdvancementProgress;
import com.github.retrooper.packetevents.protocol.advancements.AdvancementProgress.CriterionProgress;
import com.github.retrooper.packetevents.protocol.advancements.AdvancementType;
import com.github.retrooper.packetevents.resources.ResourceLocation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateAdvancements;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import restudio.resync.flow.util.TextFormatter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class ToastRuntime {
    private static final String CRITERION = "toast";
    private static final int MAX_DISPLAYS = 256;
    private final PacketEventsAPI<?> packets;
    private final String unavailableReason;
    private final Map<DisplayKey, Advancement> displays = new LinkedHashMap<>(16, 0.75f, true);
    private boolean closed;

    public ToastRuntime(PacketEventsAPI<?> packets, String unavailableReason) {
        this.packets = packets;
        this.unavailableReason = unavailableReason;
    }

    public synchronized void send(Player player, String text, ItemStack icon, AdvancementType frame) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Toasts must be sent on the server thread");
        if (closed) throw new IllegalStateException("Toast runtime has stopped");
        if (packets == null || !packets.isInitialized()) {
            throw new IllegalStateException(unavailableReason == null || unavailableReason.isBlank()
                ? "Toast packet runtime is unavailable" : unavailableReason);
        }
        if (player == null || !player.isOnline()) throw new IllegalArgumentException("An online player is required");
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Toast text is required");
        if (text.length() > 4096) throw new IllegalArgumentException("Toast text cannot exceed 4096 characters");
        if (icon == null || icon.getType().isAir() || icon.getAmount() < 1) throw new IllegalArgumentException("Toast icon must be a nonempty item");
        if (frame == null) throw new IllegalArgumentException("Toast frame is required");
        Advancement advancement = display(text, icon, frame);
        ResourceLocation id = new ResourceLocation("resync:toast/" + UUID.randomUUID());
        AdvancementHolder holder = new AdvancementHolder(id, advancement, 0f, 0f);
        AdvancementProgress progress = new AdvancementProgress(Map.of(CRITERION, new CriterionProgress(System.currentTimeMillis())));
        WrapperPlayServerUpdateAdvancements add = new WrapperPlayServerUpdateAdvancements(false, List.of(holder), Set.of(), Map.of(id, progress), true);
        WrapperPlayServerUpdateAdvancements remove = new WrapperPlayServerUpdateAdvancements(false, List.of(), Set.of(id), Map.of(), false);
        RuntimeException failure = null;
        try {
            packets.getPlayerManager().sendPacket(player, add);
        } catch (RuntimeException exception) {
            failure = exception;
            throw exception;
        } finally {
            try {
                packets.getPlayerManager().sendPacket(player, remove);
            } catch (RuntimeException exception) {
                if (failure == null) throw exception;
                failure.addSuppressed(exception);
            }
        }
    }

    public synchronized void shutdown() {
        closed = true;
        displays.clear();
    }

    private Advancement display(String text, ItemStack icon, AdvancementType frame) {
        DisplayKey probe = new DisplayKey(text, icon, frame);
        Advancement cached = displays.get(probe);
        if (cached != null) return cached;
        ItemStack snapshot = icon.clone();
        AdvancementDisplay display = new AdvancementDisplay(TextFormatter.parseResolved(text), Component.empty(),
            SpigotConversionUtil.fromBukkitItemStack(snapshot), frame, null, true, true);
        Advancement prepared = new Advancement(null, display, List.of(List.of(CRITERION)), false);
        displays.put(new DisplayKey(text, snapshot, frame), prepared);
        if (displays.size() > MAX_DISPLAYS) displays.remove(displays.keySet().iterator().next());
        return prepared;
    }

    private record DisplayKey(String text, ItemStack icon, AdvancementType frame) {
    }
}
