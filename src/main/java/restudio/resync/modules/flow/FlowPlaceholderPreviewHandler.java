package restudio.resync.modules.flow;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import restudio.resync.core.Session;
import restudio.resync.flow.util.ReSyncPlaceholderUtil;
import restudio.resync.player.PlayerSessionLinkService;
import restudio.resync.protocol.ReSyncProtocolContract;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Consumer;

public class FlowPlaceholderPreviewHandler {
    @FunctionalInterface
    public interface Renderer {
        String render(String text, Player player, long timeMillis, String options);
    }

    private final FlowPacketSender sender;
    private PlayerSessionLinkService links;
    private Renderer renderer;
    private Consumer<Runnable> main;

    public FlowPlaceholderPreviewHandler(FlowPacketSender sender) {
        this.sender = sender;
    }

    public void configure(PlayerSessionLinkService links, Renderer renderer, Consumer<Runnable> main) {
        this.links = links; this.renderer = renderer; this.main = main;
    }

    public void handle(Session session, ByteBuffer buffer) {
        if (buffer.remaining() < 9) {
            return;
        }
        int requestId = buffer.getInt();
        boolean usePapi = buffer.get() == 1;
        int textLength = buffer.getInt();
        if (textLength < 0 || textLength > FlowPacketSender.MAX_STRING_LENGTH || textLength > buffer.remaining()) {
            return;
        }
        byte[] textBytes = new byte[textLength];
        buffer.get(textBytes);
        String text = new String(textBytes, StandardCharsets.UTF_8);
        if (buffer.hasRemaining() && buffer.remaining() < Long.BYTES) return;
        long timeMillis = buffer.hasRemaining() ? buffer.getLong() : System.currentTimeMillis();
        if (timeMillis < 0) return;
        byte playerMode = buffer.hasRemaining() ? buffer.get() : 1;
        if (playerMode != 0 && playerMode != 1) return;
        String options = null;
        if (buffer.hasRemaining()) {
            if (buffer.remaining() < Integer.BYTES) return;
            int length = buffer.getInt();
            if (length < 0 || length > ReSyncProtocolContract.FLOW_TEXT_PREVIEW_OPTIONS_LIMIT || length != buffer.remaining()) return;
            byte[] bytes = new byte[length];
            buffer.get(bytes);
            options = new String(bytes, StandardCharsets.UTF_8);
        }
        String previewOptions = options;
        Runnable render = () -> {
            UUID playerId = links == null || playerMode == 0 ? null : links.getLinkedPlayer(session);
            Player player = playerId == null ? null : Bukkit.getPlayer(playerId);
            String rendered = usePapi && renderer != null ? renderer.render(text, player, timeMillis, previewOptions) : ReSyncPlaceholderUtil.apply(player, text, usePapi);
            sender.sendPlaceholderPreview(session, requestId, rendered);
        };
        if (Bukkit.isPrimaryThread() || main == null) render.run(); else main.accept(render);
    }
}
