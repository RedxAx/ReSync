package restudio.resync.flow;

import com.google.gson.JsonObject;
import org.bukkit.Color;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.flow.data.FlowJobReference;
import restudio.flow.data.FlowNpcHandle;
import restudio.flow.data.FlowOperationResult;
import restudio.flow.data.FlowPermission;
import restudio.flow.data.FlowTypeRef;
import restudio.flow.data.GuiDefinition;
import restudio.flow.data.FlowGraph;
import restudio.flow.data.FlowNode;
import restudio.resync.flow.migration.LegacyRuntimeActivationGate;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.runtime.RuntimeResult;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;
import restudio.resync.flow.type.TypedValue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowValueCodecRegistryTest {
    @TempDir
    Path temporary;

    @Test
    void legacyFlowDefinitionCodecRequiresExplicitCompatibilityMode() {
        FlowTypeRef type = FlowTypeRef.simple("flow_definition");

        assertFalse(new FlowValueCodecRegistry().hasCodec(type));

        FlowValueCodecRegistry compatibility = new FlowValueCodecRegistry(LegacyRuntimeActivationGate.compatibility(temporary));
        FlowGraph graph = new FlowGraph("legacy", Map.of("start", new FlowNode("start", 0, 0, Map.of())), List.of(), List.of());
        Object encoded = compatibility.encode(type, graph);

        assertTrue(compatibility.hasCodec(type));
        assertEquals("legacy", assertInstanceOf(FlowGraph.class, compatibility.decode(type, encoded)).getId());
    }

    @Test
    void temporalValuesPreserveExactEpochAndDurationMilliseconds() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        long instant = 8_640_000_000_000_001L;
        long duration = -604_800_001L;

        Object decodedInstant = codecs.decode(FlowTypeRef.simple("instant"), codecs.encode(FlowTypeRef.simple("instant"), instant));
        Object decodedDuration = codecs.decode(FlowTypeRef.simple("duration"), codecs.encode(FlowTypeRef.simple("duration"), duration));

        assertEquals(instant, decodedInstant);
        assertEquals(duration, decodedDuration);
    }

    @Test
    void rgbColorsExpandThreeDigitHexAndEncodeCanonically() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        FlowTypeRef type = FlowTypeRef.simple("rgb_color");

        Color shortColor = assertInstanceOf(Color.class, codecs.decode(type, "#aBc"));
        Color fullColor = assertInstanceOf(Color.class, codecs.decode(type, "a1B2c3"));

        assertEquals(Color.fromRGB(0xAABBCC), shortColor);
        assertEquals(Color.fromRGB(0xA1B2C3), fullColor);
        assertEquals("#AABBCC", codecs.encode(type, shortColor));
        assertEquals("#A1B2C3", codecs.encode(type, fullColor));
    }

    @Test
    void rgbColorsRejectMalformedHexValues() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        FlowTypeRef type = FlowTypeRef.simple("rgb_color");

        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "#"));
        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "#12"));
        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "#1234"));
        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "#1234567"));
        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "##123456"));
        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "12#3456"));
        assertThrows(IllegalArgumentException.class, () -> codecs.decode(type, "#12G456"));
    }

    @Test
    void typedCollectionsRoundTripWithoutErasingElements() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        FlowTypeRef type = FlowTypeRef.parse("map<string,list<permission>>");
        Map<String, List<FlowPermission>> value = Map.of("staff", List.of(new FlowPermission("resync.admin")));

        Object encoded = codecs.encode(type, value);
        Object decoded = codecs.decode(type, encoded);

        Map<?, ?> map = assertInstanceOf(Map.class, decoded);
        List<?> permissions = assertInstanceOf(List.class, map.get("staff"));
        assertEquals(new FlowPermission("resync.admin"), permissions.getFirst());
        assertTrue(codecs.hasCodec(type));
    }

    @Test
    void structuredResultsPreserveFailuresAndTypedValues() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        FlowTypeRef type = FlowTypeRef.parse("result<integer>");
        FlowOperationResult<Integer> failure = FlowOperationResult.failure("DENIED", "Permission Denied", Map.of("permission", "resync.admin"));

        FlowOperationResult<?> decoded = assertInstanceOf(FlowOperationResult.class, codecs.decode(type, codecs.encode(type, failure)));

        assertFalse(decoded.success());
        assertEquals("DENIED", decoded.errorCode());
        assertEquals("resync.admin", decoded.details().get("permission"));
        assertTrue(codecs.hasCodec(type));
    }

    @Test
    void managedResourceDefinitionsRetainTheirSemanticTypes() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        GuiDefinition gui = new GuiDefinition("main", "Main", 3);
        JsonObject trade = new JsonObject();
        trade.addProperty("result", "minecraft:stone");

        GuiDefinition decodedGui = assertInstanceOf(GuiDefinition.class,
            codecs.decode(FlowTypeRef.simple("gui_definition"), codecs.encode(FlowTypeRef.simple("gui_definition"), gui)));
        JsonObject decodedTrade = assertInstanceOf(JsonObject.class,
            codecs.decode(FlowTypeRef.simple("trade_definition"), codecs.encode(FlowTypeRef.simple("trade_definition"), trade)));

        assertEquals("main", decodedGui.getId());
        assertEquals("minecraft:stone", decodedTrade.get("result").getAsString());
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("gui_definition")));
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("trade_definition")));
    }

    @Test
    void jobReferencesPreserveObservableStateAcrossTheBoundary() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        FlowJobReference<String> job = new FlowJobReference<>("worldgen-17", "worldgen_compile", "flow:terrain_release");
        job.start();
        job.updateProgress(0.65, Map.of("stage", "noise"));
        job.fail("COMPILE_FAILED", "Noise graph is invalid", Map.of("node", "ridge"));

        FlowJobReference<?> decoded = assertInstanceOf(FlowJobReference.class,
            codecs.decode(FlowTypeRef.simple("job_reference"), codecs.encode(FlowTypeRef.simple("job_reference"), job)));

        assertEquals("worldgen-17", decoded.getId());
        assertEquals("worldgen_compile", decoded.getKind());
        assertEquals("flow:terrain_release", decoded.getOwner());
        assertEquals(FlowJobReference.State.FAILED, decoded.getState());
        assertEquals(0.65, decoded.getProgress());
        assertEquals("noise", decoded.getMetadata().get("stage"));
        assertEquals("COMPILE_FAILED", decoded.getCompletion().join().errorCode());
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("job_reference")));
        ServerId server = ServerId.parseCanonicalText("11111111-1111-5111-8111-111111111111");
        for (String type : List.of("job_reference", "worldgen_job")) {
            TypedValue encoded = CompiledRuntimeValueCodec.encode(server, TypeExpr.named(TypeReference.of("builtin", type)), job);
            TypedValue restored = RuntimeResult.fromCanonical(RuntimeResult.success(encoded).canonicalJson()).value();
            FlowJobReference<?> compiled = assertInstanceOf(FlowJobReference.class, CompiledRuntimeValueCodec.decode(server, restored));
            assertEquals(job.getId(), compiled.getId());
            assertEquals(job.getCreatedAt(), compiled.getCreatedAt());
            assertEquals(job.getState(), compiled.getState());
            assertEquals(job.getMetadata(), compiled.getMetadata());
            assertEquals(job.getCompletion().join(), compiled.getCompletion().join());
        }
    }

    @Test
    void npcHandlesPreserveRuntimeIdentityWithoutPretendingToBeEntities() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        FlowNpcHandle handle = new FlowNpcHandle("guide", "", "11111111-1111-5111-8111-111111111111", true, true, "world", 12.5, 64, -8.25, 90, 15);

        FlowNpcHandle decoded = assertInstanceOf(FlowNpcHandle.class,
            codecs.decode(FlowTypeRef.simple("npc_handle"), codecs.encode(FlowTypeRef.simple("npc_handle"), handle)));

        assertEquals(handle, decoded);
        assertTrue(decoded.packetBacked());
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("npc_handle")));
    }

    @Test
    void classifiedEntityAndItemStructuresRoundTripWithoutBecomingAny() {
        FlowValueCodecRegistry codecs = new FlowValueCodecRegistry();
        Map<String, Object> entityData = Map.of("fuse_ticks", 40, "incendiary", false);
        List<Object> modifiers = List.of(Map.of("type", "minecraft:attack_damage", "amount", 3.0, "operation", "add_value"));

        Map<?, ?> decodedEntityData = assertInstanceOf(Map.class,
            codecs.decode(FlowTypeRef.simple("entity_data"), codecs.encode(FlowTypeRef.simple("entity_data"), entityData)));
        List<?> decodedModifiers = assertInstanceOf(List.class,
            codecs.decode(FlowTypeRef.simple("item_component_list"), codecs.encode(FlowTypeRef.simple("item_component_list"), modifiers)));

        assertEquals(40, decodedEntityData.get("fuse_ticks"));
        assertEquals("minecraft:attack_damage", assertInstanceOf(Map.class, decodedModifiers.getFirst()).get("type"));
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("entity_data")));
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("item_components")));
        assertTrue(codecs.hasCodec(FlowTypeRef.simple("item_component_list")));
    }
}
