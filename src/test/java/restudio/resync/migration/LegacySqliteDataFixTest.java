package restudio.resync.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.jdbc4.JDBC4Connection;
import restudio.resync.flow.handler.generic.FileManagedFlowFileCapability;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacySqliteDataFixTest {
    @Test
    void adoptsUnversionedManagedFilesAndArchivesTheOriginal(@TempDir Path root) throws Exception {
        Path database = Files.createDirectory(root.resolve("flow-files")).resolve("managed-files.db");
        String filename = database.toUri().toASCIIString();
        try (var connection = new JDBC4Connection("jdbc:sqlite:" + filename, filename, new Properties());
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE managed_flow_file_store_metadata (id, schema_id, format_version, writer_id, writer_version, origin, contract_version)");
            statement.execute("INSERT INTO managed_flow_file_store_metadata VALUES (1, 'resync-managed-flow-files', 1, 'resync.flow.files', 1, 'fresh-install', 1)");
            statement.execute("CREATE TABLE managed_files (path TEXT PRIMARY KEY, kind TEXT NOT NULL, content BLOB NOT NULL)");
            statement.execute("INSERT INTO managed_files VALUES ('', 'DIRECTORY', X''), ('docs', 'DIRECTORY', X''), "
                + "('docs/readme.txt', 'FILE', X'68C3A96C6C6F0A'), ('empty', 'DIRECTORY', X'')");
        }
        byte[] original = Files.readAllBytes(database);
        ReSyncDataFixer fixer = new ReSyncDataFixer(6, List.of(new HologramDataFix(), new HologramDataFix(2),
            new FolderLayoutDataFix(), new WorldGenFieldsDataFix(), new LegacySqliteDataFix()));

        assertTrue(LegacySqliteDataFix.needed(root));
        assertEquals(List.of("legacy-sqlite"), fixer.apply(root, LegacySqliteDataFix.SOURCE_VERSION).appliedFixes());
        assertFalse(Files.exists(database));
        assertArrayEquals(original, Files.readAllBytes(root.resolve(".legacy-sqlite/managed-files.db")));
        assertEquals("6\n", Files.readString(root.resolve(ReSyncDataFixer.VERSION_FILE)));
        assertFalse(fixer.apply(root).changed());
        try (var files = new FileManagedFlowFileCapability(root)) {
            assertEquals("héllo\n", files.read("docs/readme.txt"));
            assertEquals(List.of(), files.list("empty"));
        }
    }
}
