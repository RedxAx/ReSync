package restudio.resync.protocol;

public enum ProjectFolderLayout {
    PENDING,
    FRESH,
    MOVE_TO_ROOT,
    KEEP_FOLDERS,
    REMOVE_UNUSED;

    public static final String FIELD = "folderLayout";
    public static final String REQUEST = "folderLayoutRequest";

    public boolean isChoice() {
        return this == MOVE_TO_ROOT || this == KEEP_FOLDERS || this == REMOVE_UNUSED;
    }
}
