package restudio.resync.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceExternalInputTest {
    @TempDir
    Path temporary;

    @Test
    void classifiesOperatorInputsAsReadOnlyAndExcluded() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("resync"));

        List<PersistenceExternalInput.Input> inputs = PersistenceExternalInput.forDataRoot(root);

        assertEquals(List.of("dataRoot/nodes", "resync.properties"), inputs.stream().map(PersistenceExternalInput.Input::id).toList());
        assertTrue(inputs.stream().allMatch(PersistenceExternalInput.Input::readOnly));
        assertTrue(inputs.stream().allMatch(PersistenceExternalInput.Input::excludedFromPersistence));
        assertEquals(root.resolve("nodes"), inputs.stream().filter(input -> input.id().equals("dataRoot/nodes")).findFirst().orElseThrow().path());
        assertEquals(root.resolve("resync.properties"), inputs.stream().filter(input -> input.id().equals("resync.properties")).findFirst().orElseThrow().path());
    }

    @Test
    void rejectsOutsideAndOverlappingInputClaims() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("resync-validation"));
        PersistenceExternalInput.Input outside = new PersistenceExternalInput.Input(
            "outside", temporary.resolve("outside"), PersistenceExternalInput.Kind.OPERATOR_CATALOG, "external");
        assertThrows(IllegalArgumentException.class, () -> PersistenceExternalInput.validate(root, List.of(outside)));

        PersistenceExternalInput.Input first = new PersistenceExternalInput.Input(
            "first", root.resolve("inputs"), PersistenceExternalInput.Kind.OPERATOR_CATALOG, "external");
        PersistenceExternalInput.Input second = new PersistenceExternalInput.Input(
            "second", root.resolve("inputs/file"), PersistenceExternalInput.Kind.OPERATOR_CONFIGURATION, "external");
        assertThrows(IllegalArgumentException.class, () -> PersistenceExternalInput.validate(root, List.of(first, second)));
    }

}
