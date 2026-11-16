package restudio.resync.server;

import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.protocol.ResourceDocument;
import restudio.resync.flow.protocol.ResourceUsagePage;
import restudio.resync.resources.ReSyncResourceCatalog;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class ResourceUsageIndex {
    private static final OwnerId OWNER = OwnerId.of("restudio.resync");
    private static final Map<String, String> FIELDS = Map.ofEntries(
        Map.entry("flow", "flow"), Map.entry("flowid", "flow"), Map.entry("openflowid", "flow"),
        Map.entry("closeflowid", "flow"), Map.entry("updateflowid", "flow"), Map.entry("clickflowid", "flow"),
        Map.entry("flowpredicate", "flow"), Map.entry("mentionflow", "flow"),
        Map.entry("function", "function"), Map.entry("functionid", "function"),
        Map.entry("gui", "gui"), Map.entry("guiid", "gui"), Map.entry("openguiid", "gui"), Map.entry("menu", "gui"), Map.entry("menuid", "gui"),
        Map.entry("scoreboardid", "scoreboard"), Map.entry("tabid", "tab"), Map.entry("chatid", "chat"),
        Map.entry("contentid", "custom_content"), Map.entry("customcontentid", "custom_content"),
        Map.entry("componentbuilderid", "component_builder"), Map.entry("texttemplateid", "text_template"),
        Map.entry("dialog", "dialog"), Map.entry("dialogid", "dialog"), Map.entry("tradeprofile", "trade_profile"), Map.entry("tradeprofileid", "trade_profile"),
        Map.entry("npcid", "npc_definition"), Map.entry("npcdefinitionid", "npc_definition"),
        Map.entry("hologramid", "nametag_definition"), Map.entry("nametag", "nametag_definition"), Map.entry("nametagid", "nametag_definition"),
        Map.entry("loottableid", "loot_table"), Map.entry("loottable", "loot_table"),
        Map.entry("recipeid", "recipe_definition"), Map.entry("advancementtreeid", "advancement_tree"),
        Map.entry("variabledefinitionid", "variable_definition"), Map.entry("timerdefinitionid", "timer_definition"),
        Map.entry("scheduleid", "schedule_definition"), Map.entry("scheduledefinitionid", "schedule_definition"),
        Map.entry("worldgenid", "worldgen"), Map.entry("worldgenprojectid", "worldgen"));
    private static final Map<String, String> ACTIONS = Map.ofEntries(
        Map.entry("flow", "flow"), Map.entry("function", "function"), Map.entry("menu", "gui"),
        Map.entry("gui", "gui"), Map.entry("trade", "trade_profile"), Map.entry("dialog", "dialog"),
        Map.entry("npc", "npc_definition"), Map.entry("loot", "loot_table"));
    private static final Set<String> ITEM_FIELDS = Set.of("material", "reference", "ref", "item", "mainHand", "offHand",
        "helmet", "chestplate", "leggings", "boots", "materials", "ingredients", "output", "choices", "template", "base", "addition");
    private final String incarnation = UUID.randomUUID().toString();
    private final Map<ServerResourceLocator, Head> heads = new HashMap<>();
    private final Map<ServerResourceLocator, Map<ServerResourceLocator, List<ResourceUsagePage.Entry>>> reverse = new HashMap<>();
    private final Map<ServerResourceLocator, List<ResourceUsagePage.Entry>> incoming = new HashMap<>();
    private final Map<ServerResourceLocator, Long> incomingVersions = new HashMap<>();
    private long revision;

    private record Head(long revision, UUID mutation, String hash, Set<ServerResourceLocator> targets) {
    }

    private record Value(Object value, String path) {
    }

    String stamp(ServerResourceLocator resource) {
        return incarnation + ":" + incomingVersions.getOrDefault(resource, 0L);
    }

    List<ResourceUsagePage.Entry> incoming(ServerResourceLocator resource) {
        return incoming.getOrDefault(resource, List.of());
    }

    void admit(ResourceDocument<Map<String, Object>> document) {
        ServerResourceLocator source = document.resource();
        if ("project_metadata".equals(source.resourceType().value())) return;
        Head previous = heads.get(source);
        String hash = document.payloadHash().canonicalText();
        if (previous != null) {
            if (previous.revision() > document.revision()) return;
            if (previous.revision() == document.revision()) {
                if (previous.mutation().equals(document.mutationId()) && previous.hash().equals(hash)) return;
                throw new IllegalStateException("Resource usage stamp collision: " + source.canonicalText());
            }
        }
        Map<ServerResourceLocator, Set<String>> references = document.deleted() ? Map.of() : references(source, document.payload());
        Set<ServerResourceLocator> changed = new LinkedHashSet<>(previous != null ? previous.targets() : Set.of());
        changed.addAll(references.keySet());
        revision++;
        for (ServerResourceLocator target : changed) {
            incomingVersions.put(target, revision);
            Map<ServerResourceLocator, List<ResourceUsagePage.Entry>> sources = reverse.computeIfAbsent(target, ignored -> new LinkedHashMap<>());
            sources.remove(source);
            Set<String> paths = references.get(target);
            if (paths != null) {
                sources.put(source, paths.stream().map(path -> new ResourceUsagePage.Entry(source, path, document.revision(), document.mutationId())).toList());
            }
            if (sources.isEmpty()) {
                reverse.remove(target);
                incoming.remove(target);
            } else {
                incoming.put(target, sources.values().stream().flatMap(List::stream)
                    .sorted(Comparator.comparing(ResourceUsagePage.Entry::source).thenComparing(ResourceUsagePage.Entry::path)).toList());
            }
        }
        heads.put(source, new Head(document.revision(), document.mutationId(), hash, Set.copyOf(references.keySet())));
    }

    private static Map<ServerResourceLocator, Set<String>> references(ServerResourceLocator source, Object payload) {
        Map<ServerResourceLocator, Set<String>> references = new LinkedHashMap<>();
        ArrayDeque<Value> pending = new ArrayDeque<>();
        pending.push(new Value(payload, ""));
        while (!pending.isEmpty()) {
            Value current = pending.pop();
            if (current.value() instanceof ServerResourceLocator locator) {
                add(references, source, locator, current.path());
            } else if (current.value() instanceof Map<?, ?> object) {
                ServerResourceLocator locator = locator(object, source.serverId());
                if (locator != null) {
                    add(references, source, locator, current.path());
                    continue;
                }
                if (current.path().isEmpty() && "schedule_definition".equals(source.resourceType().value())) {
                    scheduleReferences(references, source, object);
                }
                String action = text(object.get("targetType"));
                if (action.isBlank()) action = text(object.get("type"));
                String actionType = ACTIONS.get(action.toLowerCase(Locale.ROOT));
                if (object.containsKey("targetType") && "command".equalsIgnoreCase(action)) actionType = "command";
                if (actionType != null) {
                    reference(references, source, actionType, object.get("target"), current.path() + "/target");
                    reference(references, source, actionType, object.get("targetId"), current.path() + "/targetId");
                }
                for (Map.Entry<?, ?> entry : object.entrySet()) {
                    String key = entry.getKey().toString();
                    String path = current.path() + "/" + key.replace("~", "~0").replace("/", "~1");
                    String type = FIELDS.get(key.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT));
                    if (type != null) reference(references, source, type, entry.getValue(), path);
                    if (ITEM_FIELDS.contains(key)) itemReferences(references, source, entry.getValue(), path);
                    if (entry.getValue() != null) pending.push(new Value(entry.getValue(), path));
                }
            } else if (current.value() instanceof List<?> values) {
                for (int index = values.size() - 1; index >= 0; index--) {
                    if (values.get(index) != null) pending.push(new Value(values.get(index), current.path() + "/" + index));
                }
            }
        }
        return references;
    }

    private static void scheduleReferences(Map<ServerResourceLocator, Set<String>> references, ServerResourceLocator source, Map<?, ?> object) {
        Map<?, ?> target = object.get("target") instanceof Map<?, ?> nested ? nested : Map.of();
        String type = text(object.get("targetType"));
        if (type.isBlank()) {
            if (target.get("type") instanceof Map<?, ?> identity) {
                if (!text(identity.get("ownerId")).isBlank() && !OWNER.value().equals(identity.get("ownerId"))) return;
                type = text(identity.get("localId"));
            } else type = text(target.get("type"));
        }
        type = type.isBlank() ? "function" : type.toLowerCase(Locale.ROOT);
        if (!Set.of("flow", "function", "command").contains(type)) return;
        reference(references, source, type, object.get("targetId"), "/targetId");
        if (locator(target, source.serverId()) == null) reference(references, source, type, target.get("id"), "/target/id");
    }

    private static void itemReferences(Map<ServerResourceLocator, Set<String>> references, ServerResourceLocator source, Object value, String path) {
        if (value instanceof String item && item.startsWith("content:")) {
            reference(references, source, "custom_content", item.substring(8), path);
        } else if (value instanceof List<?> values) {
            for (int index = 0; index < values.size(); index++) itemReferences(references, source, values.get(index), path + "/" + index);
        }
    }

    private static ServerResourceLocator locator(Map<?, ?> object, ServerId server) {
        Object identity = object.get("type");
        if (object.get("serverId") instanceof String serverId && identity instanceof Map<?, ?> type && object.get("id") instanceof String id) {
            try {
                return new ServerResourceLocator(ServerId.parseCanonicalText(serverId),
                    ContractRef.of(OwnerId.of(text(type.get("ownerId"))), ResourceTypeId.of(text(type.get("localId")))), id);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        if (object.get("kind") instanceof String kind && object.get("id") instanceof String id) {
            String type = kind.startsWith("restudio.resync:") ? kind.substring(16) : kind;
            if (ReSyncResourceCatalog.byType(type) != null) {
                String owner = text(object.get("owner"));
                if (owner.isBlank() || Set.of("builtin", "server", "restudio.resync").contains(owner)) {
                    return resource(server, type, id);
                }
            }
        }
        return null;
    }

    private static void reference(Map<ServerResourceLocator, Set<String>> references, ServerResourceLocator source,
                                  String type, Object value, String path) {
        if (value instanceof String id && !id.isBlank() && !id.startsWith("$")) {
            ServerResourceLocator target = resource(source.serverId(), type, id);
            if (target != null) add(references, source, target, path);
        } else if (value instanceof List<?> values) {
            for (int index = 0; index < values.size(); index++) reference(references, source, type, values.get(index), path + "/" + index);
        }
    }

    private static ServerResourceLocator resource(ServerId server, String type, String id) {
        try {
            return new ServerResourceLocator(server, ContractRef.of(OWNER, ResourceTypeId.of(type)), id);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void add(Map<ServerResourceLocator, Set<String>> references, ServerResourceLocator source,
                            ServerResourceLocator target, String path) {
        if (!Objects.equals(source, target)) references.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(path);
    }

    private static String text(Object value) {
        return value instanceof String text ? text : "";
    }
}
