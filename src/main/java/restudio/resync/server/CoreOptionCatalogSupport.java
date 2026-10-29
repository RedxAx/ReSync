package restudio.resync.server;

import restudio.resync.api.OptionCatalogItem;
import restudio.flow.data.FlowDataType;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.catalog.CatalogNodeDescriptor;
import restudio.resync.flow.catalog.CatalogOwned;
import restudio.resync.flow.catalog.CatalogSnapshot;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.InspectorFieldId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.inspector.InspectorOptionSource;
import restudio.resync.flow.protocol.ProtocolRejectionCode;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;
import restudio.resync.flow.type.TypedValue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class CoreOptionCatalogSupport {
    private static volatile List<ProviderBindings> bindingCache = List.of();

    static Binding binding(CatalogSnapshot catalog, ContractRef<InspectorFieldId> sourceRef,
                           ContractRef<CapabilityId> query) {
        Objects.requireNonNull(catalog, "Catalog snapshot is required");
        Objects.requireNonNull(sourceRef, "Option source reference is required");
        Objects.requireNonNull(query, "Option query capability is required");
        CatalogOwned<InspectorOptionSource> owned = catalog.optionSource(sourceRef)
            .orElseThrow(() -> rejected(ProtocolRejectionCode.RESOURCE_TYPE_UNAVAILABLE,
                "Option source is unavailable"));
        InspectorOptionSource descriptor = owned.descriptor();
        if (!descriptor.capability().equals(query) || !owned.key().owner().equals(sourceRef.owner())) {
            throw rejected(ProtocolRejectionCode.RESOURCE_TYPE_UNAVAILABLE,
                "Option source does not own the requested query capability");
        }
        ProviderBinding binding = bindings(catalog).values().get(sourceRef);
        if (binding == null || binding.value() == null) throw rejected(ProtocolRejectionCode.RESOURCE_TYPE_UNAVAILABLE,
            binding == null ? "Option source provider binding is missing or ambiguous in the active catalog" : binding.reason());
        return binding.value();
    }

    private static ProviderBindings bindings(CatalogSnapshot catalog) {
        for (ProviderBindings cached : bindingCache) if (cached.catalog() == catalog) return cached;
        return prepareBindings(catalog);
    }

    private static synchronized ProviderBindings prepareBindings(CatalogSnapshot catalog) {
        for (ProviderBindings cached : bindingCache) if (cached.catalog() == catalog) return cached;
        Map<ContractRef<InspectorFieldId>, Map<String, String>> sources = new LinkedHashMap<>();
        Set<ContractRef<InspectorFieldId>> invalid = new LinkedHashSet<>();
        for (CatalogOwned<CatalogNodeDescriptor> node : catalog.definitions()) {
            collect(node.descriptor(), CatalogNodeDescriptor.Direction.INPUT, "inputs", sources, invalid);
            collect(node.descriptor(), CatalogNodeDescriptor.Direction.OUTPUT, "outputs", sources, invalid);
        }
        Map<ContractRef<InspectorFieldId>, ProviderBinding> values = new LinkedHashMap<>();
        for (CatalogOwned<InspectorOptionSource> option : catalog.optionSources()) {
            ContractRef<InspectorFieldId> key = ContractRef.of(option.key().owner(), option.descriptor().id(), option.key().unknown());
            Map<String, String> providers = sources.get(key);
            if (invalid.contains(key)) {
                values.put(key, new ProviderBinding(null, "Option source provider metadata is unavailable in the active catalog"));
            } else if (providers == null || providers.size() != 1) {
                values.put(key, new ProviderBinding(null, "Option source provider binding is missing or ambiguous in the active catalog"));
            } else {
                values.put(key, new ProviderBinding(new Binding(option.descriptor(), providers.values().iterator().next()), ""));
            }
        }
        ProviderBindings prepared = new ProviderBindings(catalog, Map.copyOf(values));
        List<ProviderBindings> next = new ArrayList<>();
        next.add(prepared);
        bindingCache.stream().limit(3).forEach(next::add);
        bindingCache = List.copyOf(next);
        return prepared;
    }

    private record ProviderBindings(CatalogSnapshot catalog, Map<ContractRef<InspectorFieldId>, ProviderBinding> values) { }
    private record ProviderBinding(Binding value, String reason) { }

    static TypedValue value(TypeExpr type, ServerId serverId, OptionCatalogItem item) {
        Objects.requireNonNull(type, "Option type is required");
        Objects.requireNonNull(serverId, "Option server ID is required");
        if (item == null || item.value() == null || item.value().isBlank()) {
            throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                "Option provider returned a blank identity");
        }
        if (item.typedValue() != null) {
            try {
                TypedValue typed = item.typedValue();
                if (!type.equals(typed.type())) {
                    if (type instanceof TypeExpr.OptionalType optional && optional.element().equals(typed.type())
                        && typed.type() instanceof TypeExpr.ResourceType) {
                        typed = new TypedValue(type, typed.state(), typed.variantId(), typed.value(), typed.locator(), typed.unknown());
                    } else {
                        throw new IllegalArgumentException("Typed option does not match its published type");
                    }
                }
                validateServer(typed.locator(), serverId);
                validateServer(typed.value(), serverId);
                validateSnapshot(typed);
                return typed;
            } catch (RuntimeException failure) {
                throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                    "Option provider returned invalid typed material", failure);
            }
        }
        String value = item.value();
        TypeExpr element = type;
        while (element instanceof TypeExpr.OptionalType optional) element = optional.element();
        if (element instanceof TypeExpr.ResourceType resource) {
            TypeReference reference = resource.resourceType();
            ContractRef<ResourceTypeId> resourceType = ContractRef.of(OwnerId.of(reference.ownerId()),
                ResourceTypeId.of(reference.localId()));
            return TypedValue.locator(type, new ServerResourceLocator(serverId, resourceType, value));
        }
        if (type instanceof TypeExpr.OpaqueType opaque) {
            return TypedValue.opaque(opaque, value);
        }
        if (!(type instanceof TypeExpr.Named named) || !named.arguments().isEmpty()
            || !"builtin".equals(named.reference().ownerId())) {
            throw rejected(ProtocolRejectionCode.UNSUPPORTED_GENERATION,
                "Option provider type does not have an exact scalar materializer");
        }
        Object material = switch (named.reference().localId()) {
            case "string" -> value;
            case "boolean" -> parseBoolean(value);
            case "integer" -> parseInteger(value);
            case "number" -> parseNumber(value);
            case "uuid" -> parseUuid(value);
            default -> symbolicValue(named, value);
        };
        return TypedValue.value(type, material);
    }

    private static void validateServer(Object value, ServerId serverId) {
        if (value instanceof ServerResourceLocator locator && !serverId.equals(locator.serverId())) {
            throw new IllegalArgumentException("Typed option locator belongs to another server");
        }
        if (value instanceof Map<?, ?> map) {
            map.values().forEach(material -> validateServer(material, serverId));
        } else if (value instanceof List<?> list) {
            list.forEach(material -> validateServer(material, serverId));
        }
    }

    private static void validateSnapshot(TypedValue value) {
        if (!(value.type() instanceof TypeExpr.Named type) || !"builtin".equals(type.reference().ownerId())
            || !Set.of("item", "itemstack").contains(type.reference().localId())) {
            return;
        }
        if (value.state() != TypedValue.State.VALUE || !(value.value() instanceof Map<?, ?> snapshot)
            || !snapshot.keySet().equals(Set.of("format", "data", "material", "amount"))
            || !"paper-item-v1".equals(snapshot.get("format"))
            || !(snapshot.get("data") instanceof String data) || data.isBlank()
            || !(snapshot.get("material") instanceof String material) || material.isBlank()
            || !(snapshot.get("amount") instanceof Number amount) || !Double.isFinite(amount.doubleValue())
            || amount.doubleValue() != amount.intValue() || amount.intValue() < 0) {
            throw new IllegalArgumentException("Typed item option requires an exact item snapshot");
        }
    }

    private static String symbolicValue(TypeExpr.Named named, String value) {
        FlowDataType type = FlowDataType.fromString(named.reference().localId());
        if (type.isResolved() && "builtin".equals(type.getOwner())
            && named.reference().localId().equals(type.getId())
            && (type.getJavaType().isEnum() || type.getJavaType() == String.class
                || Set.of("sound", "biome", "enchantment", "potion_effect", "named_text_color").contains(type.getId()))) {
            return value;
        }
        throw rejected(ProtocolRejectionCode.UNSUPPORTED_GENERATION,
            "Option provider type does not have an exact scalar materializer");
    }

    static Object material(TypedValue value) {
        if (value == null || value.state() == TypedValue.State.ABSENT) {
            return null;
        }
        return value.locator() != null ? value.locator().canonicalText() : value.value();
    }

    private static void collect(CatalogNodeDescriptor node, CatalogNodeDescriptor.Direction direction,
                                String field, Map<ContractRef<InspectorFieldId>, Map<String, String>> sources,
                                Set<ContractRef<InspectorFieldId>> invalid) {
        List<CatalogNodeDescriptor.Pin> pins = node.pins().stream()
            .filter(pin -> pin.direction() == direction).toList();
        Set<ContractRef<InspectorFieldId>> references = new LinkedHashSet<>();
        pins.stream().map(CatalogNodeDescriptor.Pin::optionSource).filter(Objects::nonNull).forEach(references::add);
        if (references.isEmpty()) return;
        List<?> authoredPins = authoredPins(node, field);
        if (authoredPins == null || authoredPins.size() != pins.size()) {
            invalid.addAll(references);
            return;
        }
        for (int index = 0; index < pins.size(); index++) {
            CatalogNodeDescriptor.Pin pin = pins.get(index);
            if (pin.optionSource() == null) continue;
            Object raw = authoredPins.get(index);
            if (!(raw instanceof Map<?, ?> values) || !validPinId(values, pin.id().value())
                || !validDirection(values.get("direction"), direction)
                || !(values.get("optionsSource") instanceof String source) || source.isBlank()) {
                invalid.add(pin.optionSource());
                continue;
            }
            String provider = source.strip();
            sources.computeIfAbsent(pin.optionSource(), ignored -> new LinkedHashMap<>())
                .putIfAbsent(provider.toLowerCase(Locale.ROOT), provider);
        }
    }

    private static List<?> authoredPins(CatalogNodeDescriptor node, String field) {
        Map<String, Object> metadata = node.metadata();
        Object canonical = metadata.get("authoredSource");
        if (canonical instanceof Map<?, ?> authored && authored.get(field) instanceof List<?> pins) {
            return pins;
        }
        Object legacy = metadata.get(field);
        return legacy instanceof List<?> pins ? pins : null;
    }

    private static boolean validDirection(Object raw, CatalogNodeDescriptor.Direction direction) {
        return raw == null || direction.name().equalsIgnoreCase(String.valueOf(raw));
    }

    private static boolean validPinId(Map<?, ?> values, String pinId) {
        Object canonical = values.get("id");
        return canonical != null ? pinId.equals(canonical) : pinId.equals(values.get("name"));
    }

    private static Boolean parseBoolean(String value) {
        if ("true".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value)) {
            return Boolean.FALSE;
        }
        throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
            "Option provider returned a noncanonical boolean");
    }

    private static BigInteger parseInteger(String value) {
        if (!value.matches("0|-?[1-9][0-9]*")) {
            throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                "Option provider returned a noncanonical integer");
        }
        try {
            return new BigInteger(value);
        } catch (NumberFormatException exception) {
            throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                "Option provider returned an invalid integer", exception);
        }
    }

    private static BigDecimal parseNumber(String value) {
        try {
            BigDecimal parsed = CanonicalJson.parseDecimal(value);
            if (!CanonicalJson.canonicalDecimal(parsed).equals(value)) {
                throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                    "Option provider returned a noncanonical number");
            }
            return parsed;
        } catch (OptionQueryAuthority.Rejected rejection) {
            throw rejection;
        } catch (RuntimeException exception) {
            throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                "Option provider returned an invalid number", exception);
        }
    }

    private static UUID parseUuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equals(value)) {
                throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                    "Option provider returned a noncanonical UUID");
            }
            return parsed;
        } catch (OptionQueryAuthority.Rejected rejection) {
            throw rejection;
        } catch (RuntimeException exception) {
            throw rejected(ProtocolRejectionCode.RESOURCE_READ_UNAVAILABLE,
                "Option provider returned an invalid UUID", exception);
        }
    }

    private static OptionQueryAuthority.Rejected rejected(ProtocolRejectionCode code, String message) {
        return new OptionQueryAuthority.Rejected(code, message);
    }

    private static OptionQueryAuthority.Rejected rejected(ProtocolRejectionCode code, String message,
                                                           Throwable cause) {
        return new OptionQueryAuthority.Rejected(code, message, cause);
    }

    record Binding(InspectorOptionSource descriptor, String providerSourceId) {
        Binding {
            Objects.requireNonNull(descriptor, "Option source descriptor is required");
            providerSourceId = Objects.requireNonNull(providerSourceId, "Provider source ID is required").strip();
            if (providerSourceId.isBlank()) {
                throw new IllegalArgumentException("Provider source ID is required");
            }
        }
    }

    private CoreOptionCatalogSupport() {
    }
}
