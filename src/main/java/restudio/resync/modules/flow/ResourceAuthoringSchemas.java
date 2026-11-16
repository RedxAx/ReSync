package restudio.resync.modules.flow;

import restudio.flow.data.CustomContentDefinition;
import restudio.flow.data.FlowSerializer;
import restudio.flow.data.GuiDefinition;
import restudio.flow.data.ScoreboardDefinition;
import restudio.flow.data.TabDefinition;
import restudio.resync.flow.GuiManager;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.resources.ReSyncResourceCatalog;
import restudio.resync.worldgen.data.WorldGenProjectSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ResourceAuthoringSchemas {
    private static final Map<String, FlowResourceAdapter.AuthoringSchema> SCHEMAS = schemas();

    private ResourceAuthoringSchemas() { }

    public static FlowResourceAdapter.AuthoringSchema schema(String type) {
        return SCHEMAS.get(type);
    }

    private static Map<String, FlowResourceAdapter.AuthoringSchema> schemas() {
        Map<String, FlowResourceAdapter.AuthoringSchema> schemas = new LinkedHashMap<>();
        Map<String, Object> gui = object(CanonicalJson.parse(GuiManager.authoringSchema().document()));
        gui.put("template", CanonicalJson.parse(FlowSerializer.serializeGui(new GuiDefinition("$id", "Menu", 3))));
        Map<String, Object> guiFields = object(gui.get("properties"));
        guiFields.putAll(fields("clickSound:string", "openFlowId:string", "closeFlowId:string", "updateIntervalTicks:integer", "updateFlowId:string"));
        gui.put("properties", guiFields);
        gui.put("additionalProperties", false);
        finish(schemas, ReSyncResourceCatalog.GUI, gui);

        ScoreboardDefinition scoreboard = new ScoreboardDefinition("$id", "Scoreboard");
        scoreboard.setObjectiveId("resync_board");
        typed(schemas, ReSyncResourceCatalog.SCOREBOARD, FlowSerializer.serializeScoreboard(scoreboard),
            fields("id:string", "enabled:boolean", "title:string", "objectiveId:string", "displaySlot:string", "lines:strings"),
            "Shows a sidebar scoreboard. displaySlot is sidebar. lines are ordered ReText strings. objectiveId names the scoreboard objective.");
        TabDefinition tab = new TabDefinition("$id");
        tab.setHeader("");
        tab.setFooter("");
        typed(schemas, ReSyncResourceCatalog.TAB, FlowSerializer.serializeTab(tab),
            fields("id:string", "enabled:boolean", "header:string", "entryFormat:string", "footer:string"),
            "Formats the player list header, entry and footer. entryFormat defaults to %player%.");
        CustomContentDefinition content = new CustomContentDefinition();
        content.setId("$id");
        content.setType("item");
        content.setDisplayName("Item");
        Map<String, Object> contentFields = fields("id:string", "enabled:boolean", "flowId:string", "type:string", "displayName:string",
            "provider:string", "externalId:string", "material:string", "customModelData:integer", "armorSlot:string", "version:integer",
            "graph:object", "lore:strings", "tags:strings", "abilities:objects", "components:object");
        contentFields.put("type", choice("item", "block", "armor", "projectile"));
        contentFields.put("armorSlot", choice("", "head", "chest", "legs", "feet"));
        Map<String, Object> abilityFields = fields("id:string", "trigger:string", "flowId:string", "enabled:boolean", "rule:object");
        abilityFields.put("rule", objectSchema(fields("enabled:boolean", "priority:integer", "cooldownScope:string", "cooldownTicks:integer", "permission:string",
            "cancelEvent:boolean", "consumeEvent:boolean", "requireSneaking:boolean", "requireOnGround:boolean", "handFilter:string", "targetFilter:string",
            "allowedWorlds:strings", "deniedWorlds:strings", "chancePercent:number", "maxActivationsPerTick:integer"), List.of()));
        contentFields.put("abilities", array(objectSchema(abilityFields, List.of("id"))));
        typed(schemas, ReSyncResourceCatalog.CUSTOM_CONTENT, FlowSerializer.serializeCustomContent(content), contentFields,
            "Defines an item, block, armor or projectile. Use a valid material and namespaced component IDs. Armor requires armorSlot. Preserve graph documents and ability bindings from an existing read when editing them. Provider and externalId identify an optional installed content provider.");

        Map<String, Object> chatFields = fields("displayName:string", "channel:object", "format:object", "rule:object", "privateMessages:object", "mention:object", "ignore:object");
        chatFields.put("channel", objectSchema(fields("prefix:string", "range:number", "priority:integer", "autojoin:boolean", "default:boolean", "speakPermission:string",
            "readPermission:string", "joinPermission:string", "allowMiniMessage:boolean", "miniMessagePermission:string", "sameWorld:boolean", "allowedWorlds:strings", "deniedWorlds:strings"), List.of()));
        chatFields.put("format", objectSchema(fields("template:string"), List.of()));
        chatFields.put("rule", objectSchema(fields("contains:string", "action:string", "replacement:string", "channel:string", "flowId:string"), List.of()));
        chatFields.put("privateMessages", objectSchema(fields("sender:string", "receiver:string", "spy:string", "privateMessageFlow:string"), List.of()));
        chatFields.put("mention", objectSchema(fields("template:string", "mentionFlow:string"), List.of()));
        chatFields.put("ignore", objectSchema(fields("players:strings"), List.of()));
        json(schemas, ReSyncResourceCatalog.CHAT,
            "{\"id\":\"$id\",\"displayName\":\"Chat\",\"enabled\":true,\"channel\":{},\"format\":{\"template\":\"{prefix}{sender}: {message}\"}}",
            chatFields,
            "channel supports prefix, range, speakPermission, readPermission, allowMiniMessage and miniMessagePermission. format.template formats messages with {prefix}, {sender} and {message}. privateMessages supports sender, receiver and spy. Existing flow bindings remain legacy-only when the replacement runtime disallows them.");
        json(schemas, ReSyncResourceCatalog.MOTD_PROFILE,
            "{\"id\":\"$id\",\"enabled\":true,\"line1\":\"Welcome\",\"line2\":\"\",\"priority\":0}",
            fields("line1:string", "line2:string", "priority:integer", "playerCountMode:string", "onlinePlayers:integer", "maxPlayers:integer", "icon:string", "iconData:string", "iconHash:string"),
            "Sets server-list text and optional player-count and icon overrides. ReText formatting is supported by the runtime.");
        json(schemas, ReSyncResourceCatalog.HISTORY_TYPE_DEFINITION,
            "{\"id\":\"$id\",\"enabled\":true,\"displayName\":\"History Event\",\"description\":\"\"}",
            fields("displayName:string", "description:string"),
            "displayName requires 1 to 64 characters without control characters. description permits at most 512 characters.");
        Map<String, Object> hologram = object(CanonicalJson.parse(HologramDefinition.defaults("$id").toString()));
        Map<String, Object> hologramFields = fields("schemaVersion:integer", "offsetY:number", "viewRange:number", "refreshTicks:integer", "permission:string", "priority:integer");
        Map<String, Object> pageMode = new LinkedHashMap<>(choice("manual", "automatic"));
        pageMode.put("default", "manual");
        pageMode.put("description", "Manual keeps the selected page until a click or Flow page node changes it. Automatic advances after each page's holdTicks. Playback belongs to the attachment or world instance and is shared by its viewers");
        hologramFields.put("pageMode", pageMode);
        Map<String, Object> vector = objectSchema(fields("x:number", "y:number", "z:number"), List.of());
        Map<String, Object> transform = objectSchema(Map.of("translation", vector, "rotation", vector, "scale", vector), List.of());
        Map<String, Object> animation = objectSchema(Map.of("durationTicks", Map.of("type", "integer"), "mode", choice("once", "loop", "ping_pong"),
            "easing", choice("linear", "smooth", "step"), "frames", array(objectSchema(Map.of("tick", Map.of("type", "integer"), "transform", transform), List.of("tick")))), List.of());
        Map<String, Object> clickFields = fields("functionId:string", "target:string", "console:boolean", "inputs:object");
        clickFields.put("type", choice("function", "flow", "command", "menu", "trade", "dialog", "event"));
        clickFields.put("target", Map.of("type", "string", "description", "Resource ID for Flow, Menu, Trade or Dialog. Command text for command. Event ID for event. Function uses functionId instead, or type function with target"));
        clickFields.put("console", Map.of("type", "boolean", "default", false, "description", "Only command actions support console. Commands otherwise run as the clicking player and retain that player's permissions. Command context tokens use {player}, {hologram} or $(name)"));
        clickFields.put("inputs", Map.of("type", "object", "additionalProperties", true, "description", "Function arguments keyed by parameter UUID or name. Flow, Command and Custom Event actions receive these as context values, with original click context taking precedence. Values such as $hologram, $left_click, $player, $location and $hologram_owner resolve from the click"));
        Map<String, Object> clickAction = objectSchema(clickFields, List.of());
        clickAction.put("description", "Runs a Flow, Function or Command, opens a Menu, Trade Profile or Dialog, or emits a Custom Event. Omit unused actions. Function actions preserve the shape functionId/inputs. Declare Function inputs hologram:uuid, left_click:boolean, player:player and location:location to receive click context automatically, or use explicit $tokens. player is the clicking player, not the nametag owner. Connect hologram to the Hologram input of Hologram Properties or Hologram Action. hologram_owner is the attached entity UUID and is absent for world placements");
        Map<String, Object> interaction = objectSchema(Map.of("width", Map.of("type", "number"), "height", Map.of("type", "number"),
            "cooldownTicks", Map.of("type", "integer"), "leftClick", clickAction, "rightClick", clickAction,
            "permission", Map.of("type", "string", "default", "", "description", "Permission required by the clicking player for either click. Empty allows every player. Checked before navigation, actions or cooldown"),
            "playerOnly", Map.of("type", "boolean", "default", false, "description", "For an entity-attached nametag, only its owner UUID may click. World holograms ignore this setting"),
            "leftPage", Map.of("type", "string", "description", "Page ID, $next or $previous on left click. Empty disables navigation. Navigation runs before leftClick and enters manual playback"),
            "rightPage", Map.of("type", "string", "description", "Page ID, $next or $previous on right click. Empty disables navigation. Navigation runs before rightClick and enters manual playback")), List.of());
        interaction.put("description", "Attach to a section or an individual line to make it clickable. Entity-attached nametags require the clicking player to sneak for either click. World holograms do not require sneaking. width and height are the interaction hit area in blocks. cooldownTicks limits repeat clicks. permission requires a permission from the clicking player for both click buttons. playerOnly limits entity-attached nametags to their owner and does not limit world holograms. Sneaking, permission and ownership checks run before page navigation, actions or cooldown. leftClick and rightClick use standard action bindings. Direct page links need no Function. Function actions can branch on left_click and use hologram_action with Action set and Property page or page_mode, or Action do and Property next_page or previous_page. hologram_properties reads page, page_mode and page_state");
        interaction.put("examples", List.of(Map.of("leftPage", "$previous", "rightPage", "$next"),
            Map.of("rightClick", Map.of("functionId", "YourFunction", "inputs", Map.of("hologram", "$hologram", "left_click", "$left_click", "player", "$player", "location", "$location"))),
            Map.of("rightClick", Map.of("type", "menu", "target", "YourMenu", "inputs", Map.of()))));
        Map<String, Object> style = fields("lineWidth:integer", "backgroundColor:string", "textShadow:boolean", "seeThrough:boolean", "glow:boolean", "glowColor:string", "itemTransform:string");
        style.put("alignment", choice("left", "center", "right"));
        style.put("billboard", choice("center", "vertical", "horizontal", "fixed"));
        Map<String, Object> line = fields("id:string", "text:string", "item:string", "block:string");
        line.put("projection", choice("text_display", "entity_name", "item_entity", "item_display", "block_display"));
        line.put("transform", transform);
        line.put("animation", animation);
        line.put("textAnimation", objectSchema(Map.of("mode", choice("none", "typing", "rainbow", "scroll", "wave"),
            "frameMillis", Map.of("type", "integer"), "width", Map.of("type", "integer"), "colors", array(Map.of("type", "string")), "motion", choice("none", "bounce", "wave")), List.of()));
        line.put("interaction", interaction);
        line.put("style", objectSchema(style, List.of()));
        hologramFields.put("sections", array(objectSchema(Map.of("id", Map.of("type", "string"), "transform", transform, "animation", animation,
            "interaction", interaction, "lines", array(objectSchema(line, List.of("id")))), List.of("id", "lines"))));
        hologramFields.put("pages", array(objectSchema(Map.of("id", Map.of("type", "string"), "sections", array(Map.of("type", "string")),
            "holdTicks", Map.of("type", "integer"), "transitionTicks", Map.of("type", "integer"), "transition", choice("none", "fade", "depth", "slide")), List.of("id", "sections"))));
        hologramFields.put("fonts", array(objectSchema(Map.of("font", Map.of("type", "string"), "stamp", Map.of("type", "string"),
            "glyphs", Map.of("type", "object", "additionalProperties", objectSchema(fields("advance:number", "boldOffset:number"),
                List.of("advance", "boldOffset")))), List.of("font", "stamp", "glyphs"))));
        hologramFields.put("placements", array(objectSchema(fields("id:string", "world:string", "x:number", "y:number", "z:number", "yaw:number", "pitch:number"), List.of("id", "world", "x", "y", "z"))));
        json(schemas, ReSyncResourceCatalog.HOLOGRAM_DEFINITION, hologram, hologramFields,
            "schemaVersion is 2. Each section and line has a unique local id, transform, keyframe animation and optional standard leftClick and rightClick actions. Actions support function, flow, command, menu, trade, dialog and event types. Functions retain functionId/inputs. Other types use type/target/inputs with optional console true for commands. "
                + "Lines independently select text_display, entity_name, item_entity, item_display or block_display. Text uses ReText resources and optional inline textAnimation presets without a separate resource. textAnimation mode is none, typing, rainbow, scroll or wave, with frameMillis, width, optional hex colors and per-character bounce or wave motion. Pages assign sections and use fade, depth or slide transitions. Pages default to manual navigation. pageMode automatic enables timed rotation. Interactions may use leftPage and rightPage with a page ID, $next or $previous, alongside Functions. Function context includes hologram UUID, left_click boolean, clicking player and location. Connect hologram to the Hologram input of hologram_properties or hologram_action. Set Property page to choose a destination, set page_mode to manual or automatic, or use Action do with next_page or previous_page. Page state is shared by all viewers of that attachment or world instance. Unassigned sections remain visible on every page. "
                + "Item references accept vanilla, content:ID and provider:PROVIDER:ID. Blocks use Minecraft block data. Displays support scale, rotation and facing. Item and block projections support colored glow. "
                + "Entity name and dropped item projections require unit scale. Rotation uses degrees. Animation modes are once, loop and ping_pong, with linear, smooth or step easing. "
                + "Runtime editing uses the hologram_properties and hologram_action property families. Choose Property and Action instead of separate setter nodes. Connect the attachment or world instance UUID to Hologram, the local section id to Section ID and a line id to Object ID. Leave Object ID empty for a section. Page properties and reset_edits need no Section ID or Object ID. Click Functions should connect their hologram context UUID rather than defaulting to the clicking player. "
                + "hologram_properties supports get and has. Readable properties are object, text, item, block, projection, position, rotation, scale, transform, style, animation, text_animation, interaction, visible, edited, page, page_mode and page_state. page returns the selected destination even during a transition. page_state returns page_id, target_page_id, automatic, transitioning and transition_progress. hologram_action supports set for writable properties and do for next_page, previous_page and reset_edits. The Value input follows the selected property's type, including vectors, strings, booleans and property maps. edited and page_state are read-only. "
                + "Runtime edits affect every viewer of that instance, remain separate from this saved resource and clear on reset, detach, restart or committed definition changes. Same-definition refresh and suspension retain edits. Current page playback is preserved. The Applied output reports whether an edit was retained, including an admitted change whose rendering failed. "
                + "Setting object accepts a partial map. Objects allow text, item, block, projection, transform, style, animation, textAnimation, interaction and visible. Sections allow transform, animation, interaction and visible. Nested maps merge, arrays replace and null restores a field default. IDs, saved pages, section membership and line structure cannot change through this operation. visible is a runtime property rather than a saved field. Hidden sections hide their children and hidden objects cannot receive clicks. position, rotation and scale use vectors. Setting text preserves text projections or selects text_display and disables glow. Setting item preserves item projections or selects item_display. Setting block selects block_display. Item and block setters clear inline text animation. "
                + "For dynamic player information, use hologram_action with Section ID main, Object ID title, Action set, Property text and Value containing the new formatted text. Property object with Value {\"text\":\"Welcome {player_name}\",\"style\":{\"billboard\":\"center\"}} updates both properties atomically. Property interaction with Value {\"rightPage\":\"$next\",\"leftPage\":\"$previous\",\"permission\":\"hologram.pages\",\"playerOnly\":true} adds restricted navigation. Player Only limits nametags to their wearer and world holograms ignore it. Nametag clicks require sneaking. Action do with Property reset_edits restores the saved template without saving or detaching the instance. "
                + "Saved placements restore in loaded worlds and chunks. Permission selection attaches above players, with highest priority winning. Explicit player assignments override permission selection.");

        Map<String, Object> tradeFields = fields("displayName:string", "profession:string", "villagerType:string", "level:integer", "maxUses:integer",
            "restockTicks:integer", "lootTable:string", "offers:objects", "hooks:object");
        tradeFields.put("offers", array(tradeOffer()));
        tradeFields.put("hooks", hooks("openAction", "completeAction", "deniedAction"));
        json(schemas, ReSyncResourceCatalog.TRADE_PROFILE,
            "{\"id\":\"$id\",\"enabled\":true,\"displayName\":\"Trade Profile\",\"profession\":\"none\",\"level\":1,\"maxUses\":12,\"offers\":[],\"hooks\":{}}",
            tradeFields, "level is 1 through 5. Offers require cost and result item references. Amounts and maxUses are positive. Hooks use Function actions. Omit unused hooks instead of adding empty legacy Flow strings.");
        Map<String, Object> lootFields = fields("displayName:string", "trigger:object", "links:objects", "pools:objects", "hooks:object");
        lootFields.put("pools", array(objectSchema(Map.of("rolls", Map.of("type", "integer", "minimum", 0), "entries", array(lootEntry())), List.of("entries"))));
        lootFields.put("hooks", hooks("beforeRollAction", "afterRollAction", "deniedRollAction"));
        json(schemas, ReSyncResourceCatalog.LOOT_TABLE,
            "{\"id\":\"$id\",\"enabled\":true,\"displayName\":\"Loot Table\",\"pools\":[],\"hooks\":{}}",
            lootFields, "Each pool contains entries and non-negative rolls. Item amounts are positive, weight is non-negative and chance ranges from 0 to 100. trigger supports event, target, entity, tool and overrideDrops. Hooks use Function actions. Empty legacy beforeRollFlow, afterRollFlow and deniedRollFlow fields are not accepted by the replacement runtime.");
        Map<String, Object> npcFields = fields("displayName:string", "entityType:string", "skin:object", "ai:boolean", "gravity:boolean", "invulnerable:boolean",
            "followPlayer:boolean", "followRange:number", "dialog:string", "tradeProfile:string", "lootTable:string", "nametag:string", "equipment:object", "hooks:object");
        npcFields.put("skin", objectSchema(fields("username:string", "uuid:string", "texture:string", "signature:string"), List.of()));
        npcFields.put("equipment", objectSchema(fields("mainHand:string", "offHand:string", "helmet:string", "chestplate:string", "leggings:string", "boots:string"), List.of()));
        npcFields.put("hooks", hooks("spawnAction", "interactAction", "rightClickAction", "leftClickAction", "damageAction", "deathAction", "despawnAction"));
        json(schemas, ReSyncResourceCatalog.NPC_DEFINITION,
            "{\"id\":\"$id\",\"enabled\":true,\"displayName\":\"NPC\",\"entityType\":\"VILLAGER\",\"ai\":false,\"gravity\":true,\"invulnerable\":true,\"followPlayer\":false,\"followRange\":12,\"equipment\":{},\"hooks\":{}}",
            npcFields, "entityType is PLAYER or a spawnable entity type. PLAYER NPCs require invulnerable true and ai false. skin selects one of username, uuid or texture, with signature only alongside texture. dialog and tradeProfile are mutually exclusive interaction bindings. Equipment values are item references. nametag identifies a committed Hologram Definition. Hooks use Function actions.");

        Map<String, Object> recipeFields = fields("type:string", "output:object", "shape:strings", "keys:object", "ingredients:objects", "template:object",
            "base:object", "addition:object", "experience:number", "cookingTime:integer", "conditions:object");
        recipeFields.put("type", choice("shaped", "shapeless", "furnace", "smelting", "blasting", "smoking", "campfire", "stonecutting", "smithing_transform", "smithing_trim"));
        recipeFields.put("output", itemChoice());
        recipeFields.put("ingredients", array(itemChoice()));
        recipeFields.put("template", itemChoice());
        recipeFields.put("base", itemChoice());
        recipeFields.put("addition", itemChoice());
        json(schemas, ReSyncResourceCatalog.RECIPE_DEFINITION,
            "{\"id\":\"$id\",\"enabled\":true,\"type\":\"shapeless\",\"output\":{\"material\":\"minecraft:stone\",\"amount\":1},\"ingredients\":[{\"material\":\"minecraft:cobblestone\"}]}",
            recipeFields, "Use mutually exclusive ingredient models. Shaped recipes require shape and keys, with one to three equal-width rows of one to three characters. Shapeless and cooking recipes require a non-empty ingredients list. Smithing recipes require template, base and addition. Remove fields from the previous model when changing type. Item choices accept item references, choice lists or material/tag/content objects. Function actions replace legacy craftedFlow, cookedFlow and deniedFlow bindings.");
        Map<String, Object> dialogFields = fields("displayName:string", "type:string", "title:string", "external_title:string", "pause:boolean", "can_close_with_escape:boolean",
            "after_action:string", "columns:integer", "body:objects", "inputs:objects", "actions:objects");
        dialogFields.put("type", choice("minecraft:notice", "minecraft:confirmation", "minecraft:multi_action"));
        dialogFields.put("body", array(objectSchema(fields("type:string", "contents:string", "width:integer"), List.of("type"))));
        dialogFields.put("inputs", array(objectSchema(fields("type:string", "key:string", "label:string", "width:integer", "label_visible:boolean",
            "initial:any", "min:number", "max:number", "step:number", "max_length:integer", "multiline:boolean", "max_lines:integer", "height:integer", "options:objects"), List.of())));
        Map<String, Object> dialogAction = objectSchema(Map.of("actionMode", choice("None", "Run Function", "Run Command", "Open Dialog", "Custom Event"),
            "action", action(), "dialogId", Map.of("type", "string"), "customEventId", Map.of("type", "string")), List.of());
        dialogFields.put("actions", array(objectSchema(Map.of("label", Map.of("type", "string"), "width", Map.of("type", "integer"), "tooltip", Map.of("type", "string"), "resync", dialogAction), List.of())));
        json(schemas, ReSyncResourceCatalog.DIALOG,
            "{\"id\":\"$id\",\"enabled\":true,\"displayName\":\"Dialog\",\"type\":\"minecraft:notice\",\"title\":\"Dialog\",\"body\":[{\"type\":\"minecraft:plain_message\",\"contents\":\"Hello\",\"width\":200}],\"inputs\":[],\"actions\":[]}",
            dialogFields, "Uses the server dialog API. body, inputs and actions are arrays of objects. A plain-message body uses type minecraft:plain_message, contents and width. Inputs use type minecraft:text, minecraft:boolean, minecraft:number_range or minecraft:single_option, with key, label and type-specific values. Buttons use label and resync. For Functions set resync.actionMode to Run Function and resync.action to a functionId/inputs object. A top-level button action is legacy and is rejected by the replacement runtime. Use an empty actions array for the default Close button. columns must be positive.");
        json(schemas, ReSyncResourceCatalog.ADVANCEMENT_TREE,
            "{\"id\":\"$id\",\"enabled\":true,\"displayName\":\"Advancement Tree\",\"nodes\":{\"root\":{\"enabled\":true,\"display\":{\"title\":\"Root\",\"description\":\"\",\"icon\":\"minecraft:stone\",\"frame\":\"task\"},\"criteria\":{\"requirement\":{\"trigger\":\"impossible\"}},\"requirements\":[[\"requirement\"]]}}}",
            fields("displayName:string", "nodes:object"), "nodes maps node IDs to enabled, parent, display, criteria and requirements. Exactly one enabled root has no parent. display requires an icon and supports title, description, frame, showToast, announceToChat and hidden. frame is task, goal or challenge. criteria maps names to supported trigger objects. requirements is an array of non-empty criterion-name arrays. Parents must exist and form an acyclic tree.");

        json(schemas, ReSyncResourceCatalog.VARIABLE_DEFINITION,
            "{\"id\":\"$id\",\"name\":\"Variable\",\"description\":\"\",\"valueType\":\"string\",\"scope\":\"flow\",\"persistent\":false,\"defaultValue\":\"\"}",
            fields("name:string", "displayName:string", "description:string", "valueType:string", "type:string", "scope:string", "persistent:boolean", "defaultValue:any"),
            "valueType is a known data type, excluding any and execution. type is an alias for valueType. defaultValue must match the selected type. scope is flow, server, player, entity or network. Persistent variables require a supported value codec.");
        json(schemas, ReSyncResourceCatalog.TIMER_DEFINITION,
            "{\"id\":\"$id\",\"name\":\"Timer\",\"description\":\"\",\"scope\":\"server\",\"persistent\":false,\"defaultDuration\":0,\"defaultUnit\":\"seconds\",\"tickInterval\":0}",
            fields("name:string", "displayName:string", "description:string", "scope:string", "persistent:boolean", "defaultDuration:number", "defaultUnit:string", "tickInterval:number"),
            "defaultDuration and tickInterval are finite and non-negative. defaultUnit is ticks, seconds or minutes. scope is flow, server, player, entity or network.");
        Map<String, Object> scheduleFields = fields("name:string", "displayName:string", "description:string", "targetType:string", "targetId:string", "timingMode:string",
            "duration:number", "unit:string", "initialDelay:number", "dateTime:string", "timeZone:string", "cron:string", "scope:string", "persistent:boolean", "overlapPolicy:string",
            "existingTaskPolicy:string", "failurePolicy:string", "offlinePolicy:string", "missedRunPolicy:string", "timing:object", "target:object");
        scheduleFields.put("targetType", choice("function", "flow", "command"));
        scheduleFields.put("timingMode", choice("after_delay", "at_time", "repeating", "cron"));
        scheduleFields.put("overlapPolicy", choice("skip", "queue", "parallel", "replace"));
        scheduleFields.put("existingTaskPolicy", choice("replace", "keep", "fail"));
        scheduleFields.put("failurePolicy", choice("continue", "stop"));
        scheduleFields.put("offlinePolicy", choice("wait", "skip", "run_without_player", "cancel"));
        scheduleFields.put("missedRunPolicy", choice("run_once", "skip", "cancel"));
        json(schemas, ReSyncResourceCatalog.SCHEDULE_DEFINITION,
            "{\"id\":\"$id\",\"name\":\"Schedule\",\"description\":\"\",\"targetType\":\"function\",\"targetId\":\"$targetId\",\"timingMode\":\"after_delay\",\"duration\":1,\"unit\":\"seconds\",\"initialDelay\":0,\"timeZone\":\"UTC\",\"scope\":\"server\",\"persistent\":false,\"overlapPolicy\":\"skip\",\"existingTaskPolicy\":\"replace\",\"failurePolicy\":\"continue\",\"offlinePolicy\":\"wait\",\"missedRunPolicy\":\"run_once\"}",
            scheduleFields, "Replace $targetId with an existing resource ID matching targetType under restudio.resync. Repeating schedules require positive duration. At Time requires dateTime. Cron requires cron. Timing values are finite and non-negative, unit is ticks, seconds or minutes, and scope is flow, server, player, entity or network. Nested target and timing forms are supported but must agree with the flat declarations.");
        json(schemas, ReSyncResourceCatalog.TEXT_TEMPLATE,
            "{\"id\":\"$id\",\"kind\":\"list\",\"values\":[\"Text\"]}",
            fields("kind:string", "text:string", "mode:string", "frameMillis:integer", "width:integer", "visibleCharacters:integer", "frames:strings", "values:strings", "entries:objects", "colors:strings", "color:string", "secondaryColor:string"),
            "kind list uses values containing strings. kind map uses entries with unique key and string value fields. Animation definitions use frames, mode and frameMillis. Preserve the selected form when editing.");
        json(schemas, ReSyncResourceCatalog.MESSAGE_RULE,
            "{\"id\":\"$id\",\"enabled\":true,\"contains\":\"example\",\"action\":\"replace\",\"replacement\":\"replacement\",\"priority\":0}",
            fields("source:string", "sources:strings", "contains:string", "replacement:string", "action:string", "priority:integer", "permission:string", "players:strings", "flowPredicate:string", "flowId:string"),
            "Configures a message match and replacement or action. source and sources select message origins. Existing flowId and flowPredicate bindings require their corresponding runtime support.");
        json(schemas, ReSyncResourceCatalog.COMPONENT_BUILDER,
            "{\"id\":\"$id\",\"enabled\":true,\"name\":\"Components\",\"scope\":{\"kind\":\"item\",\"value\":\"minecraft:stick\"},\"components\":{}}",
            fields("name:string", "displayName:string", "description:string", "scope:object", "components:object"),
            "scope selects matching items using kind dynamic, item, tag or category and a value. Non-dynamic scopes require a value. components maps namespaced component IDs to values accepted for the selected material. The server's item attribute schema validates component values.");
        finish(schemas, ReSyncResourceCatalog.WORLDGEN, object(CanonicalJson.parse(WorldGenProjectSchema.document())));
        return Map.copyOf(schemas);
    }

    private static void typed(Map<String, FlowResourceAdapter.AuthoringSchema> schemas, String type, String template,
                              Map<String, Object> properties, String guidance) {
        Map<String, Object> schema = base(type, object(CanonicalJson.parse(template)), properties, guidance);
        objectProperties(schema).remove("folder");
        schema.put("additionalProperties", false);
        finish(schemas, type, schema);
    }

    private static void json(Map<String, FlowResourceAdapter.AuthoringSchema> schemas, String type, String template,
                             Map<String, Object> properties, String guidance) {
        json(schemas, type, object(CanonicalJson.parse(template)), properties, guidance);
    }

    private static void json(Map<String, FlowResourceAdapter.AuthoringSchema> schemas, String type, Map<String, Object> template,
                             Map<String, Object> properties, String guidance) {
        finish(schemas, type, base(type, template, properties, guidance));
    }

    private static Map<String, Object> base(String type, Map<String, Object> template, Map<String, Object> properties, String guidance) {
        Map<String, Object> fields = fields("id:string", "enabled:boolean", "folder:string");
        fields.putAll(properties);
        if (List.of(ReSyncResourceCatalog.VARIABLE_DEFINITION, ReSyncResourceCatalog.TIMER_DEFINITION, ReSyncResourceCatalog.SCHEDULE_DEFINITION).contains(type)) {
            fields.put("scope", choice("flow", "server", "player", "entity", "network"));
        }
        if (ReSyncResourceCatalog.TIMER_DEFINITION.equals(type)) fields.put("defaultUnit", choice("ticks", "seconds", "minutes"));
        if (ReSyncResourceCatalog.SCHEDULE_DEFINITION.equals(type)) fields.put("unit", choice("ticks", "seconds", "minutes"));
        List<String> required = switch (type) {
            case ReSyncResourceCatalog.CUSTOM_CONTENT -> List.of("id", "type", "material");
            case ReSyncResourceCatalog.HISTORY_TYPE_DEFINITION -> List.of("id", "displayName");
            case ReSyncResourceCatalog.LOOT_TABLE -> List.of("id", "pools");
            case ReSyncResourceCatalog.NPC_DEFINITION -> List.of("id", "entityType");
            case ReSyncResourceCatalog.RECIPE_DEFINITION -> List.of("id", "type", "output");
            case ReSyncResourceCatalog.DIALOG -> List.of("id", "type");
            case ReSyncResourceCatalog.ADVANCEMENT_TREE -> List.of("id", "nodes");
            default -> List.of("id");
        };
        Map<String, Object> schema = objectSchema(fields, required);
        schema.put("template", template);
        schema.put("description", guidance);
        if (ReSyncResourceCatalog.SCHEDULE_DEFINITION.equals(type)) {
            schema.put("templateInputs", Map.of("targetId", "Replace $targetId with a discovered existing Function ID, or change targetType to match a Flow or Command"));
        }
        return schema;
    }

    private static void finish(Map<String, FlowResourceAdapter.AuthoringSchema> schemas, String type, Map<String, Object> schema) {
        schema.put("resourceType", "restudio.resync/" + type);
        schema.put("defaultFolder", ReSyncResourceCatalog.defaultFolder(type));
        schema.put("placement", "Set the plan presentation path in the project root unless a folder is explicitly requested. Replace template.id with the requested ID. Keep the complete template defaults. Do not add folder to typed GUI, scoreboard, tab or custom-content documents. Preserve existing fields during edits");
        schema.put("editing", "Read the server schema, choose the template and replace declared template inputs. Use graph.plan with operation create, expectedRevision 0 and a presentation path. Validate before apply. For an existing resource, read its current document and revision, preserve unrelated fields, then plan save and validate. The durable mutation receipt identifies the original outcome");
        schemas.put(type, new FlowResourceAdapter.AuthoringSchema(ReSyncResourceCatalog.HOLOGRAM_DEFINITION.equals(type) ? 3L : ReSyncResourceCatalog.WORLDGEN.equals(type) ? 2L : ReSyncResourceCatalog.GUI.equals(type) ? 2L : 1L, CanonicalJson.canonicalize(schema)));
    }

    private static Map<String, Object> fields(String... definitions) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String definition : definitions) {
            int separator = definition.indexOf(':');
            String kind = definition.substring(separator + 1);
            Object schema = switch (kind) {
                case "strings" -> array(Map.of("type", "string"));
                case "objects" -> array(Map.of("type", "object", "additionalProperties", true));
                case "object" -> Map.of("type", "object", "additionalProperties", true);
                case "any" -> Map.of();
                default -> Map.of("type", kind);
            };
            fields.put(definition.substring(0, separator), schema);
        }
        return fields;
    }

    private static Map<String, Object> choice(String... values) {
        return Map.of("type", "string", "enum", List.of(values));
    }

    private static Map<String, Object> array(Object items) {
        return Map.of("type", "array", "items", items);
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("type", "object");
        value.put("properties", properties);
        value.put("required", required);
        value.put("additionalProperties", true);
        return value;
    }

    private static Map<String, Object> action() {
        return objectSchema(Map.of("functionId", Map.of("type", "string"), "inputs", Map.of("type", "object", "additionalProperties", true,
            "description", "Arguments keyed by Function parameter UUID or name. Context tokens such as $player resolve at execution")), List.of("functionId"));
    }

    private static Map<String, Object> hooks(String... names) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String name : names) properties.put(name, action());
        Map<String, Object> schema = objectSchema(properties, List.of());
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> itemChoice() {
        return Map.of("description", "An item reference string, a list of choices or an object with material, reference, ref, item, tag, contentId or materials. amount is positive",
            "anyOf", List.of(Map.of("type", "string"), Map.of("type", "array", "minItems", 1),
                objectSchema(fields("material:string", "reference:string", "ref:string", "item:string", "tag:string", "contentId:string", "materials:strings", "amount:integer"), List.of())));
    }

    private static Map<String, Object> tradeOffer() {
        Map<String, Object> properties = fields("cost:string", "costAmount:integer", "cost2:string", "cost2Amount:integer", "result:string",
            "resultAmount:integer", "maxUses:integer", "experience:integer", "priceMultiplier:number", "weight:number");
        return objectSchema(properties, List.of("cost", "result"));
    }

    private static Map<String, Object> lootEntry() {
        return objectSchema(fields("item:string", "amount:integer", "minAmount:integer", "maxAmount:integer", "weight:number", "chance:number", "components:object"), List.of("item"));
    }

    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException("Resource authoring document must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put((String) key, item));
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectProperties(Map<String, Object> schema) {
        return (Map<String, Object>) schema.get("properties");
    }
}
