package restudio.resync.flow.graph;

import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.flow.canonical.CanonicalLimits;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.function.FunctionLocator;
import restudio.resync.flow.function.FunctionParameterContract;
import restudio.resync.flow.function.FunctionRevision;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.ResourceKey;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.type.TypedValue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class CoreResourceCopies {
    public static final int MAX_RESOURCES = 1024;

    private CoreResourceCopies() {
    }

    public static Map<ServerResourceLocator, ServerResourceLocator> identities(ServerResourceLocator source,
        ServerResourceLocator target, Map<ServerResourceLocator, ServerResourceLocator> copies) {
        Objects.requireNonNull(source, "Copy Source Is Required");
        Objects.requireNonNull(target, "Copy Target Is Required");
        if (!source.type().equals(target.type())) {
            throw new IllegalArgumentException("Copy Source And Target Must Have The Same Resource Type");
        }
        Map<ServerResourceLocator, ServerResourceLocator> checked = new LinkedHashMap<>(Objects.requireNonNull(copies, "Copied Resources Are Required"));
        ServerResourceLocator previous = checked.putIfAbsent(source, target);
        if (checked.size() > MAX_RESOURCES || previous != null && !previous.equals(target)) {
            throw new IllegalArgumentException("Copied Resource Identities Are Invalid");
        }
        Set<ServerResourceLocator> targets = new HashSet<>();
        checked.forEach((origin, destination) -> {
            if (origin == null || destination == null || !origin.type().equals(destination.type())
                || !origin.owner().equals(source.owner()) || !origin.serverId().equals(source.serverId())
                || !destination.serverId().equals(target.serverId()) || origin.equals(destination) || !targets.add(destination)) {
                throw new IllegalArgumentException("Copied Resources Must Have Distinct Typed Targets In One Server");
            }
        });
        return Map.copyOf(checked);
    }

    public static GraphDocument graph(GraphDocument source, ServerResourceLocator target, long revision,
        CatalogBinding binding, Map<ServerResourceLocator, ServerResourceLocator> copies) {
        return graph(source, target, revision, binding, copies, null);
    }

    public static GraphDocument graph(GraphDocument source, ServerResourceLocator target, long revision,
        CatalogBinding binding, Map<ServerResourceLocator, ServerResourceLocator> copies, Callables callables) {
        Map<ServerResourceLocator, ServerResourceLocator> identities = identities(source.resource(), target, copies);
        Map<ContractRef<NodeId>, Callable> replacements = new LinkedHashMap<>();
        Map<ServerResourceLocator, Callable> functions = new LinkedHashMap<>();
        for (Map.Entry<ServerResourceLocator, ServerResourceLocator> entry : identities.entrySet()) {
            if (!"function".equals(entry.getKey().resourceType().value())) continue;
            boolean bound = source.functions().stream().anyMatch(function -> function.function().equals(entry.getKey()));
            Callable original = callables == null ? null : callables.find(entry.getKey());
            boolean called = original != null && source.nodes().stream().anyMatch(node -> node.definition().equals(original.definition()));
            if (!bound && !called) continue;
            if (callables == null || !binding.equals(callables.binding())) {
                throw new IllegalArgumentException("Copied Function Calls Require The Current Catalog");
            }
            Callable destination = callables.require(entry.getValue());
            if (original == null) throw new IllegalArgumentException("Copied Function Has No Exact Source Definition");
            replacements.put(original.definition(), destination);
            functions.put(entry.getKey(), destination);
        }
        Set<ContractRef<CapabilityId>> required = new LinkedHashSet<>(source.requiredCapabilities());
        Set<ContractRef<CapabilityId>> retained = new LinkedHashSet<>();
        if (callables != null) {
            source.nodes().stream().filter(node -> !replacements.containsKey(node.definition())).forEach(node -> {
                Callable fact = callables.definitions().get(node.definition());
                if (fact != null) retained.addAll(fact.capabilities());
            });
            source.functions().stream().filter(function -> !functions.containsKey(function.function())).forEach(function -> {
                Callable fact = callables.find(function.function());
                if (fact != null) retained.addAll(fact.capabilities());
            });
            source.nodes().forEach(node -> {
                if (replacements.containsKey(node.definition())
                    && node.definitionVersion() != callables.definitions().get(node.definition()).schemaVersion()) {
                    throw new IllegalArgumentException("Copied Function Definition Version Changed");
                }
            });
            replacements.forEach((definition, destination) -> {
                Callable original = callables.definitions().get(definition);
                original.capabilities().stream().filter(capability -> !retained.contains(capability)).forEach(required::remove);
            });
            replacements.values().forEach(destination -> required.addAll(destination.capabilities()));
        }
        return new GraphDocument(source.schemaVersion(), locator(source.resource(), identities), revision, binding, required,
            source.nodes().stream().map(node -> node(node, identities, replacements.get(node.definition()))).toList(), source.connections(), source.passthroughs(),
            source.variables().stream().map(variable -> new GraphVariable(variable.variableId(), variable.name(), variable.type(),
                value(variable.value(), identities), variable.unknown())).toList(),
            source.functions().stream().map(function -> function(function, identities, functions.get(function.function()))).toList(), source.unknown());
    }

    public static FunctionSourceDocument function(FunctionSourceDocument source, ServerResourceLocator target, long revision,
        CatalogBinding binding, Map<ServerResourceLocator, ServerResourceLocator> copies) {
        return function(source, target, revision, binding, copies, null);
    }

    public static FunctionSourceDocument function(FunctionSourceDocument source, ServerResourceLocator target, long revision,
        CatalogBinding binding, Map<ServerResourceLocator, ServerResourceLocator> copies, Callables callables) {
        Map<ServerResourceLocator, ServerResourceLocator> identities = identities(source.graph().resource(), target, copies);
        FunctionSignature signature = source.signature();
        GraphDocument graph = graph(source.graph(), target, revision, binding, identities, callables);
        FunctionSignature copied = new FunctionSignature(new FunctionLocator(graph.resource()), FunctionRevision.of(revision),
            signature.inputs().stream().map(parameter -> contract(parameter, identities)).toList(),
            signature.outputs().stream().map(parameter -> contract(parameter, identities)).toList(), signature.unknown());
        return new FunctionSourceDocument(copied, graph, source.unknown());
    }

    public static Callables callables(CatalogBinding binding, String canonicalCatalog,
        Map<ServerResourceLocator, Long> revisions) {
        Objects.requireNonNull(binding, "Copy Catalog Binding Is Required");
        if (revisions.size() > MAX_RESOURCES) {
            throw new IllegalArgumentException("Copy Catalog Identity Is Invalid");
        }
        JsonValue.JsonObject root = CanonicalCodec.requireObject(CanonicalCodec.decode(canonicalCatalog, CanonicalLimits.catalog()));
        if (!text(root, "contentChecksum").equals(binding.catalogChecksum().canonicalText()) || integer(root, "generation") != binding.generation()
            || !text(root, "bindingManifestHash").equals(binding.bindingManifestHash().canonicalText())) {
            throw new IllegalArgumentException("Copy Catalog Binding Is Not Current");
        }
        Map<String, Long> committedRevisions = new LinkedHashMap<>();
        revisions.forEach((resource, revision) -> {
            if (!"function".equals(resource.resourceType().value()) || revision == null || revision < 1L
                || committedRevisions.putIfAbsent(resource.owner().canonicalText() + ":" + resource.id(), revision) != null) {
                throw new IllegalArgumentException("Copy Function Revision Is Invalid");
            }
        });
        Map<ContractRef<NodeId>, Callable> definitions = new LinkedHashMap<>();
        JsonValue.JsonArray nodes = array(root.value("definitions"));
        for (JsonValue value : nodes.values()) {
            JsonValue.JsonObject descriptor = CanonicalCodec.requireObject(value);
            OwnerId owner = OwnerId.of(text(descriptor, "ownerId"));
            if (!"active".equalsIgnoreCase(text(descriptor, "lifecycle"))) continue;
            String id = "";
            if (descriptor.value("metadata") instanceof JsonValue.JsonObject fields
                && fields.value("customFunctionIdentity") instanceof JsonValue.JsonObject identity) {
                if (owner.value().equals(text(identity, "owner")) && "local".equals(text(identity, "namespace"))) {
                    id = text(identity, "id");
                }
            }
            ContractRef<NodeId> definition = ContractRef.of(owner, NodeId.of(text(descriptor, "id")));
            JsonValue.JsonObject handler = CanonicalCodec.requireObject(descriptor.value("handler"));
            Set<ContractRef<CapabilityId>> capabilities = new LinkedHashSet<>();
            capabilities.add(capability(handler.value("capability")));
            for (JsonValue entry : array(descriptor.value("requiredCapabilities")).values()) capabilities.add(capability(entry));
            Map<String, String> parameters = new LinkedHashMap<>();
            for (JsonValue entry : array(descriptor.value("pins")).values()) {
                JsonValue.JsonObject pin = CanonicalCodec.requireObject(entry);
                String pinId = text(pin, "id");
                if (pinId.startsWith("function-input-") || pinId.startsWith("function-output-")) {
                    if (parameters.putIfAbsent(pinId, pin.value("type").canonicalText()) != null) {
                        throw new IllegalArgumentException("Copy Function Has Duplicate Parameters");
                    }
                }
            }
            long revision = committedRevisions.getOrDefault(owner.canonicalText() + ":" + id, 0L);
            Callable fact = new Callable(id, definition, Math.toIntExact(integer(descriptor, "schemaVersion")), capabilities, revision, parameters);
            if (definitions.putIfAbsent(definition, fact) != null) throw new IllegalArgumentException("Copy Function Definition Is Ambiguous");
        }
        return new Callables(binding, definitions);
    }

    private static FunctionBinding function(FunctionBinding source, Map<ServerResourceLocator, ServerResourceLocator> identities,
                                             Callable callable) {
        if (!identities.containsKey(source.function())) return new FunctionBinding(source.function(), source.revision(),
            source.inputs().stream().map(parameter -> parameter(parameter, identities)).toList(),
            source.outputs().stream().map(parameter -> parameter(parameter, identities)).toList(), source.unknown());
        if (callable == null || callable.revision() < 1L) throw new IllegalArgumentException("Copied Function Is Not Published");
        Map<String, String> parameters = new LinkedHashMap<>();
        source.inputs().forEach(parameter -> parameters.put("function-input-" + parameter.parameterId().canonicalText(), parameter.type().canonicalJson()));
        source.outputs().forEach(parameter -> parameters.put("function-output-" + parameter.parameterId().canonicalText(), parameter.type().canonicalJson()));
        if (!parameters.equals(callable.parameters())) throw new IllegalArgumentException("Copied Function Signature Changed");
        OpaqueData evidence = source.unknown();
        if (evidence.contains("catalogRevision")) {
            Object expected = evidence.get("catalogRevision");
            if (!(expected instanceof Number number) || new BigDecimal(number.toString()).longValueExact() != source.revision()) {
                throw new IllegalArgumentException("Copied Function Revision Evidence Is Invalid");
            }
            evidence = evidence.with("catalogRevision", callable.revision());
        }
        if (evidence.contains("signatureId")) {
            if (!source.function().id().equals(evidence.get("signatureId"))) throw new IllegalArgumentException("Copied Function Signature Evidence Is Invalid");
            evidence = evidence.with("signatureId", callable.functionId());
        }
        return new FunctionBinding(locator(source.function(), identities), callable.revision(),
            source.inputs().stream().map(parameter -> parameter(parameter, identities)).toList(),
            source.outputs().stream().map(parameter -> parameter(parameter, identities)).toList(), evidence);
    }

    private static JsonValue.JsonArray array(JsonValue value) {
        if (!(value instanceof JsonValue.JsonArray array)) throw new IllegalArgumentException("Copy Catalog Array Is Invalid");
        return array;
    }

    private static ContractRef<CapabilityId> capability(JsonValue value) {
        JsonValue.JsonObject reference = CanonicalCodec.requireObject(value);
        return ContractRef.of(OwnerId.of(text(reference, "ownerId")), CapabilityId.of(text(reference, "localId")));
    }

    private static String text(JsonValue.JsonObject value, String field) {
        if (!(value.value(field) instanceof JsonValue.JsonString text) || text.value().isBlank()) {
            throw new IllegalArgumentException("Copy Catalog Field Is Invalid: " + field);
        }
        return text.value();
    }

    private static long integer(JsonValue.JsonObject value, String field) {
        if (!(value.value(field) instanceof JsonValue.JsonNumber number)) throw new IllegalArgumentException("Copy Catalog Number Is Invalid");
        return number.value().longValueExact();
    }

    public record Callable(String functionId, ContractRef<NodeId> definition, int schemaVersion,
                           Set<ContractRef<CapabilityId>> capabilities, long revision, Map<String, String> parameters) {
        public Callable {
            Objects.requireNonNull(functionId);
            Objects.requireNonNull(definition);
            capabilities = Set.copyOf(capabilities);
            parameters = Map.copyOf(parameters);
            if (schemaVersion < 1 || revision < 0L) throw new IllegalArgumentException("Copy Function Facts Are Invalid");
        }
    }

    public static final class Callables {
        private final CatalogBinding binding;
        private final Map<ContractRef<NodeId>, Callable> definitions;
        private final Map<String, Callable> functions;

        public Callables(CatalogBinding binding, Map<ContractRef<NodeId>, Callable> definitions) {
            this.binding = Objects.requireNonNull(binding);
            this.definitions = Map.copyOf(definitions);
            Map<String, Callable> indexed = new LinkedHashMap<>();
            definitions.values().stream().filter(value -> !value.functionId().isEmpty()).forEach(value -> {
                String key = value.definition().owner().canonicalText() + ":" + value.functionId();
                if (indexed.putIfAbsent(key, value) != null) throw new IllegalArgumentException("Copy Function Definition Is Ambiguous");
            });
            functions = Map.copyOf(indexed);
        }

        public CatalogBinding binding() { return binding; }

        public Map<ContractRef<NodeId>, Callable> definitions() { return definitions; }

        private Callable find(ServerResourceLocator function) {
            return functions.get(function.owner().canonicalText() + ":" + function.id());
        }

        public Callable require(ServerResourceLocator function) {
            Callable result = find(function);
            if (result == null || result.revision() < 1L) throw new IllegalArgumentException("Copied Function Is Not Published");
            return result;
        }
    }

    public static List<ServerResourceLocator> order(Map<ServerResourceLocator, GraphDocument> sources, Callables callables) {
        if (sources.size() > MAX_RESOURCES) throw new IllegalArgumentException("Copy Set Is Too Large");
        Map<ServerResourceLocator, Set<ServerResourceLocator>> pending = new LinkedHashMap<>();
        sources.forEach((resource, graph) -> {
            Set<ServerResourceLocator> dependencies = new LinkedHashSet<>();
            graph.functions().stream().map(FunctionBinding::function).filter(sources::containsKey).forEach(dependencies::add);
            if (callables != null) {
                for (GraphNode node : graph.nodes()) {
                    Callable callable = callables.definitions().get(node.definition());
                    if (callable == null || callable.functionId().isEmpty()) continue;
                    sources.keySet().stream().filter(source -> source.owner().equals(callable.definition().owner())
                        && source.id().equals(callable.functionId()) && "function".equals(source.resourceType().value())).forEach(dependencies::add);
                }
            }
            pending.put(resource, dependencies);
        });
        List<ServerResourceLocator> result = new ArrayList<>();
        while (!pending.isEmpty()) {
            ServerResourceLocator next = pending.entrySet().stream().filter(entry -> entry.getValue().isEmpty())
                .map(Map.Entry::getKey).min((left, right) -> {
                    int type = Boolean.compare(!"function".equals(left.resourceType().value()), !"function".equals(right.resourceType().value()));
                    return type == 0 ? left.canonicalText().compareTo(right.canonicalText()) : type;
                }).orElseThrow(() -> new IllegalArgumentException("Recursive Function Copy Sets Are Not Supported"));
            result.add(next);
            pending.remove(next);
            pending.values().forEach(dependencies -> dependencies.remove(next));
        }
        return List.copyOf(result);
    }

    private static FunctionParameter parameter(FunctionParameter source, Map<ServerResourceLocator, ServerResourceLocator> identities) {
        return new FunctionParameter(source.parameterId(), source.name(), source.type(), source.description(),
            value(source.defaultValue(), identities), source.unknown());
    }

    private static FunctionParameterContract contract(FunctionParameterContract source, Map<ServerResourceLocator, ServerResourceLocator> identities) {
        return new FunctionParameterContract(source.id(), source.type(), source.required(), value(source.defaultValue(), identities), source.unknown());
    }

    private static GraphNode node(GraphNode source, Map<ServerResourceLocator, ServerResourceLocator> identities, Callable callable) {
        Map<Object, Object> inspector = new LinkedHashMap<>();
        source.inspector().forEach((pin, entry) -> inspector.put(pin, new PinValue(pin, value(entry.value(), identities), entry.unknown())));
        source.inspectorFields().forEach((field, entry) -> inspector.put(field, value(entry, identities)));
        return new GraphNode(source.instanceId(), callable == null ? source.definition() : callable.definition(),
            callable == null ? source.definitionVersion() : callable.schemaVersion(), source.modeId(), pins(source.values(), identities),
            inspector, source.branches().stream().map(branch -> new BranchBinding(branch.branchId(), branch.selectedCaseId(),
                branch.cases().stream().map(branchCase -> new BranchCase(branchCase.caseId(), pins(branchCase.values(), identities),
                    branchCase.inspectorState(), branchCase.unknown())).toList(), branch.unknown())).toList(),
            source.repeatables().stream().map(repeatable -> new RepeatableBinding(repeatable.groupId(), repeatable.ordered(),
                repeatable.elements().stream().map(element -> new RepeatableElement(element.elementId(), pins(element.values(), identities),
                    element.unknown())).toList(), repeatable.unknown())).toList(), source.inspectorState(), source.x(), source.y(), source.unknown());
    }

    private static Map<PinId, PinValue> pins(Map<PinId, PinValue> source, Map<ServerResourceLocator, ServerResourceLocator> identities) {
        Map<PinId, PinValue> copied = new LinkedHashMap<>();
        source.forEach((pin, entry) -> copied.put(pin, new PinValue(pin, value(entry.value(), identities), entry.unknown())));
        return copied;
    }

    private static TypedValue value(TypedValue source, Map<ServerResourceLocator, ServerResourceLocator> identities) {
        if (source == null) {
            return null;
        }
        return new TypedValue(source.type(), source.state(), source.variantId(),
            source.state() == TypedValue.State.OPAQUE ? source.value() : material(source.value(), identities),
            source.locator() == null ? null : locator(source.locator(), identities), source.unknown());
    }

    private static Object material(Object source, Map<ServerResourceLocator, ServerResourceLocator> identities) {
        if (source instanceof ServerResourceLocator resource) {
            return locator(resource, identities);
        }
        if (source instanceof List<?> values) {
            return values.stream().map(value -> material(value, identities)).toList();
        }
        if (source instanceof Map<?, ?> values) {
            Map<Object, Object> copied = new LinkedHashMap<>();
            values.forEach((key, value) -> copied.put(key, material(value, identities)));
            return copied;
        }
        return source;
    }

    private static ServerResourceLocator locator(ServerResourceLocator source, Map<ServerResourceLocator, ServerResourceLocator> identities) {
        ServerResourceLocator target = identities.get(source);
        return target == null ? source : new ServerResourceLocator(target.serverId(),
            new ResourceKey(target.type(), target.id(), source.key().unknown()), source.unknown());
    }
}
