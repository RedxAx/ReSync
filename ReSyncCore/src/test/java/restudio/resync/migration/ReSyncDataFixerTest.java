package restudio.resync.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ReSyncDataFixerTest {
    @TempDir
    Path temporary;

    @Test
    void appliesEveryRequiredFixAndAtomicallyPublishesTheResult() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("data"));
        Files.writeString(root.resolve("value.txt"), "one", StandardCharsets.UTF_8);
        new ReSyncDataFixer(1, List.of()).apply(root);
        ReSyncDataFixer fixer = new ReSyncDataFixer(3, List.of(
            fix("one-to-two", 1, "two"), fix("two-to-three", 2, "three")));

        ReSyncDataFixer.Result result = fixer.apply(root);

        assertTrue(result.changed());
        assertEquals(List.of("one-to-two", "two-to-three"), result.appliedFixes());
        assertEquals("three", Files.readString(root.resolve("value.txt"), StandardCharsets.UTF_8));
        assertEquals("3", Files.readString(root.resolve(ReSyncDataFixer.VERSION_FILE)).strip());
        assertFalse(fixer.apply(root).changed());
    }

    @Test
    void rejectsAChainWithAMissingVersion() {
        assertThrows(IllegalArgumentException.class,
            () -> new ReSyncDataFixer(3, List.of(fix("two-to-three", 2, "three"))));
    }

    private static ReSyncDataFix fix(String id, int sourceVersion, String value) {
        return new ReSyncDataFix() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public int sourceVersion() {
                return sourceVersion;
            }

            @Override
            public void apply(Context context) throws IOException {
                AtomicFiles.write(context.root().resolve("value.txt"), value.getBytes(StandardCharsets.UTF_8));
            }
        };
    }
}
