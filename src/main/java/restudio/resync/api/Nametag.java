package restudio.resync.api;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import restudio.resync.nametag.NametagDefinition;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface Nametag {
    Result attach(Entity entity, String definitionId);

    Result attach(Target target, String definitionId);

    Result detach(UUID targetId);

    Result automatic(Player player);

    Optional<Attachment> query(UUID targetId);

    DefinitionResult definition(String definitionId);

    Integrations integrations();

    record Integrations(boolean reText, boolean placeholderApiEnabled, boolean luckPermsEnabled) {
    }

    record DefinitionResult(NametagDefinition value, Failure failure, String detail) {
        public boolean successful() {
            return failure == Failure.NONE;
        }
    }

    interface Target {
        UUID id();

        default int entityId() {
            return -1;
        }

        default Set<Player> viewers() {
            return Set.of();
        }

        default int[] passengers() {
            return new int[0];
        }

        Position position();

        State capture();

        default boolean hidesName() {
            return false;
        }

        default void visible(boolean visible) {
        }
    }

    record Position(Location location, double height) {
        public Position {
            location = location == null ? null : location.clone();
        }

        @Override
        public Location location() {
            return location == null ? null : location.clone();
        }
    }

    record State(String entityName, String playerName, double health, double maxHealth, Player subject) {
        public State {
            entityName = entityName == null ? "" : entityName;
            playerName = playerName == null ? "" : playerName;
        }
    }

    record Attachment(UUID targetId, String definitionId, boolean visible, boolean nativeNameSuppressed, Failure failure, String detail) {
    }

    record Result(boolean attached, Failure failure, String detail) {
        public boolean successful() {
            return failure == Failure.NONE;
        }
    }

    enum Failure {
        NONE,
        WRONG_THREAD,
        STOPPED,
        INVALID_TARGET,
        INVALID_REFERENCE,
        LIMIT_REACHED,
        NOT_ATTACHED,
        RESOURCES_PENDING,
        DEFINITION_MISSING,
        DEFINITION_DISABLED,
        DEFINITION_INVALID,
        TARGET_UNAVAILABLE,
        PERSISTENCE_FAILED,
        SPAWN_FAILED,
        RENDER_FAILED
    }
}
