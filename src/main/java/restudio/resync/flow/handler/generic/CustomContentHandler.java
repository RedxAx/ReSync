package restudio.resync.flow.handler.generic;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import restudio.flow.data.CustomContentGraphAdapter;
import restudio.flow.data.FlowNode;
import restudio.resync.customcontent.CustomContentAccess;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.flow.FlowContext;
import restudio.resync.flow.handler.FlowHandlerException;
import restudio.resync.flow.handler.HandlerRegistry;
import restudio.resync.flow.handler.NodeHandler;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.network.paper.PaperPlayerDataMutationAdmission;
import restudio.resync.resources.ReSyncResourceCatalog;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

public class CustomContentHandler implements NodeHandler {
    private final Map<String, BiConsumer<FlowContext, FlowNode>> operations = new ConcurrentHashMap<>();
    private final PaperPlayerDataMutationAdmission playerDataAdmission = PaperPlayerDataMutationAdmission.shared();
    private final ServerId serverId;

    public CustomContentHandler() {
        this(null);
    }

    public CustomContentHandler(ServerId serverId) {
        this.serverId = serverId;
        operations.put("give_content", (ctx, node) -> {
            ctx.setOutput(node, "item", null);
            Player player = ctx.getInputValue(node, "player", Player.class, ctx.getPlayer());
            String contentId = contentId(ctx, node, "");
            Integer amount = ctx.getInputValue(node, "amount", Integer.class, 1);
            CustomContentService service = CustomContentAccess.getService();
            if (player != null && service != null && contentId != null && !contentId.isBlank()) {
                ItemStack item = service.createItem(contentId, amount != null ? amount : 1);
                if (item != null) {
                    boolean given = playerDataAdmission.mutatePlayer("flow-custom-content-give:" + player.getUniqueId(), player, () -> {
                        if (!hasSpace(player.getInventory(), item)) {
                            return false;
                        }
                        Map<Integer, ItemStack> remaining = player.getInventory().addItem(item.clone());
                        if (!remaining.isEmpty()) {
                            throw new IllegalStateException("Player inventory capacity changed while giving custom content");
                        }
                        return true;
                    });
                    ctx.setOutput(node, "item", given ? item : null);
                    ctx.setOutput(node, "success", given);
                } else {
                    ctx.setOutput(node, "success", false);
                }
            } else {
                ctx.setOutput(node, "success", false);
            }
            ctx.triggerOutput("flow");
        });
        operations.put("current_content", (ctx, node) -> {
            ctx.setOutput(node, "content_id", ctx.getRuntime().getEventVariables().get("event.content_id"));
            ctx.setOutput(node, "content_type", ctx.getRuntime().getEventVariables().get("event.content_type"));
            ctx.setOutput(node, "trigger", ctx.getRuntime().getEventVariables().get("event.trigger"));
            ctx.setOutput(node, "item", ctx.getRuntime().getEventVariables().get("event.item"));
            ctx.setOutput(node, "block", ctx.getRuntime().getEventVariables().get("event.block"));
            ctx.setOutput(node, "target", ctx.getRuntime().getEventVariables().get("event.target"));
            ctx.setOutput(node, "location", ctx.getRuntime().getEventVariables().get("event.location"));
            ctx.triggerOutput("flow");
        });
        operations.put("content_start", (ctx, node) -> {
            Object player = ctx.getRuntime().getEventVariables().get("event.player");
            if (!(player instanceof Player)) {
                player = ctx.getPlayer();
            }
            ctx.setOutput(node, "player", player);
            ctx.setOutput(node, "content_id", ctx.getRuntime().getEventVariables().get("event.content_id"));
            ctx.setOutput(node, "content_type", ctx.getRuntime().getEventVariables().get("event.content_type"));
            ctx.setOutput(node, "trigger", ctx.getRuntime().getEventVariables().get("event.trigger"));
            ctx.setOutput(node, "item", ctx.getRuntime().getEventVariables().get("event.item"));
            ctx.setOutput(node, "block", ctx.getRuntime().getEventVariables().get("event.block"));
            ctx.setOutput(node, "target", ctx.getRuntime().getEventVariables().get("event.target"));
            ctx.setOutput(node, "location", ctx.getRuntime().getEventVariables().get("event.location"));
            ctx.setOutput(node, "damage", ctx.getRuntime().getEventVariables().get("event.damage"));
            ctx.setOutput(node, "projectile", ctx.getRuntime().getEventVariables().get("event.projectile"));
            ctx.setOutput(node, "projectile_type", ctx.getRuntime().getEventVariables().get("event.projectile_type"));
            ctx.setOutput(node, "velocity", ctx.getRuntime().getEventVariables().get("event.velocity"));
            String trigger = String.valueOf(ctx.getRuntime().getEventVariables().get("event.trigger"));
            String pin = CustomContentGraphAdapter.pinForTrigger(trigger);
            ctx.triggerOutput(pin != null ? pin : "flow");
        });
        operations.put("content_cooldown_state", (ctx, node) -> {
            CustomContentService service = CustomContentAccess.getService();
            if (service == null) {
                ctx.setOutput(node, "supported", false);
                ctx.setOutput(node, "is_ready", true);
                ctx.setOutput(node, "remaining_ticks", 0L);
                ctx.setOutput(node, "remaining_seconds", 0.0);
                ctx.setOutput(node, "elapsed_ticks", 0L);
                ctx.setOutput(node, "cooldown_ticks", 0);
                ctx.setOutput(node, "progress", 1.0);
                ctx.setOutput(node, "progress_percent", 100.0);
                ctx.setOutput(node, "current_tick", 0L);
                ctx.setOutput(node, "ready_tick", 0L);
                ctx.setOutput(node, "scope", "");
                ctx.setOutput(node, "key", "");
                ctx.setOutput(node, "trigger", "");
                ctx.triggerOutput("ready");
                return;
            }
            Player player = ctx.getInputValue(node, "player", Player.class, ctx.getPlayer());
            String contentId = contentId(ctx, node, String.valueOf(ctx.getRuntime().getEventVariables().getOrDefault("event.content_id", "")));
            String trigger = ctx.getInputValue(node, "trigger", String.class, String.valueOf(ctx.getRuntime().getEventVariables().getOrDefault("event.trigger", "")));
            String instanceId = ctx.getInputValue(node, "instance_id", String.class, String.valueOf(ctx.getRuntime().getEventVariables().getOrDefault("event.instance_id", "")));
            CustomContentService.CooldownState state = service.cooldownState(contentId, trigger, player, instanceId);
            long remainingTicks = Math.max(0L, state.readyTick() - state.currentTick());
            ctx.setOutput(node, "supported", state.supported());
            ctx.setOutput(node, "is_ready", state.ready());
            ctx.setOutput(node, "remaining_ticks", remainingTicks);
            ctx.setOutput(node, "remaining_seconds", remainingTicks / 20.0);
            ctx.setOutput(node, "elapsed_ticks", Math.max(0, state.cooldownTicks()) - remainingTicks);
            ctx.setOutput(node, "cooldown_ticks", state.cooldownTicks());
            ctx.setOutput(node, "progress", state.progress());
            ctx.setOutput(node, "progress_percent", state.progress() * 100.0);
            ctx.setOutput(node, "current_tick", state.currentTick());
            ctx.setOutput(node, "ready_tick", state.readyTick());
            ctx.setOutput(node, "scope", state.scope());
            ctx.setOutput(node, "key", state.key());
            ctx.setOutput(node, "trigger", state.trigger());
            ctx.triggerOutput(state.ready() ? "ready" : "cooldown");
        });
    }

    private String contentId(FlowContext ctx, FlowNode node, String fallback) {
        Object value = ctx.getInputValue(node, "content_id");
        if (value instanceof ServerResourceLocator locator) {
            if (serverId == null || !serverId.equals(locator.serverId())) {
                throw new FlowHandlerException("RESOURCE_SERVER_MISMATCH", "Custom content reference belongs to another server", "Select custom content from this server");
            }
            if (!"restudio.resync".equals(locator.owner().value())) {
                throw new FlowHandlerException("RESOURCE_OWNER_MISMATCH", "Custom content reference has a different owner", "Select registered ReSync custom content");
            }
            if (!ReSyncResourceCatalog.CUSTOM_CONTENT.equals(locator.resourceType().value())) {
                throw new FlowHandlerException("RESOURCE_TYPE_MISMATCH", "Custom content reference has a different resource type", "Select a custom content reference");
            }
            return locator.id();
        }
        return ctx.getInputValue(node, "content_id", String.class, fallback);
    }

    private static boolean hasSpace(Inventory inventory, ItemStack item) {
        int remaining = item.getAmount();
        int limit = Math.min(inventory.getMaxStackSize(), item.getMaxStackSize());
        for (ItemStack stored : inventory.getStorageContents()) {
            if (stored == null || stored.getType().isAir()) {
                remaining -= limit;
            } else if (stored.isSimilar(item)) {
                remaining -= Math.max(0, limit - stored.getAmount());
            }
            if (remaining <= 0) {
                return true;
            }
        }
        return false;
    }

    public void registerTo(HandlerRegistry registry) {
        registry.register("CustomContentHandler", this);
        registry.register(CustomContentGraphAdapter.ITEM_NODE, this);
        registry.register(CustomContentGraphAdapter.BLOCK_NODE, this);
        registry.register(CustomContentGraphAdapter.ARMOR_NODE, this);
        registry.register(CustomContentGraphAdapter.PROJECTILE_NODE, this);
    }

    @Override
    public void execute(FlowContext ctx, FlowNode node) {
        String operation = CustomContentGraphAdapter.typeFromNode(node.getType()) != null ? "content_start" : node.getHandlerConfig().getString("operation");
        BiConsumer<FlowContext, FlowNode> op = operation != null ? operations.get(operation) : null;
        if (op != null) {
            op.accept(ctx, node);
        } else {
            throw new IllegalArgumentException("Unknown custom content operation: " + operation);
        }
    }
}
