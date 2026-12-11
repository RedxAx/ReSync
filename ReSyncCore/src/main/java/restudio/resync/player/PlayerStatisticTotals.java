package restudio.resync.player;

import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record PlayerStatisticTotals(long playTime, long mobKills, long playerKills, long deaths, long mined, long crafted, long distance, long jump) {
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final String CUSTOM = "minecraft:custom.minecraft:";
    private static final List<String> KEYS = List.of("play_time", "mob_kills", "player_kills", "deaths", "mined", "crafted", "distance", "jump");

    public PlayerStatisticTotals {
        if (playTime < 0 || mobKills < 0 || playerKills < 0 || deaths < 0 || mined < 0 || crafted < 0 || distance < 0 || jump < 0) {
            throw new IllegalArgumentException("Player Statistics Are Invalid");
        }
    }

    public long value(String key) {
        return switch (key) {
            case "play_time" -> playTime;
            case "mob_kills" -> mobKills;
            case "player_kills" -> playerKills;
            case "deaths" -> deaths;
            case "mined" -> mined;
            case "crafted" -> crafted;
            case "distance" -> distance;
            case "jump" -> jump;
            default -> 0;
        };
    }

    public JsonObject json() {
        JsonObject result = new JsonObject();
        for (String key : KEYS) result.addProperty(key, Long.toString(value(key)));
        return result;
    }

    public static PlayerStatisticTotals fromJson(JsonObject value) {
        if (value.size() != KEYS.size()) throw new IllegalArgumentException("Player Statistics Are Invalid");
        return new PlayerStatisticTotals(exact(value, "play_time"), exact(value, "mob_kills"), exact(value, "player_kills"), exact(value, "deaths"),
                exact(value, "mined"), exact(value, "crafted"), exact(value, "distance"), exact(value, "jump"));
    }

    private static long exact(JsonObject value, String key) {
        var field = value.get(key);
        if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Player Statistic Value Is Invalid");
        String text = field.getAsString();
        long parsed = Long.parseLong(text);
        if (!Long.toString(parsed).equals(text)) throw new IllegalArgumentException("Player Statistic Value Is Invalid");
        return parsed;
    }

    public static PlayerStatisticTotals parse(String text) {
        if (text == null || text.isBlank()) return null;
        if (text.length() > MAX_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Player Statistics Are Too Large");
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setLenient(false);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw new IllegalArgumentException("Player Statistics Are Invalid");
            Counter totals = new Counter();
            read(reader, "", totals, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IllegalArgumentException("Player Statistics Are Invalid");
            return totals.finish();
        } catch (IOException | IllegalStateException failure) {
            throw new IllegalArgumentException("Player Statistics Are Invalid", failure);
        }
    }

    private static void read(JsonReader reader, String path, Counter totals, int depth) throws IOException {
        if (depth > 128 || ++totals.values > 131072) throw new IllegalArgumentException("Player Statistics Are Too Large");
        switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                if ("stats".equals(path)) totals.recorded = true;
                reader.beginObject();
                Set<String> keys = new HashSet<>();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (key.length() > 32768 || !keys.add(key)) throw new IllegalArgumentException("Player Statistic Key Is Invalid");
                    String next = null;
                    if (path != null) {
                        if (!path.isEmpty()) next = path + "." + key;
                        else if (key.startsWith("minecraft:") || key.equals("stats") || key.startsWith("stats.minecraft:")) next = key;
                        if (path.isEmpty() && key.startsWith("minecraft:")) totals.recorded = true;
                    }
                    read(reader, next, totals, depth + 1);
                }
                reader.endObject();
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                for (int index = 0; reader.hasNext(); index++) read(reader, path == null ? null : path + "[" + index + "]", totals, depth + 1);
                reader.endArray();
            }
            case NUMBER -> {
                String raw = reader.nextString();
                if (path == null) return;
                String key = path.startsWith("stats.") ? path.substring(6) : path;
                if (key.startsWith("minecraft:")) totals.record(key, number(raw));
            }
            case STRING -> reader.nextString();
            case BOOLEAN -> reader.nextBoolean();
            case NULL -> reader.nextNull();
            default -> throw new IllegalArgumentException("Player Statistic Value Is Invalid");
        }
    }

    private static long number(String raw) {
        try { return Long.parseLong(raw); }
        catch (NumberFormatException ignored) {
            try { return new BigDecimal(raw).longValueExact(); }
            catch (ArithmeticException | NumberFormatException invalid) { return -1; }
        }
    }

    private static long sum(long first, long second) { return second > Long.MAX_VALUE - first ? Long.MAX_VALUE : first + second; }

    private static final class Counter {
        private int values;
        private boolean recorded;
        private long playTime = -1;
        private long legacyPlayTime;
        private long mobKills;
        private long playerKills;
        private long deaths;
        private long mined;
        private long crafted;
        private long distance;
        private long jump;

        private void record(String key, long value) {
            if (value < 0) return;
            recorded = true;
            switch (key) {
                case CUSTOM + "play_time" -> playTime = value;
                case CUSTOM + "play_one_minute" -> legacyPlayTime = value;
                case CUSTOM + "mob_kills" -> mobKills = value;
                case CUSTOM + "player_kills" -> playerKills = value;
                case CUSTOM + "deaths" -> deaths = value;
                case CUSTOM + "jump" -> jump = value;
                default -> {
                    if (key.startsWith("minecraft:mined.")) mined = sum(mined, value);
                    else if (key.startsWith("minecraft:crafted.")) crafted = sum(crafted, value);
                    else if (key.startsWith(CUSTOM) && key.endsWith("_one_cm")) distance = sum(distance, value);
                }
            }
        }

        private PlayerStatisticTotals finish() {
            if (!recorded) return null;
            return new PlayerStatisticTotals(playTime < 0 ? legacyPlayTime : playTime, mobKills, playerKills, deaths, mined, crafted, distance, jump);
        }
    }
}
