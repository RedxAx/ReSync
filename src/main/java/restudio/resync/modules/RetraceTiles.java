package restudio.resync.modules;

import com.google.gson.Gson;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Chunk;
import org.bukkit.block.Banner;
import org.bukkit.block.Chest;
import org.bukkit.block.Furnace;
import org.bukkit.block.Sign;
import org.bukkit.block.Skull;
import org.bukkit.block.data.Lightable;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import restudio.resync.protocol.RetraceSection.Tile;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class RetraceTiles {
    private static final Gson JSON = new Gson();
    private static final PlainTextComponentSerializer TEXT = PlainTextComponentSerializer.plainText();
    private static final Pattern TEXTURE = Pattern.compile("/texture/([a-fA-F0-9]{32,64})");

    private record Face(List<String> lines, String color, boolean glowing) {}
    private record Faces(Face front, Face back) {}
    private record Layer(String type, String color) {}
    private record Flag(String base, List<Layer> patterns) {}

    private static Face face(SignSide side) {
        var color = side.getColor();
        return new Face(side.lines().stream().map(TEXT::serialize).toList(),
            color == null ? "black" : color.name().toLowerCase(Locale.ROOT), side.isGlowingText());
    }

    private static String texture(Skull skull) {
        var profile = skull.getOwnerProfile();
        var skin = profile == null ? null : profile.getTextures().getSkin();
        if (skin == null || !"textures.minecraft.net".equalsIgnoreCase(skin.getHost())) return "";
        var path = TEXTURE.matcher(skin.getPath());
        return path.matches() ? path.group(1).toLowerCase(Locale.ROOT) : "";
    }

    static List<Tile> capture(Chunk chunk, int section, boolean containers) {
        List<Tile> tiles = new ArrayList<>();
        int bytes = 0;
        for (var state : chunk.getTileEntities(block -> block.getY() >> 4 == section, false)) {
            int index = (state.getY() & 15) << 8 | (state.getZ() & 15) << 4 | state.getX() & 15;
            Tile tile = switch (state) {
                case Sign sign -> new Tile(index, "sign", JSON.toJson(new Faces(face(sign.getSide(Side.FRONT)), face(sign.getSide(Side.BACK)))));
                case Chest chest when containers -> new Tile(index, "chest", JSON.toJson(Map.of("open", chest.isOpen())));
                case Skull skull -> new Tile(index, "skull", JSON.toJson(Map.of("texture", texture(skull))));
                case Banner banner -> {
                    var patterns = banner.getPatterns().stream().map(pattern -> new Layer(pattern.getPattern().getKey().toString(),
                        pattern.getColor().name().toLowerCase(Locale.ROOT))).toList();
                    yield new Tile(index, "banner", JSON.toJson(new Flag(banner.getBaseColor().name().toLowerCase(Locale.ROOT), patterns)));
                }
                case Furnace furnace when containers -> new Tile(index, "furnace", JSON.toJson(Map.of("lit", furnace.getBlockData() instanceof Lightable light && light.isLit())));
                default -> null;
            };
            if (tile != null) {
                bytes += tile.state().length() * 3 + 32;
                if (bytes > 512 << 10) throw new IllegalArgumentException("Too Many Visible Block Entities");
                tiles.add(tile);
            }
        }
        tiles.sort(Comparator.comparingInt(Tile::index));
        return List.copyOf(tiles);
    }
}
