package restudio.resync.hologram;

import restudio.resync.hologram.HologramDefinition.Animation;
import restudio.resync.hologram.HologramDefinition.Interaction;
import restudio.resync.hologram.HologramDefinition.Line;
import restudio.resync.hologram.HologramDefinition.Section;
import restudio.resync.hologram.HologramDefinition.Style;
import restudio.resync.hologram.HologramDefinition.Transform;
import restudio.resync.hologram.HologramDefinition.Vector;

import java.util.List;

public enum HologramExample {
    WELCOME("Welcome", Animation.NONE, List.of(
        text("title", "<bold><gradient:#55FF88:#55DDFF>WELCOME</gradient></bold>", 0.7, 1.6),
        text("greeting", "<white>Welcome To The <green>Server</green>!</white>", 0.25, 1),
        text("message", "<gray>Enjoy Your Stay!</gray>", -0.05, 1))),
    RULES("Rules", Animation.NONE, List.of(
        text("title", "<bold><gradient:#FFCC55:#FF5577>RULES</gradient></bold>", 0.85, 1.6),
        text("rule_1", "<white>1. Be Kind To Other Players</white>", 0.4, 1),
        text("rule_2", "<white>2. No Cheats Or Exploits</white>", 0.1, 1),
        text("rule_3", "<white>3. Have Fun!</white>", -0.2, 1))),
    FLOATING_ITEM("Floating Item", HologramAnimation.FLOAT.create(80), List.of(
        new Line("item", "item_display", "", "minecraft:diamond", "", pose(0.6, 0.8),
            HologramAnimation.SPIN.create(100), new Style(512, "#00000000", true, false, "fixed", "center", false, "#FFFFFF", "fixed"), Interaction.NONE),
        text("label", "<bold><gradient:#55DDFF:#AA77FF>Floating Item</gradient></bold>", -0.15, 1)));

    private final String label;
    private final Animation animation;
    private final List<Line> lines;

    HologramExample(String label, Animation animation, List<Line> lines) {
        this.label = label;
        this.animation = animation;
        this.lines = List.copyOf(lines);
    }

    public String label() { return label; }

    public Section section(String id) {
        return new Section(id, Transform.IDENTITY, animation, Interaction.NONE, lines);
    }

    private static Line text(String id, String text, double y, double scale) {
        return new Line(id, "text_display", text, "", "", pose(y, scale), Animation.NONE,
            new Style(512, "#00000000", true, false, "center", "center", false, "#FFFFFF", "fixed"), Interaction.NONE);
    }

    private static Transform pose(double y, double scale) {
        return new Transform(new Vector(0, y, 0), Vector.ZERO, new Vector(scale, scale, scale));
    }
}
