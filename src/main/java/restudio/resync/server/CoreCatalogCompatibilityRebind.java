package restudio.resync.server;

import restudio.resync.contract.identity.IdentityCodec;
import restudio.resync.flow.CoreGraphStorageBoundary;
import restudio.resync.flow.function.FunctionRevision;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.graph.FunctionBinding;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.storage.StorageSafety;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

final class CoreCatalogCompatibilityRebind {
    static final String ID = "core-catalog-compatibility-rebind-v1";
    private static final String RESOURCE_ID = "core-resource-reference-rebind-v1";
    private static final String STRING_HANDLE_ID = "core-string-handle-rebind-v1";
    static final String ACTOR = "core-catalog-compatibility-rebind-v1";
    static final String PROOF_ACTOR = "core-catalog-compatibility-proof-v1";
    static final String REGISTRATION = StorageSafety.sha256(PROOF_ACTOR + "|source-envelope|child-before-parent|exact-catalog-only-receipt-chain-v1");
    static final String RESOURCE_REGISTRATION = StorageSafety.sha256(PROOF_ACTOR + "|source-envelope|child-before-parent|resource-references-v1|" + CoreResourceReferences.REGISTRATION);
    static final String STRING_HANDLE_REGISTRATION = StorageSafety.sha256(PROOF_ACTOR + "|source-envelope|child-before-parent|string-handles-v1|"
        + CoreStringHandles.REGISTRATION + "|" + CoreResourceReferences.REGISTRATION);

    private CoreCatalogCompatibilityRebind() {
    }

    static boolean registered(String registration) {
        return REGISTRATION.equals(registration) || RESOURCE_REGISTRATION.equals(registration)
            || STRING_HANDLE_REGISTRATION.equals(registration);
    }

    static boolean eligible(CoreGraphStorageBoundary.Decoded source, CatalogBinding target) {
        if (source == null || target == null
            || source.envelope().assetFormatVersion() != CoreGraphStorageBoundary.CURRENT_ASSET_FORMAT_VERSION) {
            return false;
        }
        CatalogBinding current = graph(source).catalogBinding();
        return current.generation() < target.generation()
            && !current.equals(target);
    }

    static CoreGraphStorageBoundary.Decoded project(CoreGraphStorageBoundary.Decoded source, CatalogBinding target,
                                                     UUID mutationId) {
        return project(source, target, mutationId, Map.of());
    }

    static CoreGraphStorageBoundary.Decoded project(CoreGraphStorageBoundary.Decoded source, CatalogBinding target,
                                                     UUID mutationId, Map<ServerResourceLocator, Long> revisions) {
        return project(source, target, mutationId, revisions, REGISTRATION);
    }

    static CoreGraphStorageBoundary.Decoded project(CoreGraphStorageBoundary.Decoded source, CatalogBinding target,
                                                     UUID mutationId, Map<ServerResourceLocator, Long> revisions,
                                                     String registration) {
        Objects.requireNonNull(source, "Core catalog compatibility source is required");
        Objects.requireNonNull(target, "Core catalog compatibility target is required");
        Objects.requireNonNull(mutationId, "Core catalog compatibility mutation ID is required");
        if (!eligible(source, target)) {
            throw new IllegalArgumentException("Core catalog binding is not eligible for a compatible forward rebind");
        }
        long revision = Math.addExact(source.envelope().assetRevision(), 1L);
        GraphDocument graph = graph(source);
        List<GraphNode> nodes = projectNodes(graph, registration);
        Set<ServerResourceLocator> declared = graph.functions().stream().map(FunctionBinding::function).collect(Collectors.toSet());
        if (!declared.containsAll(revisions.keySet())) {
            throw new IllegalArgumentException("Compatibility Projection Cannot Add A Function Dependency");
        }
        List<FunctionBinding> functions = graph.functions().stream().map(binding -> {
            long current = revisions.getOrDefault(binding.function(), binding.revision());
            if (current < binding.revision()) {
                throw new IllegalArgumentException("Compatibility Projection Cannot Rewind A Function Dependency");
            }
            if (current == binding.revision()) {
                return binding;
            }
            var unknown = binding.unknown();
            if (unknown.contains("catalogRevision")) {
                Object raw = unknown.get("catalogRevision");
                if (!(raw instanceof Number number) || exactRevision(number) != binding.revision()) {
                    throw new IllegalArgumentException("Function Dependency Revision Evidence Is Invalid");
                }
                unknown = unknown.with("catalogRevision", current);
            }
            return new FunctionBinding(binding.function(), current, binding.inputs(), binding.outputs(), unknown);
        }).toList();
        GraphDocument rebound = new GraphDocument(graph.schemaVersion(), graph.resource(), revision, target,
            graph.requiredCapabilities(), nodes, graph.connections(), graph.passthroughs(), graph.variables(), functions,
            graph.unknown());
        CoreGraphStorageBoundary.AssetMetadata metadata = new CoreGraphStorageBoundary.AssetMetadata(
            source.envelope().resourceType(), revision, mutationId, source.envelope().assetActivationState());
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        if (source.graphDocument() != null) {
            return boundary.decode(boundary.encode(rebound, metadata, rebound.resource()), rebound.resource());
        }
        FunctionSourceDocument current = source.functionSourceDocument();
        FunctionSignature signature = current.signature();
        FunctionSignature reboundSignature = new FunctionSignature(signature.function(), new FunctionRevision(revision),
            signature.inputs(), signature.outputs(), signature.unknown());
        FunctionSourceDocument reboundSource = new FunctionSourceDocument(reboundSignature, rebound, current.unknown());
        return boundary.decode(boundary.encode(reboundSource, metadata, rebound.resource()), rebound.resource());
    }

    private static List<GraphNode> projectNodes(GraphDocument graph, String registration) {
        if (REGISTRATION.equals(registration)) return graph.nodes();
        if (STRING_HANDLE_REGISTRATION.equals(registration) && CoreStringHandles.applies(graph)) {
            return CoreStringHandles.nodes(graph, CoreResourceReferences.nodes(graph));
        }
        if (RESOURCE_REGISTRATION.equals(registration)) {
            List<GraphNode> nodes = CoreResourceReferences.nodes(graph);
            if (!nodes.equals(graph.nodes())) return nodes;
        }
        throw new IllegalArgumentException("The graph has no supported changes for the selected catalog compatibility migration");
    }

    static UUID mutationId(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source,
                           CatalogBinding target) {
        return mutationId(resource, source, target, Map.of());
    }

    static UUID mutationId(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source,
                           CatalogBinding target, Map<ServerResourceLocator, Long> revisions) {
        return mutationId(resource, source, target, revisions, REGISTRATION);
    }

    static UUID mutationId(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source,
                           CatalogBinding target, Map<ServerResourceLocator, Long> revisions, String registration) {
        Objects.requireNonNull(resource, "Core catalog compatibility resource is required");
        Objects.requireNonNull(source, "Core catalog compatibility source is required");
        Objects.requireNonNull(target, "Core catalog compatibility target is required");
        if (!registered(registration) || !eligible(source, target) || !resource.equals(graph(source).resource())) {
            throw new IllegalArgumentException("Core catalog compatibility source identity is invalid");
        }
        String seed = String.join("\n", resource.canonicalText(), Long.toString(source.envelope().assetRevision()),
            source.envelope().assetMutationId(), source.envelope().assetHash().canonicalText(),
            graph(source).catalogBinding().canonicalText(), target.canonicalText());
        if (!revisions.isEmpty()) {
            seed += "\n" + revisions.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey().canonicalText() + "@" + entry.getValue()).collect(Collectors.joining("\n"));
        }
        if (REGISTRATION.equals(registration)) {
            return IdentityCodec.deterministicUuid(ID, seed);
        }
        return IdentityCodec.deterministicUuid(RESOURCE_REGISTRATION.equals(registration) ? RESOURCE_ID : STRING_HANDLE_ID,
            registration + "\n" + seed);
    }

    static boolean exactProjection(ServerResourceLocator resource, CoreGraphStorageBoundary.Decoded source,
                                   CoreGraphStorageBoundary.Decoded requested, CatalogBinding target) {
        if (resource == null || source == null || requested == null || target == null || !eligible(source, target)) {
            return false;
        }
        UUID mutationId;
        try {
            mutationId = UUID.fromString(requested.envelope().assetMutationId());
        } catch (RuntimeException invalid) {
            return false;
        }
        if (!mutationId(resource, source, target).equals(mutationId)) {
            return false;
        }
        CoreGraphStorageBoundary boundary = new CoreGraphStorageBoundary();
        return Arrays.equals(boundary.encode(project(source, target, mutationId)), boundary.encode(requested));
    }

    private static long exactRevision(Number value) {
        try {
            return new BigDecimal(value.toString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw new IllegalArgumentException("Function Dependency Revision Evidence Is Invalid", invalid);
        }
    }

    static GraphDocument graph(CoreGraphStorageBoundary.Decoded decoded) {
        Objects.requireNonNull(decoded, "Core graph payload is required");
        return decoded.graphDocument() != null ? decoded.graphDocument() : decoded.functionSourceDocument().graph();
    }
}
