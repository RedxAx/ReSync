package restudio.resync.modules;

import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.List;

final class PaperBoatPose {
    private static final Access NONE = new Access(null, null, null);
    private static final ClassValue<Access> ACCESS = new ClassValue<>() {
        @Override protected Access computeValue(Class<?> type) {
            try {
                Method handle = type.getMethod("getHandle");
                Class<?> boat = handle.getReturnType();
                return new Access(handle, boat.getMethod("getPaddleState", int.class), boat.getMethod("getRowingTime", int.class, float.class));
            } catch (ReflectiveOperationException | SecurityException failure) {
                return NONE;
            }
        }
    };

    private PaperBoatPose() {}

    static State read(Player player) {
        Entity vehicle = player.getVehicle();
        if (!(vehicle instanceof Boat)) return null;
        List<Entity> passengers = vehicle.getPassengers();
        if (passengers.isEmpty() || !passengers.getFirst().equals(player)) return null;
        Access access = ACCESS.get(vehicle.getClass());
        if (access == NONE) return null;
        try {
            Object boat = access.handle.invoke(vehicle);
            boolean left = (boolean) access.paddle.invoke(boat, 0);
            boolean right = (boolean) access.paddle.invoke(boat, 1);
            return new State(((Number) access.rowing.invoke(boat, 0, 1f)).floatValue(), ((Number) access.rowing.invoke(boat, 1, 1f)).floatValue(), left, right);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    record State(float left, float right, boolean leftMoving, boolean rightMoving) {}
    private record Access(Method handle, Method paddle, Method rowing) {}
}
