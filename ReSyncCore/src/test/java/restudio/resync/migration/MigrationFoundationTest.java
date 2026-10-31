package restudio.resync.migration;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrationFoundationTest {
    @TempDir
    Path temporary;

    @Test
    void rejectsPathEscapeAndSymlinkTraversal() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("root"));
        assertThrows(IllegalArgumentException.class, () -> MigrationPaths.resolveInside(root, "../outside"));
        assertThrows(IllegalArgumentException.class, () -> MigrationPaths.resolveInside(root, "/outside"));
        assertThrows(IllegalArgumentException.class, () -> MigrationPaths.resolveInside(root, "nested/../../outside"));
        assertThrows(IllegalArgumentException.class, () -> MigrationPaths.resolveInside(root, "nested\\outside"));

        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Path link = root.resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException exception) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable");
        }
        assertThrows(MigrationException.class, () -> MigrationPaths.requireNoSymlinkTree(root));
    }

    @Test
    void rejectsSymbolicLinkFileInTree() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("file-link-root"));
        Path target = Files.writeString(temporary.resolve("file-link-target"), "target");
        try {
            Files.createSymbolicLink(root.resolve("link"), target);
        } catch (UnsupportedOperationException | IOException exception) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable");
        }

        assertThrows(MigrationException.class, () -> MigrationPaths.requireNoSymlinkTree(root));
    }

    @Test
    void rejectsDanglingSymlinkAncestors() throws IOException {
        Path dangling = temporary.resolve("dangling");
        try {
            Files.createSymbolicLink(dangling, temporary.resolve("missing-target"));
        } catch (UnsupportedOperationException | IOException exception) {
            Assumptions.assumeTrue(false, "Symbolic links are unavailable");
        }

        assertThrows(IllegalArgumentException.class,
            () -> MigrationPaths.requirePath(dangling.resolve("nested/file"), "path"));
        assertThrows(IllegalArgumentException.class,
            () -> MigrationPaths.resolveInside(temporary, "dangling/nested/file"));
    }

}
