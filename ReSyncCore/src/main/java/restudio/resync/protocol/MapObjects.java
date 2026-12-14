package restudio.resync.protocol;

public final class MapObjects {
    public static final int VERSION = 4;
    public static final int SLICE_VERSION = 5;
    public static final int REQUEST = 0x52435136;
    public static final int SLICE_REQUEST = 0x52435137;
    public static final int VIEW = 0x52435635;
    public static final int MAX_BYTES = 16_384;
    public static final int MAX_ENTITIES = 32;

    private MapObjects() {}
}
