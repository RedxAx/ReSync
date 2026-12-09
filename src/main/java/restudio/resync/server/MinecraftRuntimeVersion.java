package restudio.resync.server;

import io.papermc.paper.ServerBuildInfo;
import org.bukkit.Bukkit;

import java.util.NoSuchElementException;

public final class MinecraftRuntimeVersion {
    private MinecraftRuntimeVersion() {
    }

    public static String id() {
        if (Bukkit.getServer() == null) return "";
        try {
            return ServerBuildInfo.buildInfo().minecraftVersionId();
        } catch (NoSuchElementException | NoClassDefFoundError | NoSuchMethodError unavailable) {
            return Bukkit.getMinecraftVersion();
        }
    }
}
