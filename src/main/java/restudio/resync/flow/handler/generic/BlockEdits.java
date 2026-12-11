package restudio.resync.flow.handler.generic;

import org.bukkit.Material;
import org.bukkit.block.Block;
import restudio.resync.customcontent.CustomContentAccess;
import restudio.resync.customcontent.CustomContentService;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

final class BlockEdits implements AutoCloseable {
    private final CustomContentService content = CustomContentAccess.getService();
    private final Function<Block, Runnable> detachTemporary;
    private final List<Block> placements = new ArrayList<>();
    private final List<Runnable> releases = new ArrayList<>();
    private int count;

    BlockEdits(Function<Block, Runnable> detachTemporary) {
        this.detachTemporary = detachTemporary;
    }

    void setType(Block block, Material type) {
        block.setType(type);
        changed(block);
    }

    void breakNaturally(Block block) {
        if (block.breakNaturally()) changed(block);
    }

    void changed(Block block) {
        count++;
        if (content != null && content.getVanillaProvider().hasPlacedBlock(block)) placements.add(block);
        Runnable release = detachTemporary.apply(block);
        if (release != null) releases.add(release);
    }

    int count() {
        return count;
    }

    @Override
    public void close() {
        try {
            if (!placements.isEmpty()) content.clearPlacedBlocks(placements);
        } finally {
            releases.forEach(Runnable::run);
        }
    }
}
