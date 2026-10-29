package restudio.resync.text;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.Context;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.ArgumentQueue;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.object.ObjectContents;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ReTextHeads {
    private static final int MAX_PROFILES = 4096;
    private static final Pattern HEAD = Pattern.compile("(?i)<head(?::(\"[^\"]*\"|'[^']*'|[^:>]*))?((?::[^>]*)?)>");
    private final Map<UUID, ProfileHead> profiles = new LinkedHashMap<>(32, 0.75f, true);

    ReTextService.HeadContext prepare(String input, Player subject, Map<String, String> values) {
        Map<String, PlayerHeadObjectContents> prepared = new LinkedHashMap<>();
        Map<String, String> tokens = Map.copyOf(values);
        Matcher matcher = HEAD.matcher(input == null ? "" : input);
        while (matcher.find()) {
            String reference = matcher.group(1);
            reference = reference == null ? "" : unquote(reference);
            if (matcher.group(2).isEmpty() && (reference.equalsIgnoreCase("true") || reference.equalsIgnoreCase("false"))) {
                reference = "";
            }
            reference = resolve(reference, tokens);
            if (!prepared.containsKey(reference)) {
                prepared.put(reference, contents(reference, subject));
            }
        }
        Map<String, PlayerHeadObjectContents> stamp = Map.copyOf(prepared);
        TagResolver resolver = TagResolver.resolver("head", (args, context) -> tag(args, context, stamp, tokens));
        return new ReTextService.HeadContext(stamp, resolver);
    }

    private Tag tag(ArgumentQueue args, Context context, Map<String, PlayerHeadObjectContents> prepared, Map<String, String> values) {
        String reference = "";
        boolean hat = PlayerHeadObjectContents.DEFAULT_HAT;
        if (args.hasNext()) {
            Tag.Argument first = args.pop();
            if (!args.hasNext() && (first.isTrue() || first.isFalse())) {
                hat = first.isTrue();
            } else {
                reference = resolve(first.value(), values);
                if (args.hasNext()) {
                    Tag.Argument layer = args.pop();
                    if (layer.isTrue() || layer.isFalse()) {
                        hat = layer.isTrue();
                    }
                }
            }
        }
        if (args.hasNext()) {
            throw context.newException("Too many head arguments", args);
        }
        PlayerHeadObjectContents contents = prepared.get(reference);
        if (contents == null) {
            contents = unresolved(reference);
        }
        if (contents.hat() != hat) {
            contents = contents.toBuilder().hat(hat).build();
        }
        return Tag.selfClosingInserting(Component.object(contents));
    }

    private PlayerHeadObjectContents contents(String reference, Player subject) {
        Player player;
        if (reference.isEmpty()) {
            player = subject;
        } else {
            UUID id = uuid(reference);
            player = id == null ? Bukkit.getPlayerExact(reference) : Bukkit.getPlayer(id);
        }
        if (player == null || !player.isOnline()) {
            return unresolved(reference);
        }
        PlayerProfile profile = player.getPlayerProfile();
        Set<ProfileProperty> properties = Set.copyOf(profile.getProperties());
        UUID key = player.getUniqueId();
        synchronized (profiles) {
            ProfileHead resident = profiles.get(key);
            if (resident != null && resident.player == player && Objects.equals(resident.id, profile.getId())
                && Objects.equals(resident.name, profile.getName()) && resident.properties.equals(properties)) {
                return resident.contents;
            }
            PlayerHeadObjectContents contents = properties.stream().anyMatch(property -> property.getName().equals("textures"))
                ? ObjectContents.playerHead(profile) : ObjectContents.playerHead().name(player.getName()).build();
            profiles.put(key, new ProfileHead(player, profile.getId(), profile.getName(), properties, contents));
            if (profiles.size() > MAX_PROFILES) {
                profiles.remove(profiles.keySet().iterator().next());
            }
            return contents;
        }
    }

    private static PlayerHeadObjectContents unresolved(String reference) {
        if (reference.isEmpty()) {
            return ObjectContents.playerHead().build();
        }
        UUID id = uuid(reference);
        if (id != null) {
            return ObjectContents.playerHead().id(id).build();
        }
        if (reference.contains("/") && Key.parseable(reference)) {
            return ObjectContents.playerHead().texture(Key.key(reference)).build();
        }
        return ObjectContents.playerHead().name(reference).build();
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && (value.charAt(0) == '\'' && value.charAt(value.length() - 1) == '\''
            || value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String resolve(String reference, Map<String, String> values) {
        String result = reference;
        for (Map.Entry<String, String> value : values.entrySet()) {
            result = result.replace("{" + value.getKey() + "}", value.getValue());
        }
        return result;
    }

    private record ProfileHead(Player player, UUID id, String name, Set<ProfileProperty> properties, PlayerHeadObjectContents contents) {
    }
}
