package restudio.resync.hologram;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.resync.action.ActionBinding;
import restudio.resync.flow.canonical.CanonicalJson;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record HologramDefinition(String id, int schemaVersion, boolean enabled, List<Section> sections,
                                 List<Placement> placements, double offsetY, double viewRange, int refreshTicks,
                                 String permission, int priority, List<Page> pages, List<FontMetrics> fonts, String pageMode) {
    public static final String TYPE = "nametag_definition";
    private static final Set<String> PROJECTIONS = Set.of("text_display", "entity_name", "item_entity", "item_display", "block_display");

    public HologramDefinition(String id, int schemaVersion, boolean enabled, List<Section> sections, List<Placement> placements,
                              double offsetY, double viewRange, int refreshTicks, String permission, int priority) {
        this(id, schemaVersion, enabled, sections, placements, offsetY, viewRange, refreshTicks, permission, priority, List.of(), List.of());
    }

    public HologramDefinition(String id, int schemaVersion, boolean enabled, List<Section> sections, List<Placement> placements,
                              double offsetY, double viewRange, int refreshTicks, String permission, int priority, List<Page> pages) {
        this(id, schemaVersion, enabled, sections, placements, offsetY, viewRange, refreshTicks, permission, priority, pages, List.of());
    }

    public HologramDefinition(String id, int schemaVersion, boolean enabled, List<Section> sections, List<Placement> placements,
                              double offsetY, double viewRange, int refreshTicks, String permission, int priority, List<Page> pages, List<FontMetrics> fonts) {
        this(id, schemaVersion, enabled, sections, placements, offsetY, viewRange, refreshTicks, permission, priority, pages, fonts, "manual");
    }

    public HologramDefinition {
        Objects.requireNonNull(id, "Hologram ID is required");
        if (schemaVersion != 2) throw new IllegalArgumentException("Hologram schemaVersion must be 2");
        sections = List.copyOf(sections);
        placements = List.copyOf(placements);
        pages = List.copyOf(pages);
        fonts = List.copyOf(fonts);
        choice("page mode", pageMode, Set.of("automatic", "manual"));
        if (sections.isEmpty() || sections.size() > 16 || sections.stream().mapToInt(section -> section.lines().size()).sum() > 64) {
            throw new IllegalArgumentException("Holograms require 1 to 16 sections and at most 64 lines");
        }
        unique(sections.stream().map(Section::id).toList());
        unique(placements.stream().map(Placement::id).toList());
        unique(pages.stream().map(Page::id).toList());
        unique(fonts.stream().map(FontMetrics::font).toList());
        if (pages.size() > 16) throw new IllegalArgumentException("A hologram supports at most 16 pages");
        if (fonts.size() > 16 || fonts.stream().mapToInt(font -> font.glyphs().size()).sum() > 8192) {
            throw new IllegalArgumentException("Hologram font metrics support at most 16 fonts and 8192 glyphs");
        }
        Set<String> sectionIds = new HashSet<>(sections.stream().map(Section::id).toList());
        Set<String> assigned = new HashSet<>();
        for (Page page : pages) for (String section : page.sections()) {
            if (!sectionIds.contains(section)) throw new IllegalArgumentException("Page section does not exist: " + section);
            if (!assigned.add(section)) throw new IllegalArgumentException("A section may belong to only one page: " + section);
        }
        Set<String> pageIds = new HashSet<>(pages.stream().map(Page::id).toList());
        for (Section section : sections) {
            pageLinks(section.interaction(), pageIds);
            for (Line line : section.lines()) pageLinks(line.interaction(), pageIds);
        }
        if (placements.size() > 128) throw new IllegalArgumentException("A hologram supports at most 128 world placements");
        if (sections.stream().flatMap(section -> section.lines().stream()).mapToInt(line -> line.text().length()).sum() > 16384) {
            throw new IllegalArgumentException("Hologram text exceeds 16384 characters");
        }
        bounded("offsetY", offsetY, -64, 64);
        bounded("viewRange", viewRange, 1, 128);
        bounded("refreshTicks", refreshTicks, 1, 1200);
        permission = Objects.requireNonNull(permission, "Permission is required").trim();
        if (permission.length() > 256 || !permission.isEmpty() && !permission.matches("[A-Za-z0-9_.*:-]+")) {
            throw new IllegalArgumentException("Permission must be a permission node of up to 256 characters");
        }
        bounded("priority", priority, -1000000, 1000000);
    }

    public record Vector(double x, double y, double z) {
        public static final Vector ZERO = new Vector(0, 0, 0);
        public static final Vector ONE = new Vector(1, 1, 1);

        public Vector {
            bounded("vector x", x, -1000000, 1000000);
            bounded("vector y", y, -1000000, 1000000);
            bounded("vector z", z, -1000000, 1000000);
        }

        public Vector mix(Vector to, double amount) {
            return new Vector(x + (to.x - x) * amount, y + (to.y - y) * amount, z + (to.z - z) * amount);
        }
    }

    public record Transform(Vector translation, Vector rotation, Vector scale) {
        public static final Transform IDENTITY = new Transform(Vector.ZERO, Vector.ZERO, Vector.ONE);

        public Transform {
            Objects.requireNonNull(translation, "Translation is required");
            Objects.requireNonNull(rotation, "Rotation is required");
            Objects.requireNonNull(scale, "Scale is required");
            bounded("translation x", translation.x(), -64, 64);
            bounded("translation y", translation.y(), -64, 64);
            bounded("translation z", translation.z(), -64, 64);
            bounded("scale x", scale.x(), 0.01, 16);
            bounded("scale y", scale.y(), 0.01, 16);
            bounded("scale z", scale.z(), 0.01, 16);
        }
    }

    public record Frame(int tick, Transform transform) {
        public Frame {
            bounded("keyframe tick", tick, 0, 72000);
            Objects.requireNonNull(transform, "Keyframe transform is required");
        }
    }

    public record Animation(int durationTicks, String mode, String easing, List<Frame> frames) {
        public static final Animation NONE = new Animation(1, "once", "linear", List.of());

        public Animation {
            bounded("durationTicks", durationTicks, 1, 72000);
            choice("animation mode", mode, Set.of("once", "loop", "ping_pong"));
            choice("easing", easing, Set.of("linear", "smooth", "step"));
            frames = List.copyOf(frames);
            if (frames.size() > 64) throw new IllegalArgumentException("Animations support at most 64 keyframes");
            int previous = -1;
            for (Frame frame : frames) {
                if (frame.tick() <= previous || frame.tick() > durationTicks) {
                    throw new IllegalArgumentException("Keyframe ticks must increase and fit within durationTicks");
                }
                previous = frame.tick();
            }
        }

        public Transform at(long age) { return at((double) age); }

        public Transform at(double age) {
            if (frames.isEmpty()) return Transform.IDENTITY;
            double position = switch (mode) {
                case "loop" -> ((age % durationTicks) + durationTicks) % durationTicks;
                case "ping_pong" -> {
                    double phase = ((age % (durationTicks * 2.0)) + durationTicks * 2.0) % (durationTicks * 2.0);
                    yield phase <= durationTicks ? phase : durationTicks * 2L - phase;
                }
                default -> Math.max(0, Math.min(age, durationTicks));
            };
            Frame before = frames.getFirst();
            if (position <= before.tick()) return before.transform();
            for (Frame after : frames) {
                if (position < after.tick()) {
                    double fraction = Math.max(0, (position - before.tick()) / (double) (after.tick() - before.tick()));
                    fraction = switch (easing) {
                        case "step" -> 0;
                        case "smooth" -> fraction * fraction * (3 - 2 * fraction);
                        default -> fraction;
                    };
                    return new Transform(before.transform.translation.mix(after.transform.translation, fraction),
                        before.transform.rotation.mix(after.transform.rotation, fraction), before.transform.scale.mix(after.transform.scale, fraction));
                }
                before = after;
            }
            return before.transform();
        }
    }

    public record Action(ActionBinding binding) {
        public static final Action NONE = new Action("", Map.of());

        public Action(String functionId, Map<String, Object> inputs) {
            this("function", functionId, inputs, false);
        }

        public Action(String type, String target, Map<String, Object> inputs, boolean console) {
            this(new ActionBinding(type, target, inputs, console));
        }

        public Action {
            Objects.requireNonNull(binding, "Action binding is required");
        }

        public String type() { return binding.type(); }
        public String target() { return binding.target(); }
        public Map<String, Object> inputs() { return binding.inputs(); }
        public boolean console() { return binding.console(); }
        public String functionId() { return binding.functionId(); }
        public boolean active() { return binding.active(); }
        public JsonObject json() { return binding.json(); }
    }

    public record Interaction(double width, double height, int cooldownTicks, Action leftClick, Action rightClick, String leftPage, String rightPage,
                              String permission, boolean playerOnly) {
        public static final Interaction NONE = new Interaction(1, 0.3, 5, Action.NONE, Action.NONE);

        public Interaction(double width, double height, int cooldownTicks, Action leftClick, Action rightClick) {
            this(width, height, cooldownTicks, leftClick, rightClick, "", "", "", false);
        }

        public Interaction(double width, double height, int cooldownTicks, Action leftClick, Action rightClick, String leftPage, String rightPage) {
            this(width, height, cooldownTicks, leftClick, rightClick, leftPage, rightPage, "", false);
        }

        public Interaction {
            bounded("interaction width", width, 0.01, 16);
            bounded("interaction height", height, 0.01, 16);
            bounded("cooldownTicks", cooldownTicks, 0, 1200);
            Objects.requireNonNull(leftClick, "Left click action is required");
            Objects.requireNonNull(rightClick, "Right click action is required");
            Objects.requireNonNull(leftPage, "Left page action is required");
            Objects.requireNonNull(rightPage, "Right page action is required");
            permission = Objects.requireNonNull(permission, "Interaction permission is required").trim();
            if (permission.length() > 256 || !permission.isEmpty() && !permission.matches("[A-Za-z0-9_.*:-]+")) {
                throw new IllegalArgumentException("Interaction permission must be a permission node of up to 256 characters");
            }
            for (String page : List.of(leftPage, rightPage)) if (!page.isEmpty() && !Set.of("$next", "$previous").contains(page)) identifier(page);
        }

        public boolean active() {
            return leftClick.active() || rightClick.active() || !leftPage.isBlank() || !rightPage.isBlank();
        }
    }

    public record Style(int lineWidth, String backgroundColor, boolean textShadow, boolean seeThrough,
                        String billboard, String alignment, boolean glow, String glowColor, String itemTransform) {
        public static final Style DEFAULT = new Style(200, "#40000000", true, false, "center", "center", false, "#FFFFFF", "fixed");

        public Style {
            bounded("lineWidth", lineWidth, 1, 2048);
            if (backgroundColor == null || !backgroundColor.matches("#[0-9a-fA-F]{8}")) {
                throw new IllegalArgumentException("Background color must use #AARRGGBB");
            }
            if (glowColor == null || !glowColor.matches("#[0-9a-fA-F]{6}")) throw new IllegalArgumentException("Glow color must use #RRGGBB");
            choice("billboard", billboard, Set.of("center", "vertical", "horizontal", "fixed"));
            choice("alignment", alignment, Set.of("left", "center", "right"));
            choice("itemTransform", itemTransform, Set.of("none", "thirdperson_lefthand", "thirdperson_righthand", "firstperson_lefthand",
                "firstperson_righthand", "head", "gui", "ground", "fixed"));
        }
    }

    public record TextAnimation(String mode, int frameMillis, int width, List<String> colors, String motion) {
        public static final TextAnimation NONE = new TextAnimation("none", 80, 24, List.of());

        public TextAnimation(String mode, int frameMillis, int width, List<String> colors) {
            this(mode, frameMillis, width, colors, "none");
        }

        public TextAnimation {
            choice("text animation", mode, Set.of("none", "typing", "rainbow", "scroll", "wave"));
            choice("character motion", motion, Set.of("none", "bounce", "wave"));
            bounded("text frameMillis", frameMillis, 1, 60000);
            bounded("text width", width, 1, 512);
            colors = List.copyOf(colors);
            if (colors.size() > 32 || colors.stream().anyMatch(color -> color == null || !color.matches("#[0-9a-fA-F]{6}"))) {
                throw new IllegalArgumentException("Text animation supports up to 32 colors in #RRGGBB format");
            }
        }

        public boolean active() { return !mode.equals("none") || spatial(); }
        public boolean spatial() { return !motion.equals("none"); }

        public JsonObject template(String id, String text) {
            Map<String, Object> value = new LinkedHashMap<>(HologramDefinition.value(this));
            value.put("id", id);
            value.put("kind", "animation");
            value.put("text", text);
            if (mode.equals("scroll")) value.put("continuous", true);
            if (mode.equals("typing")) {
                value.put("holdMillis", 1200);
                value.put("gapMillis", 80);
            }
            return JsonParser.parseString(CanonicalJson.canonicalize(value)).getAsJsonObject();
        }
    }

    public record Line(String id, String projection, String text, String item, String block, Transform transform,
                       Animation animation, Style style, Interaction interaction, TextAnimation textAnimation) {
        public Line(String id, String projection, String text, String item, String block, Transform transform,
                    Animation animation, Style style, Interaction interaction) {
            this(id, projection, text, item, block, transform, animation, style, interaction, TextAnimation.NONE);
        }

        public Line {
            identifier(id);
            choice("projection", projection, PROJECTIONS);
            text = Objects.requireNonNull(text, "Text is required");
            item = Objects.requireNonNull(item, "Item reference is required");
            block = Objects.requireNonNull(block, "Block data is required");
            if (text.length() > 4096 || item.length() > 256 || block.length() > 4096) throw new IllegalArgumentException("Hologram line content is too long");
            if (projection.startsWith("item_") && item.isBlank()) throw new IllegalArgumentException("Item projections require an item reference");
            if (projection.equals("block_display") && block.isBlank()) throw new IllegalArgumentException("Block displays require block data");
            Objects.requireNonNull(transform, "Line transform is required");
            Objects.requireNonNull(animation, "Line animation is required");
            Objects.requireNonNull(style, "Line style is required");
            Objects.requireNonNull(interaction, "Line interaction is required");
            Objects.requireNonNull(textAnimation, "Text animation is required");
            if (textAnimation.spatial() && !projection.equals("text_display")) throw new IllegalArgumentException("Character motion requires a text display");
            if (Set.of("item_entity", "entity_name").contains(projection)
                && (!transform.rotation().equals(Vector.ZERO) || animation.frames().stream().anyMatch(frame -> !frame.transform().rotation().equals(Vector.ZERO)))) {
                throw new IllegalArgumentException("Text and item rotation require a display projection");
            }
            if (Set.of("item_entity", "entity_name").contains(projection) && !style.glowColor().equalsIgnoreCase("#FFFFFF")) {
                throw new IllegalArgumentException("Colored glow requires a display projection");
            }
            if (Set.of("item_entity", "entity_name").contains(projection)
                && (!transform.scale().equals(Vector.ONE) || animation.frames().stream().anyMatch(frame -> !frame.transform().scale().equals(Vector.ONE)))) {
                throw new IllegalArgumentException("Scale requires a display projection");
            }
        }
    }

    public record Section(String id, Transform transform, Animation animation, Interaction interaction, List<Line> lines) {
        public Section {
            identifier(id);
            Objects.requireNonNull(transform, "Section transform is required");
            Objects.requireNonNull(animation, "Section animation is required");
            Objects.requireNonNull(interaction, "Section interaction is required");
            lines = List.copyOf(lines);
            if (lines.isEmpty() || lines.size() > 64) throw new IllegalArgumentException("Sections require 1 to 64 lines");
            unique(lines.stream().map(Line::id).toList());
            if (lines.stream().anyMatch(line -> Set.of("item_entity", "entity_name").contains(line.projection()))
                && (!transform.scale().equals(Vector.ONE) || animation.frames().stream().anyMatch(frame -> !frame.transform().scale().equals(Vector.ONE)))) {
                throw new IllegalArgumentException("Section scale requires display projections");
            }
        }
    }

    public record Placement(String id, String world, double x, double y, double z, float yaw, float pitch) {
        public Placement {
            identifier(id);
            if (world == null || world.isBlank() || world.length() > 256) throw new IllegalArgumentException("World is required");
            bounded("x", x, -30000000, 30000000);
            bounded("y", y, -2048, 2048);
            bounded("z", z, -30000000, 30000000);
            bounded("yaw", yaw, -360, 360);
            bounded("pitch", pitch, -90, 90);
        }

        public UUID instanceId(String definitionId) {
            return UUID.nameUUIDFromBytes(("resync:hologram:" + definitionId + ':' + id).getBytes(StandardCharsets.UTF_8));
        }
    }

    public record Page(String id, List<String> sections, int holdTicks, int transitionTicks, String transition) {
        public Page {
            identifier(id);
            sections = List.copyOf(sections);
            if (sections.size() > 16) throw new IllegalArgumentException("A page supports at most 16 sections");
            sections.forEach(HologramDefinition::identifier);
            unique(sections);
            bounded("page holdTicks", holdTicks, 1, 72000);
            bounded("page transitionTicks", transitionTicks, 0, 1200);
            choice("page transition", transition, Set.of("none", "fade", "depth", "slide"));
        }
    }

    public record GlyphAdvance(double advance, double boldOffset) {
        public GlyphAdvance {
            bounded("glyph advance", advance, -4096, 4096);
            bounded("glyph boldOffset", boldOffset, 0, 32);
        }
    }

    public record FontMetrics(String font, String stamp, Map<Integer, GlyphAdvance> glyphs) {
        public FontMetrics {
            if (font == null || font.length() > 256 || !font.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")) {
                throw new IllegalArgumentException("Font metrics require a namespaced font ID");
            }
            if (stamp == null || stamp.length() > 256) throw new IllegalArgumentException("Font metrics stamp exceeds 256 characters");
            glyphs = Map.copyOf(glyphs);
            if (glyphs.size() > 4096 || glyphs.keySet().stream().anyMatch(point -> !Character.isValidCodePoint(point))) {
                throw new IllegalArgumentException("Font metrics require at most 4096 valid Unicode glyphs");
            }
        }
    }

    public static HologramDefinition from(JsonObject value) {
        Objects.requireNonNull(value, "Hologram Definition is required");
        if (integer(value, "schemaVersion", 2) != 2) throw new IllegalArgumentException("Hologram data requires the versioned hologram data fix");
        List<Section> sections = new ArrayList<>();
        for (JsonElement element : array(value, "sections")) {
            sections.add(section(element.getAsJsonObject()));
        }
        List<Placement> placements = new ArrayList<>();
        for (JsonElement element : array(value, "placements")) {
            JsonObject place = element.getAsJsonObject();
            placements.add(new Placement(text(place, "id", ""), text(place, "world", ""), number(place, "x", 0), number(place, "y", 0),
                number(place, "z", 0), (float) number(place, "yaw", 0), (float) number(place, "pitch", 0)));
        }
        List<Page> pages = new ArrayList<>();
        List<JsonElement> pageValues = array(value, "pages");
        if (pageValues.size() > 16) throw new IllegalArgumentException("A hologram supports at most 16 pages");
        for (JsonElement element : pageValues) {
            JsonObject page = element.getAsJsonObject();
            List<String> members = new ArrayList<>();
            for (JsonElement section : array(page, "sections")) {
                if (!section.isJsonPrimitive() || !section.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Page sections must contain section IDs");
                members.add(section.getAsString());
            }
            pages.add(new Page(text(page, "id", ""), members, integer(page, "holdTicks", 80), integer(page, "transitionTicks", 12), text(page, "transition", "depth")));
        }
        List<FontMetrics> fonts = new ArrayList<>();
        List<JsonElement> fontValues = array(value, "fonts");
        if (fontValues.size() > 16) throw new IllegalArgumentException("Hologram font metrics support at most 16 fonts");
        int glyphCount = 0;
        for (JsonElement element : fontValues) {
            JsonObject font = element.getAsJsonObject();
            Map<Integer, GlyphAdvance> glyphs = new LinkedHashMap<>();
            JsonObject glyphValues = object(font, "glyphs");
            glyphCount += glyphValues.size();
            if (glyphValues.size() > 4096 || glyphCount > 8192) throw new IllegalArgumentException("Hologram font metrics exceed the glyph limit");
            for (Map.Entry<String, JsonElement> entry : glyphValues.entrySet()) {
                int point;
                try { point = Integer.parseInt(entry.getKey()); }
                catch (NumberFormatException failure) { throw new IllegalArgumentException("Font glyph keys must be Unicode codepoints", failure); }
                JsonObject glyph = entry.getValue().getAsJsonObject();
                if (!glyph.has("advance") || !glyph.has("boldOffset")) throw new IllegalArgumentException("Captured glyph advance and boldOffset are required");
                GlyphAdvance metrics = new GlyphAdvance(number(glyph, "advance", 0), number(glyph, "boldOffset", 0));
                if (glyphs.putIfAbsent(point, metrics) != null) throw new IllegalArgumentException("Font glyph codepoints must be unique");
            }
            fonts.add(new FontMetrics(text(font, "font", ""), text(font, "stamp", ""), glyphs));
        }
        return new HologramDefinition(text(value, "id", ""), 2, bool(value, "enabled", true), sections, placements,
            number(value, "offsetY", 0.3), number(value, "viewRange", 32), integer(value, "refreshTicks", 10),
            text(value, "permission", ""), integer(value, "priority", 0), pages, fonts, text(value, "pageMode", "manual"));
    }

    public static JsonObject defaults(String id) {
        Line line = new Line("name", "text_display", "<white>{entity_name}</white>", "", "", Transform.IDENTITY, Animation.NONE, Style.DEFAULT, Interaction.NONE);
        return new HologramDefinition(id, 2, true, List.of(new Section("main", Transform.IDENTITY, Animation.NONE, Interaction.NONE, List.of(line))),
            List.of(), 0.3, 32, 10, "", 0).json();
    }

    public JsonObject json() {
        return JsonParser.parseString(CanonicalJson.canonicalize(value())).getAsJsonObject();
    }

    public static Section section(JsonObject value) {
        List<Line> lines = array(value, "lines").stream().map(JsonElement::getAsJsonObject).map(HologramDefinition::line).toList();
        return new Section(text(value, "id", ""), transform(object(value, "transform")), animation(object(value, "animation")), interaction(object(value, "interaction")), lines);
    }

    public static Line line(JsonObject value) {
        return new Line(text(value, "id", ""), text(value, "projection", "text_display"), text(value, "text", ""),
            text(value, "item", ""), text(value, "block", ""), transform(object(value, "transform")), animation(object(value, "animation")),
            style(object(value, "style")), interaction(object(value, "interaction")), textAnimation(object(value, "textAnimation")));
    }

    public Map<String, Object> value() {
        Map<String, Object> result = new LinkedHashMap<>(Map.ofEntries(Map.entry("id", id), Map.entry("schemaVersion", schemaVersion), Map.entry("enabled", enabled),
            Map.entry("sections", sections.stream().map(HologramDefinition::value).toList()),
            Map.entry("placements", placements.stream().map(place -> Map.<String, Object>of("id", place.id(), "world", place.world(),
                "x", place.x(), "y", place.y(), "z", place.z(), "yaw", place.yaw(), "pitch", place.pitch())).toList()),
            Map.entry("offsetY", offsetY), Map.entry("viewRange", viewRange), Map.entry("refreshTicks", refreshTicks),
            Map.entry("permission", permission), Map.entry("priority", priority)));
        if (!pages.isEmpty()) result.put("pages", pages.stream().map(HologramDefinition::value).toList());
        if (!pageMode.equals("manual")) result.put("pageMode", pageMode);
        if (!fonts.isEmpty()) result.put("fonts", fonts.stream().map(HologramDefinition::value).toList());
        return Collections.unmodifiableMap(result);
    }

    public static HologramDefinition fromValue(Object value) {
        if (value instanceof HologramDefinition definition) return definition;
        if (!(value instanceof Map<?, ?> map) || !map.keySet().containsAll(Set.of("id", "schemaVersion", "sections"))) {
            throw new IllegalArgumentException("Hologram Definition requires its typed value");
        }
        return from(JsonParser.parseString(CanonicalJson.canonicalize(map)).getAsJsonObject());
    }

    public static Map<String, Object> value(Section section) {
        return Map.of("id", section.id(), "transform", value(section.transform()), "animation", value(section.animation()),
            "interaction", value(section.interaction()), "lines", section.lines().stream().map(HologramDefinition::value).toList());
    }

    public static Map<String, Object> value(Line line) {
        Style style = line.style();
        Map<String, Object> result = new LinkedHashMap<>(Map.of("id", line.id(), "projection", line.projection(), "text", line.text(), "item", line.item(), "block", line.block(),
            "transform", value(line.transform()), "animation", value(line.animation()), "interaction", value(line.interaction()),
            "style", Map.of("lineWidth", style.lineWidth(), "backgroundColor", style.backgroundColor(), "textShadow", style.textShadow(),
                "seeThrough", style.seeThrough(), "billboard", style.billboard(), "alignment", style.alignment(), "glow", style.glow(),
                "glowColor", style.glowColor(), "itemTransform", style.itemTransform())));
        if (line.textAnimation().active()) result.put("textAnimation", value(line.textAnimation()));
        return Collections.unmodifiableMap(result);
    }

    public static Map<String, Object> value(TextAnimation animation) {
        Map<String, Object> result = new LinkedHashMap<>(Map.of("mode", animation.mode(), "frameMillis", animation.frameMillis(), "width", animation.width(), "colors", animation.colors()));
        if (animation.spatial()) result.put("motion", animation.motion());
        return Collections.unmodifiableMap(result);
    }

    public static Map<String, Object> value(Page page) {
        return Map.of("id", page.id(), "sections", page.sections(), "holdTicks", page.holdTicks(), "transitionTicks", page.transitionTicks(), "transition", page.transition());
    }

    public static Map<String, Object> value(FontMetrics font) {
        Map<String, Object> glyphs = new LinkedHashMap<>();
        font.glyphs().forEach((point, value) -> glyphs.put(Integer.toString(point), Map.of("advance", value.advance(), "boldOffset", value.boldOffset())));
        return Map.of("font", font.font(), "stamp", font.stamp(), "glyphs", Collections.unmodifiableMap(glyphs));
    }

    public static TextAnimation textAnimation(JsonObject value) {
        List<String> colors = new ArrayList<>();
        for (JsonElement color : array(value, "colors")) colors.add(color.getAsString());
        return new TextAnimation(text(value, "mode", "none"), integer(value, "frameMillis", 80), integer(value, "width", 24), colors, text(value, "motion", "none"));
    }

    private static Map<String, Object> value(Transform transform) {
        return Map.of("translation", value(transform.translation()), "rotation", value(transform.rotation()), "scale", value(transform.scale()));
    }

    private static Map<String, Object> value(Vector vector) {
        return Map.of("x", vector.x(), "y", vector.y(), "z", vector.z());
    }

    public static Map<String, Object> value(Animation animation) {
        return Map.of("durationTicks", animation.durationTicks(), "mode", animation.mode(), "easing", animation.easing(),
            "frames", animation.frames().stream().map(frame -> Map.of("tick", frame.tick(), "transform", value(frame.transform()))).toList());
    }

    private static Map<String, Object> value(Interaction interaction) {
        Map<String, Object> value = new LinkedHashMap<>(Map.of("width", interaction.width(), "height", interaction.height(), "cooldownTicks", interaction.cooldownTicks(),
            "leftClick", interaction.leftClick().binding().value(), "rightClick", interaction.rightClick().binding().value(),
            "permission", interaction.permission(), "playerOnly", interaction.playerOnly()));
        if (!interaction.leftPage().isEmpty()) value.put("leftPage", interaction.leftPage());
        if (!interaction.rightPage().isEmpty()) value.put("rightPage", interaction.rightPage());
        return Collections.unmodifiableMap(value);
    }

    private static void pageLinks(Interaction interaction, Set<String> pages) {
        for (String page : List.of(interaction.leftPage(), interaction.rightPage())) {
            if (page.isEmpty()) continue;
            if (pages.isEmpty() || !Set.of("$next", "$previous").contains(page) && !pages.contains(page)) {
                throw new IllegalArgumentException("Click page does not exist: " + page);
            }
        }
    }

    private static Transform transform(JsonObject value) {
        return new Transform(vector(object(value, "translation"), Vector.ZERO), vector(object(value, "rotation"), Vector.ZERO), vector(object(value, "scale"), Vector.ONE));
    }

    private static Vector vector(JsonObject value, Vector fallback) {
        return new Vector(number(value, "x", fallback.x()), number(value, "y", fallback.y()), number(value, "z", fallback.z()));
    }

    public static Animation animation(JsonObject value) {
        List<Frame> frames = new ArrayList<>();
        for (JsonElement frame : array(value, "frames")) {
            JsonObject entry = frame.getAsJsonObject();
            frames.add(new Frame(integer(entry, "tick", 0), transform(object(entry, "transform"))));
        }
        return new Animation(integer(value, "durationTicks", 20), text(value, "mode", "loop"), text(value, "easing", "linear"), frames);
    }

    private static Style style(JsonObject value) {
        return new Style(integer(value, "lineWidth", 200), text(value, "backgroundColor", "#40000000"), bool(value, "textShadow", true),
            bool(value, "seeThrough", false), text(value, "billboard", "center"), text(value, "alignment", "center"), bool(value, "glow", false),
            text(value, "glowColor", "#FFFFFF"), text(value, "itemTransform", "fixed"));
    }

    private static Interaction interaction(JsonObject value) {
        return new Interaction(number(value, "width", 1), number(value, "height", 0.3), integer(value, "cooldownTicks", 5),
            action(object(value, "leftClick")), action(object(value, "rightClick")), text(value, "leftPage", ""), text(value, "rightPage", ""),
            text(value, "permission", ""), bool(value, "playerOnly", false));
    }

    private static Action action(JsonObject value) {
        return new Action(ActionBinding.from(value));
    }

    private static List<JsonElement> array(JsonObject value, String key) {
        if (!value.has(key)) return List.of();
        if (!value.get(key).isJsonArray()) throw new IllegalArgumentException(key + " must be an array");
        return value.getAsJsonArray(key).asList();
    }

    private static JsonObject object(JsonObject value, String key) {
        if (!value.has(key)) return new JsonObject();
        if (!value.get(key).isJsonObject()) throw new IllegalArgumentException(key + " must be an object");
        return value.getAsJsonObject(key);
    }

    private static String text(JsonObject value, String key, String fallback) {
        if (!value.has(key)) return fallback;
        JsonElement element = value.get(key);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) throw new IllegalArgumentException(key + " must be text");
        return element.getAsString();
    }

    private static double number(JsonObject value, String key, double fallback) {
        if (!value.has(key)) return fallback;
        JsonElement element = value.get(key);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber() || !Double.isFinite(element.getAsDouble())) {
            throw new IllegalArgumentException(key + " must be a finite number");
        }
        return element.getAsDouble();
    }

    private static int integer(JsonObject value, String key, int fallback) {
        if (!value.has(key)) return fallback;
        number(value, key, fallback);
        return value.get(key).getAsBigDecimal().intValueExact();
    }

    private static boolean bool(JsonObject value, String key, boolean fallback) {
        if (!value.has(key)) return fallback;
        JsonElement element = value.get(key);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException(key + " must be a boolean");
        return element.getAsBoolean();
    }

    private static void identifier(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_.-]{1,64}")) throw new IllegalArgumentException("Section, line and placement IDs require 1 to 64 letters, digits, dots, underscores or hyphens");
    }

    private static void unique(List<String> ids) {
        if (new HashSet<>(ids).size() != ids.size()) throw new IllegalArgumentException("Hologram IDs must be unique within their owner");
    }

    private static void choice(String field, String value, Set<String> values) {
        if (!values.contains(value)) throw new IllegalArgumentException("Invalid " + field + ": " + value);
    }

    private static void bounded(String field, double value, double minimum, double maximum) {
        if (!Double.isFinite(value) || value < minimum || value > maximum) throw new IllegalArgumentException(field + " must be between " + minimum + " and " + maximum);
    }
}
