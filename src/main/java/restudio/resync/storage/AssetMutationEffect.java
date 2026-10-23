package restudio.resync.storage;

public final class AssetMutationEffect implements AutoCloseable {
    private static final ThreadLocal<AssetMutationEffect> CURRENT = new ThreadLocal<>();
    private final AssetMutationEffect parent;
    private boolean possible;

    public AssetMutationEffect() {
        parent = CURRENT.get();
        CURRENT.set(this);
    }

    public boolean possible() {
        return possible;
    }

    public static void entering() {
        for (AssetMutationEffect effect = CURRENT.get(); effect != null; effect = effect.parent) {
            effect.possible = true;
        }
    }

    @Override
    public void close() {
        if (parent == null) CURRENT.remove();
        else CURRENT.set(parent);
    }
}
