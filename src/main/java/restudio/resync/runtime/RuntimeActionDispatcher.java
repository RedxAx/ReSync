package restudio.resync.runtime;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import restudio.flow.data.GuiDefinition;
import restudio.resync.action.ActionBinding;
import restudio.resync.dialog.DialogService;
import restudio.resync.flow.CustomEventManager;
import restudio.resync.flow.FlowStorage;
import restudio.resync.flow.GuiManager;
import restudio.resync.flow.handler.FlowHandlerException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class RuntimeActionDispatcher {
    private final RuntimeFlowDispatcher flows;
    private final FlowStorage storage;
    private final GuiManager menus;
    private final TradeProfileService trades;
    private final DialogService dialogs;

    public RuntimeActionDispatcher(RuntimeFlowDispatcher flows, FlowStorage storage, GuiManager menus, TradeProfileService trades, DialogService dialogs) {
        this.flows = Objects.requireNonNull(flows);
        this.storage = Objects.requireNonNull(storage);
        this.menus = Objects.requireNonNull(menus);
        this.trades = Objects.requireNonNull(trades);
        this.dialogs = Objects.requireNonNull(dialogs);
    }

    public CompletableFuture<Map<String, Object>> dispatch(ActionBinding action, Player player, Event event, Map<String, Object> variables) {
        Objects.requireNonNull(action);
        if (!action.active()) return CompletableFuture.completedFuture(Map.of());
        if (!Bukkit.isPrimaryThread()) return CompletableFuture.failedFuture(failure("ACTION_WRONG_THREAD", "Actions require the server thread"));
        if (player == null || !player.isOnline()) return CompletableFuture.failedFuture(failure("ACTION_PLAYER_UNAVAILABLE", "The clicking player is no longer online"));
        Map<String, Object> context = variables == null ? new LinkedHashMap<>() : new LinkedHashMap<>(variables);
        context.put("player", player);
        try {
            if (action.type().equals("function")) return flows.dispatchFunctionAsync(action.json(), player, event, context);
            Map<String, Object> inputs = new LinkedHashMap<>();
            action.inputs().forEach((name, value) -> inputs.put(name, resolve(value, context)));
            inputs.putAll(context);
            if (action.type().equals("flow")) return flows.dispatchAsync(action.target(), player, event, inputs)
                .thenApply(ignored -> Map.of("type", action.type(), "target", action.target()));
            switch (action.type()) {
                case "command" -> {
                    String command = substitute(action.target(), inputs);
                    if (command.startsWith("/")) command = command.substring(1);
                    if (command.isBlank()) throw failure("ACTION_COMMAND_REQUIRED", "Command is empty");
                    CommandSender sender = action.console() ? Bukkit.getConsoleSender() : player;
                    if (!Bukkit.dispatchCommand(sender, command)) throw failure("ACTION_COMMAND_FAILED", "Command was not accepted");
                }
                case "menu" -> {
                    GuiDefinition menu = storage.getGui(action.target());
                    if (menu == null || !menu.isEnabled()) throw failure("ACTION_MENU_UNAVAILABLE", "Menu is missing or disabled: " + action.target());
                    menus.openGui(player, menu);
                    if (!action.target().equals(menus.getOpenGuiId(player))) throw failure("ACTION_MENU_UNAVAILABLE", "Menu could not be opened: " + action.target());
                }
                case "trade" -> {
                    Object owner = context.get("hologram_owner");
                    Entity entity = owner instanceof UUID id ? Bukkit.getEntity(id) : null;
                    if (!trades.openTrades(player, entity, action.target())) throw failure("ACTION_TRADE_UNAVAILABLE", "Trade profile could not be opened: " + action.target());
                }
                case "dialog" -> {
                    if (!dialogs.show(player, action.target())) throw failure("ACTION_DIALOG_UNAVAILABLE", dialogs.lastError());
                }
                case "event" -> CustomEventManager.getInstance().emit(action.target(), inputs);
                default -> throw failure("ACTION_TYPE_UNAVAILABLE", "Action type is unavailable: " + action.type());
            }
            return CompletableFuture.completedFuture(Map.of("type", action.type(), "target", action.target()));
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static Object resolve(Object value, Map<String, Object> context) {
        if (value instanceof String text && text.startsWith("$")) {
            String name = text.substring(1);
            if (!context.containsKey(name)) throw failure("ACTION_CONTEXT_MISSING", "Action context is missing: " + name);
            return context.get(name);
        }
        if (value instanceof List<?> values) return values.stream().map(entry -> resolve(entry, context)).toList();
        if (value instanceof Map<?, ?> values) {
            Map<String, Object> result = new LinkedHashMap<>();
            values.forEach((name, entry) -> result.put((String) name, resolve(entry, context)));
            return result;
        }
        return value;
    }

    private static String substitute(String command, Map<String, Object> context) {
        String result = command;
        for (Map.Entry<String, Object> entry : context.entrySet()) {
            String value = entry.getValue() instanceof Player player ? player.getName() : String.valueOf(entry.getValue());
            result = result.replace("$(" + entry.getKey() + ")", value).replace("{" + entry.getKey() + "}", value);
        }
        return result;
    }

    private static FlowHandlerException failure(String code, String message) {
        return new FlowHandlerException(code, message, "Check the action target and click context");
    }
}
