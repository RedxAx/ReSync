package restudio.resync.protocol;

public final class PlayerControl {
    public static final int VERSION = 1;
    public static final String START = "impersonateStart";
    public static final String INPUT = "impersonateInput";
    public static final String STOP = "impersonateStop";
    public static final int FORWARD = 1;
    public static final int BACK = 2;
    public static final int LEFT = 4;
    public static final int RIGHT = 8;
    public static final int JUMP = 16;
    public static final int SNEAK = 32;
    public static final int SPRINT = 64;
    public static final int ATTACK = 128;
    public static final int USE = 256;
    public static final int ALL = FORWARD | BACK | LEFT | RIGHT | JUMP | SNEAK | SPRINT | ATTACK | USE;

    private PlayerControl() {}
}
