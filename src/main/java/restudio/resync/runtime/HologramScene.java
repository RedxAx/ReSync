package restudio.resync.runtime;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.format.Style;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Transformation;
import org.joml.Matrix4f;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import restudio.resync.customcontent.CustomContentService;
import restudio.resync.hologram.HologramDefinition.Action;
import restudio.resync.hologram.HologramDefinition.Line;
import restudio.resync.hologram.HologramDefinition.Section;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.hologram.HologramPose;
import restudio.resync.hologram.HologramGlyphLayout;
import restudio.resync.hologram.HologramGlyphMotion;
import restudio.resync.hologram.HologramDefinition.FontMetrics;
import restudio.resync.hologram.HologramDefinition.GlyphAdvance;
import restudio.resync.hologram.HologramPages;
import restudio.resync.hologram.HologramDefinition.Transform;

import java.util.ArrayList;
import java.text.Bidi;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

final class HologramScene {
    private final JavaPlugin plugin;
    private final Function<String, ItemStack> items;
    private final TextDisplay anchor;
    private HologramDefinition definition;
    private final boolean attached;
    private final Consumer<Entity> owner;
    private final BooleanSupplier capacity;
    private final Map<String, FontMetrics> fonts = new HashMap<>();
    private HologramPose poses;
    private final HologramPages pages;
    private final Map<UUID, Boolean> visible = new HashMap<>();
    private final Map<UUID, Matrix4f> transforms = new HashMap<>();
    private final Map<String, SectionPose> sections = new HashMap<>();
    private final List<Row> rows = new ArrayList<>();
    private final List<Hit> hits = new ArrayList<>();
    private final List<Entity> entities = new ArrayList<>();
    private final Map<UUID, Player> viewers = new HashMap<>();
    private List<Integer> displayIds = List.of();
    private CustomContentService.ItemRevision itemRevision;
    private Set<String> hidden = Set.of();
    private final Matrix4f placementRotation = new Matrix4f();
    private float placementYaw = Float.NaN, placementPitch = Float.NaN;

    HologramScene(JavaPlugin plugin, Function<String, ItemStack> items, TextDisplay anchor, HologramDefinition definition, HologramPages pages, boolean attached, Consumer<Entity> owner, BooleanSupplier capacity) {
        this.plugin = plugin;
        this.items = items;
        this.anchor = anchor;
        this.definition = definition;
        this.attached = attached;
        this.owner = owner;
        this.capacity = capacity;
        for (FontMetrics font : definition.fonts()) fonts.put(font.font(), font);
        poses = new HologramPose(definition);
        this.pages = Objects.requireNonNull(pages);
    }

    void spawn() {
        for (Section section : definition.sections()) {
            if (section.interaction().active()) hit(section, null, section.interaction());
            for (Line line : section.lines()) {
                Entity entity = switch (line.projection()) {
                    case "text_display" -> spawn(TextDisplay.class, display -> configureText(display, line.style()));
                    case "entity_name" -> spawn(ArmorStand.class, stand -> {
                        stand.setVisible(false);
                        stand.setMarker(true);
                        stand.setSmall(true);
                        stand.setCustomNameVisible(true);
                    });
                    case "item_entity" -> spawn(Item.class, item -> {
                        item.setItemStack(stack(line.item()));
                        item.setCanPlayerPickup(false);
                        item.setCanMobPickup(false);
                        item.setPickupDelay(Integer.MAX_VALUE);
                        item.setUnlimitedLifetime(true);
                    });
                    case "item_display" -> spawn(ItemDisplay.class, display -> {
                        display.setItemStack(stack(line.item()));
                        display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.valueOf(line.style().itemTransform().toUpperCase(Locale.ROOT)));
                    });
                    case "block_display" -> spawn(BlockDisplay.class, display -> display.setBlock(Bukkit.createBlockData(line.block())));
                    default -> throw new IllegalArgumentException("Unsupported hologram projection " + line.projection());
                };
                boolean text = entity instanceof TextDisplay || entity instanceof ArmorStand;
                entity.setGlowing(!text && line.style().glow());
                if (entity instanceof Display display) {
                    display.setBillboard(Display.Billboard.valueOf(line.style().billboard().toUpperCase(Locale.ROOT)));
                    display.setViewRange((float) (definition.viewRange() / 64));
                    if (!text) display.setGlowColorOverride(Color.fromRGB(Integer.parseInt(line.style().glowColor().substring(1), 16)));
                    display.setInterpolationDuration(1);
                    display.setInterpolationDelay(0);
                    display.setTeleportDuration(attached ? 0 : 1);
                    if (attached && !anchor.addPassenger(display)) throw new IllegalStateException("The server rejected a hologram display mount");
                }
                Row row = new Row(section, line, entity);
                rows.add(row);
                if (line.interaction().active()) hit(section, row, line.interaction());
            }
        }
        displayIds = entities.stream().filter(Display.class::isInstance).map(Entity::getEntityId).toList();
    }

    boolean compatible(HologramDefinition next) {
        if (definition == next) return true;
        if (definition.sections().size() != next.sections().size()) return false;
        for (int section = 0; section < next.sections().size(); section++) {
            Section before = definition.sections().get(section), after = next.sections().get(section);
            if (!before.id().equals(after.id()) || before.lines().size() != after.lines().size()
                || before.interaction().active() != after.interaction().active()) return false;
            for (int line = 0; line < after.lines().size(); line++) {
                Line old = before.lines().get(line), value = after.lines().get(line);
                if (!old.id().equals(value.id()) || !old.projection().equals(value.projection()) || old.interaction().active() != value.interaction().active()) return false;
            }
        }
        return true;
    }

    void definition(HologramDefinition next, Set<String> hidden) {
        this.hidden = hidden;
        if (definition == next) return;
        if (!compatible(next)) throw new IllegalArgumentException("Hologram scene structure changed");
        Map<String, Section> nextSections = new HashMap<>();
        for (Section section : next.sections()) nextSections.put(section.id(), section);
        for (Row row : rows) {
            Section section = nextSections.get(row.section.id());
            Line line = section.lines().stream().filter(value -> value.id().equals(row.line.id())).findFirst().orElseThrow();
            Line previous = row.line;
            row.section = section;
            row.line = line;
            row.animatedText = line.textAnimation().active() || line.text().toLowerCase(Locale.ROOT).contains("%resync_animation");
            row.basePose = null;
            row.pose = null;
            row.poseVersion = Long.MIN_VALUE;
            if (!previous.text().equals(line.text()) || !previous.textAnimation().equals(line.textAnimation()) || !previous.style().equals(line.style())) {
                row.shown = null;
                row.motionReady = false;
                row.motionError = "";
                row.glyphMetrics = null;
                row.glyphLayout = null;
            }
            if (!previous.style().equals(line.style())) {
                if (row.entity instanceof TextDisplay display) configureTextStyle(display, line.style());
                for (TextDisplay glyph : row.glyphs) {
                    configureTextStyle(glyph, line.style());
                    glyph.setBackgroundColor(Color.fromARGB(0));
                    glyph.setAlignment(TextDisplay.TextAlignment.CENTER);
                    glyph.setLineWidth(Integer.MAX_VALUE);
                    glyph.setBillboard(Display.Billboard.valueOf(line.style().billboard().toUpperCase(Locale.ROOT)));
                }
                boolean text = row.entity instanceof TextDisplay || row.entity instanceof ArmorStand;
                row.entity.setGlowing(!text && line.style().glow());
                if (row.entity instanceof Display display) {
                    display.setBillboard(Display.Billboard.valueOf(line.style().billboard().toUpperCase(Locale.ROOT)));
                    if (!text) display.setGlowColorOverride(Color.fromRGB(Integer.parseInt(line.style().glowColor().substring(1), 16)));
                    if (display instanceof ItemDisplay item) item.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.valueOf(line.style().itemTransform().toUpperCase(Locale.ROOT)));
                }
            }
            if (!previous.item().equals(line.item())) {
                if (row.entity instanceof ItemDisplay display) display.setItemStack(stack(line.item()));
                if (row.entity instanceof Item item) item.setItemStack(stack(line.item()));
            }
            if (!previous.block().equals(line.block()) && row.entity instanceof BlockDisplay display) display.setBlock(Bukkit.createBlockData(line.block()));
        }
        for (int index = 0; index < hits.size(); index++) {
            Hit previous = hits.get(index);
            Section section = nextSections.get(previous.section.id());
            HologramDefinition.Interaction settings = previous.row == null ? section.interaction() : previous.row.line.interaction();
            hits.set(index, new Hit(section, previous.row, settings, previous.entity, previous.cooldowns));
        }
        definition = next;
        poses = new HologramPose(next);
        sections.clear();
    }

    private boolean visible(Section section, Row row) {
        return !hidden.contains(section.id() + '/') && (row == null || !hidden.contains(section.id() + '/' + row.line.id()));
    }

    private <T extends Entity> T spawn(Class<T> type, Consumer<T> configure) {
        if (!capacity.getAsBoolean()) throw new IllegalArgumentException("The server hologram entity limit is reached");
        T spawned = anchor.getWorld().spawn(anchor.getLocation(), type, entity -> {
            entities.add(entity);
            owner.accept(entity);
            visible.put(entity.getUniqueId(), true);
            entity.setPersistent(false);
            entity.setGravity(false);
            entity.setInvulnerable(!(entity instanceof Interaction));
            entity.setSilent(true);
            entity.setVisibleByDefault(false);
            configure.accept(entity);
        });
        for (Player player : viewers.values()) player.showEntity(plugin, spawned);
        if (spawned instanceof Display) displayIds = entities.stream().filter(Display.class::isInstance).map(Entity::getEntityId).toList();
        return spawned;
    }

    private void hit(Section section, Row row, HologramDefinition.Interaction settings) {
        Interaction entity = spawn(Interaction.class, interaction -> {
            interaction.setInteractionWidth((float) settings.width());
            interaction.setInteractionHeight((float) settings.height());
            interaction.setResponsive(true);
        });
        hits.add(new Hit(section, row, settings, entity));
    }

    void update(Location origin, long age, long pageAge, boolean refresh, CustomContentService.ItemRevision revision, BiFunction<String, String, Component> render) {
        if (revision == null && rows.stream().anyMatch(row -> row.entity instanceof Item || row.entity instanceof ItemDisplay)) {
            throw new IllegalStateException("Hologram item definitions are refreshing");
        }
        boolean itemsChanged = !Objects.equals(itemRevision, revision);
        if (itemsChanged) {
            itemRevision = revision;
        }
        float yaw = attached ? 0 : origin.getYaw(), pitch = attached ? 0 : origin.getPitch();
        if (placementYaw != yaw || placementPitch != pitch) {
            placementYaw = yaw;
            placementPitch = pitch;
            placementRotation.rotationY((float) -Math.toRadians(yaw)).rotateX((float) Math.toRadians(pitch));
        }
        poses.update(age, 0, 0);
        pages.update(pageAge);
        for (Row row : rows) {
            if (!row.entity.isValid()) throw new IllegalStateException("A hologram line is no longer available");
            if (itemsChanged) {
                if (row.entity instanceof ItemDisplay display) display.setItemStack(stack(row.line.item()));
                if (row.entity instanceof Item item) item.setItemStack(stack(row.line.item()));
            }
            if (refresh || row.animatedText) {
                if (row.entity instanceof TextDisplay || row.entity instanceof ArmorStand) {
                    Component component = render.apply(row.section.id() + '/' + row.line.id(), row.line.text());
                    if (!component.equals(row.shown)) {
                        if (row.entity instanceof TextDisplay display) display.text(component);
                        else row.entity.customName(component);
                        row.shown = component;
                        if (row.line.textAnimation().spatial() && row.entity instanceof TextDisplay) glyphs(row, component);
                    }
                }
            }
            HologramPages.State page = pages.section(row.section.id());
            HologramPose.Projection projected = poses.project(row.section.id(), row.line.id(), page, !attached && row.entity instanceof Display);
            HologramPose.Frame frame = projected.content();
            row.anchor = projected.anchor();
            boolean shown = visible(row.section, row);
            boolean moved = row.basePose == null || row.poseVersion != frame.version();
            if (moved) {
                row.basePose = new Matrix4f().set(frame.matrix());
                row.poseVersion = frame.version();
            }
            Matrix4f pose = row.pose;
            if (moved || pose == null || !page.equals(row.page) || shown != row.objectVisible) {
                pose = new Matrix4f(row.basePose);
                if (row.entity instanceof Display && !(row.entity instanceof TextDisplay)) pose.scale((float) page.opacity());
                else if (row.entity instanceof Display && !page.active()) pose.scale(0);
                if (!shown && row.entity instanceof Display) pose.scale(0);
            }
            row.objectVisible = shown;
            show(row.entity, shown && (row.entity instanceof Display ? page.active() : page.active() && page.opacity() >= 0.5));
            if (row.entity instanceof TextDisplay text) {
                byte opacity = (byte) Math.round(page.opacity() * (!shown || row.motionReady ? 0 : 255));
                if (text.getTextOpacity() != opacity) text.setTextOpacity(opacity);
                int background = (int) Long.parseLong(row.line.style().backgroundColor().substring(1), 16);
                int faded = (background & 0x00FFFFFF) | Math.round((background >>> 24) * (float) page.opacity() * (shown ? 1 : 0)) << 24;
                if (text.getBackgroundColor() == null || text.getBackgroundColor().asARGB() != faded) text.setBackgroundColor(Color.fromARGB(faded));
            }
            row.page = page;
            if (row.entity instanceof Display display) {
                if (!pose.equals(row.pose)) {
                    display.setInterpolationDelay(0);
                    Matrix4f transform = new Matrix4f(pose);
                    if (attached) transform.m31(transform.m31() + (float) definition.offsetY());
                    transform(display, transform);
                }
                if (!attached) move(row.entity, origin, row.anchor.x(), row.anchor.y(), row.anchor.z());
            } else move(row.entity, origin, pose);
            row.pose = pose;
            if (!row.glyphs.isEmpty()) animateGlyphs(row, origin, age, page);
        }
        for (Hit hit : hits) {
            if (!hit.entity.isValid()) throw new IllegalStateException("A hologram interaction is no longer available");
            HologramPages.State page = pages.section(hit.section.id());
            HologramPose.Frame section = poses.project(hit.section.id(), "", page, false).content();
            SectionPose prepared = sections.get(hit.section.id());
            if (prepared == null || prepared.version != section.version() || !prepared.page.equals(page)) {
                prepared = new SectionPose(section.version(), new Matrix4f().set(section.matrix()), page);
                sections.put(hit.section.id(), prepared);
            }
            Matrix4f pose = hit.row == null ? prepared.matrix : hit.row.pose;
            show(hit.entity, visible(hit.section, hit.row) && page.active() && page.opacity() >= 0.5);
            if (!attached && hit.row != null && hit.row.entity instanceof Display) {
                move(hit.entity, origin, hit.row.anchor.x(), hit.row.anchor.y(), hit.row.anchor.z());
            } else move(hit.entity, origin, pose);
            Vector3f scale = pose.getScale(new Vector3f());
            float width = (float) Math.min(64, hit.settings.width() * Math.max(scale.x, scale.z));
            float height = (float) Math.min(64, hit.settings.height() * scale.y);
            if (hit.entity.getInteractionWidth() != width) hit.entity.setInteractionWidth(width);
            if (hit.entity.getInteractionHeight() != height) hit.entity.setInteractionHeight(height);
        }
    }

    private void glyphs(Row row, Component text) {
        row.motionReady = false;
        row.runs = List.of();
        try {
            List<GlyphValue> values = new ArrayList<>();
            flatten(text, Style.empty(), values);
            List<HologramGlyphLayout.Glyph> metrics = values.stream().map(GlyphValue::metric).toList();
            if (!metrics.equals(row.glyphMetrics)) {
                row.glyphLayout = HologramGlyphLayout.layout(metrics, row.line.style().lineWidth(), row.line.style().alignment());
                row.glyphMetrics = metrics;
            }
            HologramGlyphLayout.Layout layout = row.glyphLayout;
            List<GlyphRun> runs = new ArrayList<>();
            for (HologramGlyphLayout.Position position : layout.glyphs()) {
                GlyphValue value = values.get(position.index());
                runs.add(new GlyphRun(position.index(), values.size(), position.x(), position.y(), value.component));
            }
            while (row.glyphs.size() < runs.size()) {
                TextDisplay glyph = spawn(TextDisplay.class, display -> {
                    configureText(display, row.line.style());
                    display.setBackgroundColor(Color.fromARGB(0));
                    display.setAlignment(TextDisplay.TextAlignment.CENTER);
                    display.setLineWidth(Integer.MAX_VALUE);
                    display.setBillboard(Display.Billboard.valueOf(row.line.style().billboard().toUpperCase(Locale.ROOT)));
                    display.setViewRange((float) (definition.viewRange() / 64));
                    display.setInterpolationDuration(1);
                    display.setInterpolationDelay(0);
                    display.setTeleportDuration(attached ? 0 : 1);
                });
                row.glyphs.add(glyph);
                if (attached && !anchor.addPassenger(glyph)) throw new IllegalStateException("The server rejected a hologram character mount");
            }
            for (int index = 0; index < runs.size(); index++) {
                TextDisplay display = row.glyphs.get(index);
                if (!display.text().equals(runs.get(index).component)) display.text(runs.get(index).component);
            }
            row.runs = List.copyOf(runs);
            row.motionReady = true;
            row.motionError = "";
        } catch (IllegalArgumentException failure) {
            String diagnostic = row.section.id() + '/' + row.line.id() + ": " + failure.getMessage() + ". Character motion is disabled for this line";
            if (!diagnostic.equals(row.motionError)) plugin.getLogger().warning(diagnostic);
            row.motionError = diagnostic;
        }
    }

    private void flatten(Component component, Style inherited, List<GlyphValue> values) {
        Style style = component.style().merge(inherited, Style.Merge.Strategy.IF_ABSENT_ON_TARGET);
        if (!(component instanceof TextComponent text)) {
            throw new IllegalArgumentException("Character motion requires plain or styled text. This line contains a translated, head or object component");
        }
        char[] characters = text.content().toCharArray();
        if (Bidi.requiresBidi(characters, 0, characters.length)) {
            throw new IllegalArgumentException("Character motion does not support bidirectional text");
        }
        String font = style.font() == null ? "minecraft:default" : style.font().asString();
        boolean bold = style.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE;
        for (int offset = 0; offset < text.content().length();) {
            int codepoint = text.content().codePointAt(offset);
            offset += Character.charCount(codepoint);
            if (values.size() >= 4096) throw new IllegalArgumentException("Character motion supports at most 512 characters");
            if (codepoint == '\n') {
                values.add(new GlyphValue(Component.empty(), new HologramGlyphLayout.Glyph(0, false, true)));
                continue;
            }
            FontMetrics metrics = fonts.get(font);
            GlyphAdvance advance = metrics == null ? null : metrics.glyphs().get(codepoint);
            if (advance == null) throw new IllegalArgumentException("No captured font metrics for " + font + " U+" + Integer.toHexString(codepoint).toUpperCase(Locale.ROOT));
            Component glyph = Component.text(new String(Character.toChars(codepoint))).style(style);
            values.add(new GlyphValue(glyph, new HologramGlyphLayout.Glyph(advance.advance(), bold ? advance.boldOffset() : 0, codepoint == ' ', false)));
        }
        for (Component child : component.children()) flatten(child, style, values);
    }

    private void animateGlyphs(Row row, Location origin, long age, HologramPages.State page) {
        for (int index = 0; index < row.glyphs.size(); index++) {
            TextDisplay display = row.glyphs.get(index);
            if (!display.isValid()) throw new IllegalStateException("A hologram character is no longer available");
            Matrix4f pose = new Matrix4f(row.pose);
            boolean active = visible(row.section, row) && row.motionReady && index < row.runs.size() && page.active();
            if (active) {
                GlyphRun run = row.runs.get(index);
                pose.translate((float) run.x, (float) run.y, 0.001f).mul(matrix(HologramGlyphMotion.sample(row.line.textAnimation(), run.index, run.count, age)));
            } else pose.scale(0);
            if (attached) pose.m31(pose.m31() + (float) definition.offsetY());
            transform(display, pose);
            byte opacity = (byte) Math.round(active ? page.opacity() * 255 : 0);
            if (display.getTextOpacity() != opacity) display.setTextOpacity(opacity);
            if (!attached) move(display, origin, row.anchor.x(), row.anchor.y(), row.anchor.z());
        }
    }

    String diagnostic() {
        for (Row row : rows) if (!row.motionError.isEmpty()) return row.motionError;
        return "";
    }

    private void transform(Display display, Matrix4f matrix) {
        Matrix4f rendered = transforms.get(display.getUniqueId());
        if (matrix.equals(rendered)) return;
        display.setInterpolationDelay(0);
        Transformation previous = display.getTransformation();
        Vector3f x = matrix.getColumn(0, new Vector3f());
        Vector3f y = matrix.getColumn(1, new Vector3f());
        Vector3f z = matrix.getColumn(2, new Vector3f());
        float sx = x.length(), sy = y.length(), sz = z.length();
        if (sx == 0 && sy == 0 && sz == 0) {
            display.setTransformation(new Transformation(matrix.getTranslation(new Vector3f()), previous.getLeftRotation(),
                new Vector3f(sx, sy, sz), previous.getRightRotation()));
        } else if (sx > 0 && sy > 0 && sz > 0 && Math.abs(x.dot(y)) <= sx * sy * 0.00001f && Math.abs(x.dot(z)) <= sx * sz * 0.00001f
            && Math.abs(y.dot(z)) <= sy * sz * 0.00001f) {
            if (matrix.determinant3x3() < 0) sx = -sx;
            Quaternionf rotation = new Quaternionf().setFromNormalized(new Matrix3f(matrix).scale(1 / sx, 1 / sy, 1 / sz));
            hemisphere(rotation, previous.getLeftRotation());
            display.setTransformation(new Transformation(matrix.getTranslation(new Vector3f()), rotation, new Vector3f(sx, sy, sz), new Quaternionf()));
        } else {
            display.setTransformationMatrix(matrix);
            Transformation value = display.getTransformation();
            boolean left = hemisphere(value.getLeftRotation(), previous.getLeftRotation());
            boolean right = hemisphere(value.getRightRotation(), previous.getRightRotation());
            if (left || right) display.setTransformation(value);
        }
        transforms.put(display.getUniqueId(), new Matrix4f(matrix));
    }

    private boolean hemisphere(Quaternionf value, Quaternionf previous) {
        if (value.dot(previous) >= 0) return false;
        value.set(-value.x, -value.y, -value.z, -value.w);
        return true;
    }

    private Matrix4f matrix(Transform pose) {
        return new Matrix4f().translation((float) pose.translation().x(), (float) pose.translation().y(), (float) pose.translation().z())
            .rotateXYZ((float) Math.toRadians(pose.rotation().x()), (float) Math.toRadians(pose.rotation().y()), (float) Math.toRadians(pose.rotation().z()))
            .scale((float) pose.scale().x(), (float) pose.scale().y(), (float) pose.scale().z());
    }

    private void show(Entity entity, boolean value) {
        if (Objects.equals(visible.put(entity.getUniqueId(), value), value) || entity instanceof Display) return;
        for (Player player : viewers.values()) {
            if (value) player.showEntity(plugin, entity); else player.hideEntity(plugin, entity);
        }
    }

    private void move(Entity entity, Location origin, Matrix4f pose) {
        move(entity, origin, pose.m30(), pose.m31(), pose.m32());
    }

    private void move(Entity entity, Location origin, double x, double y, double z) {
        if (!attached) {
            double nextX = placementRotation.m00() * x + placementRotation.m10() * y + placementRotation.m20() * z;
            double nextY = placementRotation.m01() * x + placementRotation.m11() * y + placementRotation.m21() * z;
            double nextZ = placementRotation.m02() * x + placementRotation.m12() * y + placementRotation.m22() * z;
            x = nextX; y = nextY; z = nextZ;
        }
        Location target = origin.clone().add(x, y, z);
        target.setYaw(!attached && entity instanceof Display ? origin.getYaw() : 0);
        target.setPitch(!attached && entity instanceof Display ? origin.getPitch() : 0);
        if (!target.getWorld().isChunkLoaded(target.getBlockX() >> 4, target.getBlockZ() >> 4)) {
            throw new IllegalStateException("The hologram line chunk is unloaded");
        }
        Location previous = entity.getLocation();
        if (!previous.equals(target) && !entity.teleport(target)) throw new IllegalStateException("The server rejected a hologram line location");
    }

    private ItemStack stack(String reference) {
        return items.apply(reference);
    }

    private void configureText(TextDisplay display, HologramDefinition.Style style) {
        display.text(Component.empty());
        configureTextStyle(display, style);
    }

    private void configureTextStyle(TextDisplay display, HologramDefinition.Style style) {
        display.setAlignment(TextDisplay.TextAlignment.valueOf(style.alignment().toUpperCase(Locale.ROOT)));
        display.setLineWidth(style.lineWidth());
        display.setBackgroundColor(Color.fromARGB((int) Long.parseLong(style.backgroundColor().substring(1), 16)));
        display.setDefaultBackground(false);
        display.setShadowed(style.textShadow());
        display.setSeeThrough(style.seeThrough());
    }

    void viewers(Set<Player> desired, Location origin) {
        Set<UUID> active = new HashSet<>();
        for (Player player : desired) {
            if (!player.isOnline() || player.getWorld() != origin.getWorld() || player.getLocation().distanceSquared(origin) > definition.viewRange() * definition.viewRange()) continue;
            UUID id = player.getUniqueId();
            active.add(id);
            if (viewers.put(id, player) != player) {
                player.showEntity(plugin, anchor);
                for (Entity entity : entities) if (entity instanceof Display || visible.getOrDefault(entity.getUniqueId(), true)) player.showEntity(plugin, entity);
            }
        }
        for (UUID id : new HashSet<>(viewers.keySet())) {
            if (active.contains(id)) continue;
            Player player = viewers.remove(id);
            if (player.isOnline()) {
                for (Entity entity : entities) player.hideEntity(plugin, entity);
                player.hideEntity(plugin, anchor);
            }
            for (Hit hit : hits) hit.cooldowns.remove(id);
        }
    }

    List<Integer> displayIds() {
        return displayIds;
    }

    Collection<Player> activeViewers() {
        return viewers.values();
    }

    Click click(UUID id, Player player, boolean left, long tick, UUID target) {
        if (!viewers.containsKey(player.getUniqueId())) return null;
        for (Hit hit : hits) {
            if (!hit.entity.getUniqueId().equals(id) || !visible.getOrDefault(id, false)) continue;
            if (player.getWorld() != hit.entity.getWorld() || player.getEyeLocation().distanceSquared(hit.entity.getBoundingBox().getCenter().toLocation(player.getWorld())) > 64) return null;
            if (attached && !player.isSneaking()) return null;
            if (!hit.settings.permission().isEmpty() && !player.hasPermission(hit.settings.permission())) return null;
            if (attached && hit.settings.playerOnly() && !player.getUniqueId().equals(target)) return null;
            if (tick < hit.cooldowns.getOrDefault(player.getUniqueId(), Long.MIN_VALUE)) return null;
            Action action = left ? hit.settings.leftClick() : hit.settings.rightClick();
            String page = left ? hit.settings.leftPage() : hit.settings.rightPage();
            if (!action.active() && page.isBlank()) return null;
            hit.cooldowns.put(player.getUniqueId(), tick + Math.max(1, hit.settings.cooldownTicks()));
            return new Click(hit.section.id(), hit.row == null ? "" : hit.row.line.id(), action, page);
        }
        return null;
    }

    List<Entity> entities() {
        return List.copyOf(entities);
    }

    record Click(String section, String line, Action action, String page) {
    }

    private record GlyphValue(Component component, HologramGlyphLayout.Glyph metric) {
    }

    private record GlyphRun(int index, int count, double x, double y, Component component) {
    }

    private static final class Row {
        private Section section;
        private Line line;
        private final Entity entity;
        private boolean animatedText;
        private Matrix4f basePose;
        private Matrix4f pose;
        private HologramPages.State page;
        private HologramDefinition.Vector anchor = HologramDefinition.Vector.ZERO;
        private long poseVersion = Long.MIN_VALUE;
        private Component shown;
        private boolean objectVisible = true;
        private final List<TextDisplay> glyphs = new ArrayList<>();
        private List<GlyphRun> runs = List.of();
        private List<HologramGlyphLayout.Glyph> glyphMetrics;
        private HologramGlyphLayout.Layout glyphLayout;
        private boolean motionReady;
        private String motionError = "";

        private Row(Section section, Line line, Entity entity) {
            this.section = section;
            this.line = line;
            this.entity = entity;
            animatedText = line.textAnimation().active() || line.text().toLowerCase(Locale.ROOT).contains("%resync_animation");
        }
    }

    private record SectionPose(long version, Matrix4f matrix, HologramPages.State page) {
    }

    private record Hit(Section section, Row row, HologramDefinition.Interaction settings, Interaction entity, Map<UUID, Long> cooldowns) {
        private Hit(Section section, Row row, HologramDefinition.Interaction settings, Interaction entity) {
            this(section, row, settings, entity, new HashMap<>());
        }
    }
}
