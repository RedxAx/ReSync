package restudio.resync.player;

import java.util.LinkedHashMap;
import java.util.Map;

public class PlayerTrackingPrivacyPolicy {
    public Map<String, Object> sanitizeChat(String message, String format, boolean captureChatText) {
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("length", message != null ? message.length() : 0);
        if (captureChatText) {
            data.put("message", message);
            if (format != null && !format.isBlank()) data.put("format", format);
        }
        return data;
    }

    public Map<String, Object> sanitizeCommand(String rawCommand, boolean captureCommandArguments) {
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        String trimmed = rawCommand == null ? "" : rawCommand.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        int split = 0;
        while (split < trimmed.length() && !Character.isWhitespace(trimmed.charAt(split))) split++;
        String command = trimmed.substring(0, split);
        String args = trimmed.substring(split).strip();
        data.put("command", command);
        if (!args.isBlank()) {
            data.put("args", args);
        }
        return data;
    }
}
