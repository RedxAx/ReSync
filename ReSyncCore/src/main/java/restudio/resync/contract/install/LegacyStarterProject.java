package restudio.resync.contract.install;

import restudio.resync.contract.canonical.CanonicalHash;

import java.util.Collection;
import java.util.Set;

public final class LegacyStarterProject {
    public static final int PROJECT_BYTES = 1683;
    private static final String PROJECT_SHA256 = "9b2eb14f3580f63497e6c520d3614f67df66f7359a8670bdf1a1ecadaaed9d28";
    public static final Set<String> DIRECTORIES = Set.of(
        "Blueprints", "Blueprints/Flows", "Blueprints/Functions", "Blueprints/Commands",
        "Content", "Content/Items", "Content/Armor", "Content/Blocks", "Content/Advancements", "Content/Dialogs",
        "GUIs", "Customization", "Customization/Scoreboards", "Customization/Tabs", "Worlds", "WorldGen", "Groups");

    private LegacyStarterProject() {
    }

    public static boolean matches(byte[] project, Collection<String> directories) {
        return project != null && project.length == PROJECT_BYTES && directories.size() == DIRECTORIES.size()
            && directories.containsAll(DIRECTORIES) && PROJECT_SHA256.equals(CanonicalHash.rawSha256(project));
    }
}
