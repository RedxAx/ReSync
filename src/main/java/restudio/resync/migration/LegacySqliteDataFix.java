package restudio.resync.migration;

import restudio.resync.flow.handler.generic.FileManagedFlowFileCapability;
import restudio.resync.server.FileProtocolResourceMutationAuthority;

import java.io.IOException;
import java.nio.file.Path;

public final class LegacySqliteDataFix implements ReSyncDataFix {
    public static final int SOURCE_VERSION = 5;
    private static final String MANAGED_FILES = "flow-files/managed-files.db";
    private static final String MUTATIONS = "runtime/resource-mutations.db";

    @Override
    public String id() {
        return "legacy-sqlite";
    }

    @Override
    public int sourceVersion() {
        return SOURCE_VERSION;
    }

    public static boolean needed(Path root) {
        return LegacySqliteDatabase.present(root.resolve(MANAGED_FILES)) || LegacySqliteDatabase.present(root.resolve(MUTATIONS));
    }

    @Override
    public void apply(Context context) throws IOException {
        Path root = context.root();
        FileManagedFlowFileCapability.migrateLegacy(root.resolve(MANAGED_FILES));
        FileProtocolResourceMutationAuthority.migrateLegacy(root);
    }
}
