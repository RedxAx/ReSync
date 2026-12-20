package restudio.resync.customcontent;

import org.junit.jupiter.api.Test;
import restudio.flow.data.CustomContentDefinition;
import restudio.flow.data.CustomContentGraphAdapter;
import restudio.flow.data.FlowSerializer;
import restudio.flow.data.FlowGraph;
import restudio.resync.api.OptionCatalogItem;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomContentCompatibilityTest {
    private static final List<String> SPECIALIZED_COMPONENT_IDS = List.of(
        "minecraft:axolotl/variant",
        "minecraft:cat/variant",
        "minecraft:cat/sound_variant",
        "minecraft:cat/collar",
        "minecraft:chicken/variant",
        "minecraft:chicken/sound_variant",
        "minecraft:cow/variant",
        "minecraft:cow/sound_variant",
        "minecraft:fox/variant",
        "minecraft:frog/variant",
        "minecraft:horse/variant",
        "minecraft:llama/variant",
        "minecraft:map_color",
        "minecraft:map_decorations",
        "minecraft:map_id",
        "minecraft:map_post_processing",
        "minecraft:mooshroom/variant",
        "minecraft:painting/variant",
        "minecraft:parrot/variant",
        "minecraft:pig/variant",
        "minecraft:pig/sound_variant",
        "minecraft:rabbit/variant",
        "minecraft:salmon/size",
        "minecraft:sheep/color",
        "minecraft:shulker/color",
        "minecraft:tropical_fish/base_color",
        "minecraft:tropical_fish/pattern",
        "minecraft:tropical_fish/pattern_color",
        "minecraft:villager/variant",
        "minecraft:wolf/variant",
        "minecraft:wolf/sound_variant",
        "minecraft:wolf/collar",
        "minecraft:zombie_nautilus/variant"
    );
    private static final List<String> VANILLA_26_2_COMPONENT_IDS = List.of(
        "minecraft:additional_trade_cost",
        "minecraft:attack_range",
        "minecraft:attribute_modifiers",
        "minecraft:axolotl/variant",
        "minecraft:banner_patterns",
        "minecraft:base_color",
        "minecraft:bees",
        "minecraft:blocks_attacks",
        "minecraft:block_entity_data",
        "minecraft:block_state",
        "minecraft:break_sound",
        "minecraft:bucket_entity_data",
        "minecraft:bundle_contents",
        "minecraft:can_break",
        "minecraft:can_place_on",
        "minecraft:cat/collar",
        "minecraft:cat/sound_variant",
        "minecraft:cat/variant",
        "minecraft:charged_projectiles",
        "minecraft:chicken/variant",
        "minecraft:chicken/sound_variant",
        "minecraft:consumable",
        "minecraft:container",
        "minecraft:container_loot",
        "minecraft:cow/sound_variant",
        "minecraft:cow/variant",
        "minecraft:creative_slot_lock",
        "minecraft:custom_data",
        "minecraft:custom_model_data",
        "minecraft:custom_name",
        "minecraft:damage",
        "minecraft:damage_resistant",
        "minecraft:damage_type",
        "minecraft:death_protection",
        "minecraft:debug_stick_state",
        "minecraft:dye",
        "minecraft:dyed_color",
        "minecraft:enchantable",
        "minecraft:enchantments",
        "minecraft:enchantment_glint_override",
        "minecraft:entity_data",
        "minecraft:equippable",
        "minecraft:fireworks",
        "minecraft:firework_explosion",
        "minecraft:food",
        "minecraft:fox/variant",
        "minecraft:frog/variant",
        "minecraft:glider",
        "minecraft:horse/variant",
        "minecraft:instrument",
        "minecraft:intangible_projectile",
        "minecraft:item_model",
        "minecraft:item_name",
        "minecraft:jukebox_playable",
        "minecraft:kinetic_weapon",
        "minecraft:llama/variant",
        "minecraft:lock",
        "minecraft:lodestone_tracker",
        "minecraft:lore",
        "minecraft:map_color",
        "minecraft:map_decorations",
        "minecraft:map_id",
        "minecraft:map_post_processing",
        "minecraft:max_damage",
        "minecraft:max_stack_size",
        "minecraft:minimum_attack_charge",
        "minecraft:mooshroom/variant",
        "minecraft:note_block_sound",
        "minecraft:ominous_bottle_amplifier",
        "minecraft:painting/variant",
        "minecraft:parrot/variant",
        "minecraft:piercing_weapon",
        "minecraft:pig/sound_variant",
        "minecraft:pig/variant",
        "minecraft:potion_contents",
        "minecraft:potion_duration_scale",
        "minecraft:pot_decorations",
        "minecraft:profile",
        "minecraft:provides_banner_patterns",
        "minecraft:provides_trim_material",
        "minecraft:rabbit/variant",
        "minecraft:rarity",
        "minecraft:recipes",
        "minecraft:repairable",
        "minecraft:repair_cost",
        "minecraft:salmon/size",
        "minecraft:sheep/color",
        "minecraft:shulker/color",
        "minecraft:stored_enchantments",
        "minecraft:sulfur_cube_content",
        "minecraft:suspicious_stew_effects",
        "minecraft:swing_animation",
        "minecraft:tool",
        "minecraft:tooltip_display",
        "minecraft:tooltip_style",
        "minecraft:trim",
        "minecraft:tropical_fish/base_color",
        "minecraft:tropical_fish/pattern",
        "minecraft:tropical_fish/pattern_color",
        "minecraft:unbreakable",
        "minecraft:use_cooldown",
        "minecraft:use_effects",
        "minecraft:use_remainder",
        "minecraft:villager/variant",
        "minecraft:weapon",
        "minecraft:wolf/collar",
        "minecraft:wolf/sound_variant",
        "minecraft:wolf/variant",
        "minecraft:writable_book_content",
        "minecraft:written_book_content",
        "minecraft:zombie_nautilus/variant"
    );

    @Test
    void validatorAcceptsGraphDerivedDefaultContent() {
        CustomContentValidator validator = new CustomContentValidator();

        for (String type : new String[]{"item", "block", "armor", "projectile"}) {
            FlowGraph graph = CustomContentGraphAdapter.createContentGraph("flow_default_" + type, type, "Default " + type);
            CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(graph);

            assertTrue(validator.validate(definition).isEmpty(), () -> type + " should be valid");
        }
    }

    @Test
    void validatorRejectsUnsafeProjectileConfiguration() {
        FlowGraph graph = CustomContentGraphAdapter.createContentGraph("unsafe_projectile", "projectile", "Unsafe Projectile");
        graph.getContentProperties().put("projectile.entity_type", "ZOMBIE");
        graph.getContentProperties().put("projectile.launch_source", "Unknown");
        graph.getContentProperties().put("projectile.speed", "NaN");
        graph.getContentProperties().put("projectile.sound_pitch", 4.0);
        graph.getContentProperties().put("projectile.fire_sound", "invalid sound");
        CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(graph);

        List<String> errors = new CustomContentValidator().validate(definition);

        assertTrue(errors.stream().anyMatch(error -> error.contains("must create a projectile")));
        assertTrue(errors.stream().anyMatch(error -> error.contains("launch source")));
        assertTrue(errors.stream().anyMatch(error -> error.contains("speed")));
        assertTrue(errors.stream().anyMatch(error -> error.contains("sound pitch")));
        assertTrue(errors.stream().anyMatch(error -> error.contains("fire sound")));
    }

    @Test
    void graphAdapterRoundTripsStudioFields() {
        FlowGraph graph = CustomContentGraphAdapter.createContentGraph("studio_item", "item", "Studio Item");
        CustomContentGraphAdapter.setContentProperty(graph, "custom_model_data", 42);
        CustomContentGraphAdapter.setContentProperty(graph, "components", Map.of(
            "minecraft:custom_model_data", Map.of("floats", List.of(8.0)),
            "minecraft:tooltip_display", Map.of("hidden_components", List.of("minecraft:attribute_modifiers"))
        ));
        CustomContentGraphAdapter.setContentProperty(graph, "lore", "Line One, Line Two");
        CustomContentGraphAdapter.setContentProperty(graph, "tags", "rare, quest");
        CustomContentGraphAdapter.setContentProperty(graph, "enabled", false);
        CustomContentGraphAdapter.setContentProperty(graph, "priority", 7);
        CustomContentGraphAdapter.setEnabledTriggerBranches(graph, List.of("use", "hit_entity", "while_holding"));

        CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(graph);

        assertEquals(42, definition.getCustomModelData());
        assertEquals(List.of(8.0), ((Map<?, ?>) definition.getComponents().get("minecraft:custom_model_data")).get("floats"));
        assertEquals(List.of("minecraft:attribute_modifiers"), ((Map<?, ?>) definition.getComponents().get("minecraft:tooltip_display")).get("hidden_components"));
        assertEquals(List.of("Line One", "Line Two"), definition.getLore());
        assertEquals(List.of("rare", "quest"), definition.getTags());
        assertEquals(3, definition.getAbilities().size());
        assertTrue(definition.getAbilities().stream().allMatch(binding -> !binding.isEnabled()));
        assertTrue(definition.getAbilities().stream().allMatch(binding -> binding.getRule().getPriority() == 7));
    }

    @Test
    void customContentSerializationPreservesUnknownNestedComponents() {
        CustomContentDefinition definition = new CustomContentDefinition();
        definition.setId("nested_components");
        definition.setType("item");
        definition.setDisplayName("Nested Components");
        definition.setMaterial("STICK");
        Map<String, Object> food = new LinkedHashMap<>();
        food.put("nutrition", 4);
        food.put("effects", List.of(Map.of("effect", Map.of("type", "minecraft:speed", "duration", 120))));
        definition.setComponents(Map.of("minecraft:food", food));

        CustomContentDefinition roundTrip = FlowSerializer.deserializeCustomContent(FlowSerializer.serializeCustomContent(definition));

        Map<?, ?> roundTripFood = (Map<?, ?>) roundTrip.getComponents().get("minecraft:food");
        assertEquals(4.0, ((Number) roundTripFood.get("nutrition")).doubleValue());
        List<?> effects = (List<?>) roundTripFood.get("effects");
        Map<?, ?> firstEffect = (Map<?, ?>) effects.getFirst();
        Map<?, ?> effect = (Map<?, ?>) firstEffect.get("effect");
        assertEquals("minecraft:speed", effect.get("type"));
        assertEquals(120.0, ((Number) effect.get("duration")).doubleValue());
    }

    @Test
    void validatorRejectsUnnamespacedComponentIds() {
        CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(CustomContentGraphAdapter.createContentGraph("bad_component", "item", "Bad Component"));
        definition.setComponents(Map.of("custom_model_data", 1));

        List<String> errors = new CustomContentValidator().validate(definition);

        assertTrue(errors.stream().anyMatch(error -> error.contains("Component id must be namespaced")));
    }

    @Test
    void componentsPreserveLegacyOverlapAsAdvancedSourceOfTruth() {
        CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(CustomContentGraphAdapter.createContentGraph("component_precedence", "item", "Component Precedence"));
        definition.setCustomModelData(7);
        definition.setLore(List.of("Legacy Lore"));
        definition.setComponents(Map.of(
            "minecraft:custom_model_data", Map.of("floats", List.of(99.0)),
            "minecraft:lore", List.of("Component Lore")
        ));

        assertEquals(7, definition.getCustomModelData());
        assertEquals(List.of("Legacy Lore"), definition.getLore());
        assertEquals(List.of(99.0), ((Map<?, ?>) definition.getComponents().get("minecraft:custom_model_data")).get("floats"));
        assertEquals(List.of("Component Lore"), definition.getComponents().get("minecraft:lore"));
    }

    @Test
    void schemaServiceUsesInjectedDiscoveryAndExampleFallback() {
        Map<String, Object> food = new LinkedHashMap<>(Map.of("nutrition", 4.0));
        ItemAttributeSchemaService service = new ItemAttributeSchemaService(
            List.of("minecraft:food", "minecraft:tooltip_display"),
            Map.of("minecraft:food", food),
            true
        );
        food.put("nutrition", 20.0);

        List<String> values = service.values("STICK");

        assertTrue(values.contains("minecraft:food"));
        assertTrue(values.contains("minecraft:tooltip_display"));
        List<OptionCatalogItem> catalog = service.catalog("STICK");
        OptionCatalogItem item = catalog.stream().filter(value -> value.value().equals("minecraft:food")).findFirst().orElseThrow();
        Map<?, ?> example = (Map<?, ?>) item.metadata().get("exampleValue");
        assertEquals(4, ((Number) example.get("nutrition")).intValue());
        assertThrows(UnsupportedOperationException.class, () -> example.remove("nutrition"));
        assertThrows(UnsupportedOperationException.class, catalog::clear);
        String revision = service.revision("STICK");
        service.onResourcesReloaded(null);
        assertNotEquals(revision, service.revision("STICK"));
        assertEquals(catalog, service.catalog("STICK"));
    }

    @Test
    void schemaServiceKeepsComponentsThatDoNotApplyToMaterial() {
        ItemAttributeSchemaService service = new ItemAttributeSchemaService(
            List.of("minecraft:food", "minecraft:axolotl/variant"),
            Map.of(
                "minecraft:food", Map.of("nutrition", 4.0),
                "minecraft:axolotl/variant", "lucy"
            ),
            true,
            Map.of(
                "minecraft:food", true,
                "minecraft:axolotl/variant", false
            )
        );

        List<OptionCatalogItem> items = service.catalog("STICK");
        List<String> values = items.stream().map(OptionCatalogItem::value).toList();

        assertTrue(values.contains("minecraft:food"));
        assertTrue(values.contains("minecraft:axolotl/variant"));
        OptionCatalogItem variant = items.stream()
            .filter(item -> "minecraft:axolotl/variant".equals(item.value()))
            .findFirst()
            .orElseThrow();
        assertEquals("Entity Variants", variant.group());
        assertFalse(Boolean.TRUE.equals(variant.metadata().get("applicable")));
    }

    @Test
    void schemaServiceUsesRuntimeDiscoveryWithoutSchemaBackfill() {
        ItemAttributeSchemaService service = new ItemAttributeSchemaService(
            List.of("minecraft:food", "minecraft:consumable"),
            Map.of(),
            false
        );

        List<String> values = service.values("STICK");

        assertTrue(values.contains("minecraft:food"));
        assertTrue(values.contains("minecraft:consumable"));
        assertEquals(2, values.size());
    }

    @Test
    void schemaServiceDoesNotExposeSchemaOnlyComponentsAsCompatible() {
        ItemAttributeSchemaService service = new ItemAttributeSchemaService(
            List.of(),
            Map.of(),
            false
        );

        assertTrue(service.values("STICK").isEmpty());
    }

    @Test
    void schemaServiceReportsUnsupportedRoundTripValidation() {
        ItemAttributeSchemaService service = new ItemAttributeSchemaService(
            List.of("minecraft:food"),
            Map.of(),
            false
        );

        List<Map<String, Object>> errors = service.validate("STICK", Map.of("minecraft:food", Map.of("nutrition", 4.0)));

        assertTrue(errors.stream().anyMatch(error -> String.valueOf(error.get("message")).contains("Item component JSON is not available")));
    }
}
