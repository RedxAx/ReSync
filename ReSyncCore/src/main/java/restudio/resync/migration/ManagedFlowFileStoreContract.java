package restudio.resync.migration;

public final class ManagedFlowFileStoreContract {
    public static final String OWNER = "resync.flow.files";
    public static final int FORMAT_VERSION = 1;
    public static final String ROOT_DIRECTORY = "flow-files";

    private ManagedFlowFileStoreContract() {
    }
}
