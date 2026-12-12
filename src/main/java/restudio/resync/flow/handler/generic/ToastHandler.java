package restudio.resync.flow.handler.generic;

import com.github.retrooper.packetevents.protocol.advancements.AdvancementType;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import restudio.flow.data.FlowNode;
import restudio.resync.flow.FlowContext;
import restudio.resync.flow.handler.HandlerRegistry;
import restudio.resync.flow.handler.NodeHandler;
import restudio.resync.runtime.ToastRuntime;
import restudio.resync.text.ReTextService;

import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

public final class ToastHandler implements NodeHandler {
    private static final Set<String> SUPPORTED_OPERATIONS = Set.of("toast_send");
    private final Supplier<ToastRuntime> runtime;
    private final ReTextService text;
    private final ItemStack defaultIcon = new ItemStack(Material.PAPER);

    public ToastHandler(ToastRuntime runtime, ReTextService text) {
        this(() -> runtime, text);
    }

    public static ToastHandler deferred(Supplier<ToastRuntime> runtime, ReTextService text) {
        return new ToastHandler(runtime, text);
    }

    private ToastHandler(Supplier<ToastRuntime> runtime, ReTextService text) {
        this.runtime = runtime;
        this.text = text;
    }

    public void registerTo(HandlerRegistry registry) {
        registry.register("ToastHandler", this);
    }

    @Override
    public Set<String> getSupportedOperations() {
        return SUPPORTED_OPERATIONS;
    }

    @Override
    public void execute(FlowContext ctx, FlowNode node) {
        String operation = node.getHandlerConfig().getString("operation");
        if (operation == null || !SUPPORTED_OPERATIONS.contains(operation)) throw new IllegalArgumentException("Unknown toast operation: " + operation);
        Player player = ctx.getInputValue(node, "player", Player.class, ctx.getPlayer());
        String message = ctx.getInputValue(node, "text", String.class, "");
        ItemStack icon = ctx.getInputValue(node, "icon", ItemStack.class, defaultIcon);
        String frame = ctx.getInputValue(node, "frame", String.class, "TASK");
        if (player == null || !player.isOnline()) throw new IllegalArgumentException("An online player is required");
        if (message == null || message.isBlank()) throw new IllegalArgumentException("Toast text is required");
        if (message.length() > 4096) throw new IllegalArgumentException("Toast text cannot exceed 4096 characters");
        AdvancementType type;
        try {
            type = AdvancementType.valueOf(frame == null ? "" : frame.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Toast frame must be Task, Goal, or Challenge", exception);
        }
        String rendered = text.renderPlain(message, player, player, System.currentTimeMillis());
        runtime.get().send(player, rendered, icon, type);
        ctx.triggerOutput("flow");
    }
}
