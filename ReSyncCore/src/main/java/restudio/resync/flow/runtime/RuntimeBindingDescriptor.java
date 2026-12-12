package restudio.resync.flow.runtime;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.canonical.CanonicalLimits;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.OperationId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.ProviderId;
import restudio.resync.flow.type.TypeExpr;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class RuntimeBindingDescriptor {
    private final ContractRef<CapabilityId> capability;
    private final ContractRef<OperationId> operation;
    private final ContractRef<ProviderId> provider;
    private final String providerVersion;
    private final List<TypeExpr> inputs;
    private final List<TypeExpr> outputs;
    private final RuntimeSemantics semantics;
    private final boolean available;
    private final Map<String, Object> unknown;
    private final List<RuntimeOperationDescriptor.Pin> pins;
    private final RuntimeOperationDescriptor definition;
    private final RuntimeBindingKey key;
    private final ContentHash fingerprint;
    private final CanonicalJson.CanonicalFragment manifestEntry;
    private volatile ContentHash definitionFingerprint;

    public RuntimeBindingDescriptor(
        ContractRef<CapabilityId> capability,
        ContractRef<OperationId> operation,
        ContractRef<ProviderId> provider,
        String providerVersion,
        List<TypeExpr> inputs,
        List<TypeExpr> outputs,
        RuntimeSemantics semantics,
        boolean available,
        Map<String, Object> unknown,
        List<RuntimeOperationDescriptor.Pin> pins
    ) {
        this(capability, operation, provider, providerVersion, inputs, outputs, semantics, available, unknown, pins, null);
    }

    private RuntimeBindingDescriptor(
        ContractRef<CapabilityId> capability,
        ContractRef<OperationId> operation,
        ContractRef<ProviderId> provider,
        String providerVersion,
        List<TypeExpr> inputs,
        List<TypeExpr> outputs,
        RuntimeSemantics semantics,
        boolean available,
        Map<String, Object> unknown,
        List<RuntimeOperationDescriptor.Pin> pins,
        RuntimeOperationDescriptor definition
    ) {
        capability = Objects.requireNonNull(capability, "Capability Is Required");
        operation = Objects.requireNonNull(operation, "Operation Is Required");
        provider = Objects.requireNonNull(provider, "Provider Is Required");
        providerVersion = Objects.requireNonNull(providerVersion, "Provider Version Is Required");
        if (definition == null) {
            inputs = List.copyOf(Objects.requireNonNull(inputs, "Inputs Are Required"));
            outputs = List.copyOf(Objects.requireNonNull(outputs, "Outputs Are Required"));
            pins = immutablePins(pins, inputs, outputs);
            unknown = RuntimeCanonicalSupport.unknown(unknown, "Binding Unknown Data");
        }
        semantics = Objects.requireNonNull(semantics, "Runtime Semantics Are Required");
        RuntimeCanonicalSupport.rejectCollisions(unknown, "Binding Unknown Data", Set.of(
            "capability", "operation", "provider", "providerVersion", "inputs", "outputs", "pins", "semantics", "available", "fingerprint"));
        if (providerVersion.isEmpty() || !providerVersion.equals(providerVersion.trim())) {
            throw new IllegalArgumentException("Provider Version Is Required");
        }
        this.definition = definition != null && exactPinTypes(definition) ? definition : null;
        this.key = new RuntimeBindingKey(capability, operation);
        this.capability = capability;
        this.operation = operation;
        this.provider = provider;
        this.providerVersion = providerVersion;
        this.inputs = inputs;
        this.outputs = outputs;
        this.semantics = semantics;
        this.available = available;
        this.unknown = unknown;
        this.pins = pins;
        Map<String, Object> canonical = canonicalValueWithoutFingerprint();
        if (definition != null && stable(canonical)) {
            Map<String, Object> fields = new LinkedHashMap<>(canonical);
            for (String field : List.of("inputs", "outputs", "pins", "semantics")) {
                fields.put(field, CanonicalJson.prepare(fields.get(field), CanonicalLimits.standard()));
            }
            fingerprint = ContentHash.of(CanonicalJson.sha256("runtime-binding", fields));
            fields.put("fingerprint", fingerprint.canonicalText());
            manifestEntry = CanonicalJson.prepare(fields, CanonicalLimits.standard());
        } else {
            Map<String, Object> execution = RuntimeCanonicalSupport.mapExecution(canonical);
            fingerprint = stable(execution) ? ContentHash.of(CanonicalJson.sha256("runtime-binding", execution)) : null;
            manifestEntry = null;
        }
    }

    public RuntimeBindingDescriptor(
        ContractRef<CapabilityId> capability,
        ContractRef<OperationId> operation,
        ContractRef<ProviderId> provider,
        String providerVersion,
        List<RuntimeOperationDescriptor.Pin> pins,
        RuntimeSemantics semantics,
        boolean available
    ) {
        this(capability, operation, provider, providerVersion, inputTypes(pins), outputTypes(pins), semantics, available, Map.of(), pins);
    }

    public RuntimeBindingDescriptor(
        ContractRef<CapabilityId> capability,
        ContractRef<OperationId> operation,
        ContractRef<ProviderId> provider,
        String providerVersion,
        List<RuntimeOperationDescriptor.Pin> pins,
        RuntimeSemantics semantics,
        boolean available,
        Map<String, ?> unknown
    ) {
        this(capability, operation, provider, providerVersion, inputTypes(pins), outputTypes(pins), semantics, available,
            RuntimeCanonicalSupport.unknown(unknown, "Binding Unknown Data"), pins);
    }

    public RuntimeBindingDescriptor(RuntimeOperationDescriptor operation, ContractRef<ProviderId> provider, String providerVersion, boolean available) {
        this(operation.capability(), operation.operation(), provider, providerVersion, operation.inputs(), operation.outputs(),
            operation.semantics(), available, operation.unknown(), operation.pins(), operation);
    }

    public RuntimeBindingDescriptor(
        RuntimeOperationDescriptor operation,
        ContractRef<ProviderId> provider,
        String providerVersion,
        boolean available,
        Map<String, ?> unknown
    ) {
        this(operation.capability(), operation.operation(), provider, providerVersion, operation.inputs(), operation.outputs(), operation.semantics(), available,
            RuntimeCanonicalSupport.combineUnknown(operation.unknown(), unknown, "Binding Unknown Data"), operation.pins());
    }

    public ContractRef<CapabilityId> capability() {
        return capability;
    }

    public ContractRef<OperationId> operation() {
        return operation;
    }

    public ContractRef<ProviderId> provider() {
        return provider;
    }

    public String providerVersion() {
        return providerVersion;
    }

    public List<TypeExpr> inputs() {
        return inputs;
    }

    public List<TypeExpr> outputs() {
        return outputs;
    }

    public RuntimeSemantics semantics() {
        return semantics;
    }

    public boolean available() {
        return available;
    }

    public Map<String, Object> unknown() {
        return unknown;
    }

    public List<RuntimeOperationDescriptor.Pin> pins() {
        return pins;
    }

    @Override
    public boolean equals(Object value) {
        if (this == value) return true;
        if (!(value instanceof RuntimeBindingDescriptor other)) return false;
        return capability.equals(other.capability) && operation.equals(other.operation)
            && provider.equals(other.provider) && providerVersion.equals(other.providerVersion)
            && inputs.equals(other.inputs) && outputs.equals(other.outputs) && semantics.equals(other.semantics)
            && available == other.available && unknown.equals(other.unknown) && pins.equals(other.pins);
    }

    @Override
    public int hashCode() {
        int result = capability.hashCode();
        result = 31 * result + operation.hashCode();
        result = 31 * result + provider.hashCode();
        result = 31 * result + providerVersion.hashCode();
        result = 31 * result + inputs.hashCode();
        result = 31 * result + outputs.hashCode();
        result = 31 * result + semantics.hashCode();
        result = 31 * result + Boolean.hashCode(available);
        result = 31 * result + unknown.hashCode();
        return 31 * result + pins.hashCode();
    }

    @Override
    public String toString() {
        return "RuntimeBindingDescriptor[capability=" + capability + ", operation=" + operation + ", provider=" + provider
            + ", providerVersion=" + providerVersion + ", inputs=" + inputs + ", outputs=" + outputs + ", semantics=" + semantics
            + ", available=" + available + ", unknown=" + unknown + ", pins=" + pins + "]";
    }

    public RuntimeBindingKey key() {
        return key;
    }

    public String canonicalWithoutFingerprint() {
        return CanonicalJson.canonicalize(canonicalValueWithoutFingerprint());
    }

    public ContentHash fingerprint() {
        return fingerprint != null ? fingerprint : ContentHash.of(CanonicalJson.sha256("runtime-binding", executionCanonicalValue()));
    }

    public ContentHash executionFingerprint() {
        return fingerprint();
    }

    public boolean proves(RuntimeOperationDescriptor requirement) {
        Objects.requireNonNull(requirement, "Runtime Operation Is Required");
        return fingerprint != null && requirement == definition
            || definitionFingerprint().equals(requirement.executionFingerprint());
    }

    public ContentHash definitionFingerprint() {
        ContentHash retained = definitionFingerprint;
        if (retained == null) {
            retained = definition == null
                ? new RuntimeOperationDescriptor(capability, operation, pins, semantics, unknown).executionFingerprint()
                : definition.executionFingerprint();
            if (fingerprint != null) {
                definitionFingerprint = retained;
            }
        }
        return retained;
    }

    public ContentHash executionFingerprint(Map<String, ?> invalidationInputs) {
        if (invalidationInputs == null || invalidationInputs.isEmpty()) return fingerprint();
        Map<String, Object> normalizedInputs = RuntimeCanonicalSupport.canonicalMap(invalidationInputs, "Execution Invalidation Inputs");
        Map<String, Object> values = new LinkedHashMap<>(executionCanonicalValue());
        values.put("invalidationInputs", normalizedInputs);
        return ContentHash.of(CanonicalJson.sha256("runtime-execution", values));
    }

    Object manifestValue(ContentHash executionFingerprint) {
        if (manifestEntry != null && fingerprint.equals(executionFingerprint)) return manifestEntry;
        Map<String, Object> fields = new LinkedHashMap<>(canonicalValueWithoutFingerprint());
        fields.put("fingerprint", executionFingerprint.canonicalText());
        return fields;
    }

    public String canonical() {
        if (manifestEntry != null) return manifestEntry.content();
        Map<String, Object> values = new LinkedHashMap<>(canonicalValueWithoutFingerprint());
        values.put("fingerprint", executionFingerprint().canonicalText());
        return CanonicalJson.canonicalize(values);
    }

    public static RuntimeBindingDescriptor fromCanonical(String value) {
        return RuntimeCanonicalDecoder.parse(value, RuntimeCanonicalDecoder::binding);
    }

    public static RuntimeBindingDescriptor fromCanonical(Map<String, ?> value) {
        return RuntimeCanonicalDecoder.binding(RuntimeCanonicalDecoder.object(value, "binding"));
    }

    public Map<String, Object> canonicalValueWithoutFingerprint() {
        return RuntimeCanonicalSupport.merge(unknown, Map.of(
            "capability", capability.canonicalValue(),
            "operation", operation.canonicalValue(),
            "provider", provider.canonicalValue(),
            "providerVersion", providerVersion,
            "inputs", inputs.stream().map(TypeExpr::canonicalValue).toList(),
            "outputs", outputs.stream().map(TypeExpr::canonicalValue).toList(),
            "pins", pins.stream().map(RuntimeOperationDescriptor.Pin::canonicalValue).toList(),
            "semantics", semantics.canonicalValue(),
            "available", available));
    }

    public Map<String, Object> executionCanonicalValue() {
        return RuntimeCanonicalSupport.mapExecution(canonicalValueWithoutFingerprint());
    }

    public Map<String, Object> canonicalValue() {
        Map<String, Object> values = new LinkedHashMap<>(canonicalValueWithoutFingerprint());
        values.put("fingerprint", executionFingerprint().canonicalText());
        return Collections.unmodifiableMap(values);
    }

    private static boolean stable(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Byte
            || value instanceof Short || value instanceof Integer || value instanceof Long
            || value instanceof Float || value instanceof Double) return true;
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key) || RuntimeCanonicalSupport.presentationField(key)
                    || !stable(entry.getValue())) return false;
            }
            return true;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) if (!stable(item)) return false;
            return true;
        }
        return false;
    }

    private static boolean exactPinTypes(RuntimeOperationDescriptor descriptor) {
        int input = 0;
        int output = 0;
        for (RuntimeOperationDescriptor.Pin pin : descriptor.pins()) {
            TypeExpr type = pin.direction() == RuntimeOperationDescriptor.Direction.INPUT
                ? descriptor.inputs().get(input++) : descriptor.outputs().get(output++);
            if (pin.type() != type) return false;
        }
        return true;
    }

    private static List<RuntimeOperationDescriptor.Pin> immutablePins(
        List<RuntimeOperationDescriptor.Pin> values,
        List<TypeExpr> inputs,
        List<TypeExpr> outputs
    ) {
        Objects.requireNonNull(values, "Pins Are Required");
        List<RuntimeOperationDescriptor.Pin> result = List.copyOf(values.stream()
            .map(value -> Objects.requireNonNull(value, "Pins Cannot Contain Null"))
            .toList());
        Set<PinId> identities = new HashSet<>();
        for (RuntimeOperationDescriptor.Pin pin : result) {
            if (!identities.add(pin.id())) {
                throw new IllegalArgumentException("Runtime Pin Identities Must Be Unique");
            }
        }
        if (!inputTypes(result).equals(inputs) || !outputTypes(result).equals(outputs)) {
            throw new IllegalArgumentException("Runtime Pin Signature Does Not Match Input And Output Types");
        }
        return result;
    }

    private static List<TypeExpr> inputTypes(List<RuntimeOperationDescriptor.Pin> values) {
        return types(values, RuntimeOperationDescriptor.Direction.INPUT);
    }

    private static List<TypeExpr> outputTypes(List<RuntimeOperationDescriptor.Pin> values) {
        return types(values, RuntimeOperationDescriptor.Direction.OUTPUT);
    }

    private static List<TypeExpr> types(List<RuntimeOperationDescriptor.Pin> values, RuntimeOperationDescriptor.Direction direction) {
        Objects.requireNonNull(values, "Pins Are Required");
        return values.stream().map(value -> {
            RuntimeOperationDescriptor.Pin pin = Objects.requireNonNull(value, "Pins Cannot Contain Null");
            return pin.direction() == direction ? pin.type() : null;
        }).filter(Objects::nonNull).toList();
    }
}
