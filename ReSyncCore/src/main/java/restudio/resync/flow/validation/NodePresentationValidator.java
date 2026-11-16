package restudio.resync.flow.validation;

import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.flow.catalog.CatalogNodeDescriptor.PinPresentation;
import restudio.resync.flow.catalog.CatalogSourceIngestor;
import restudio.resync.flow.identity.OwnerId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class NodePresentationValidator {
    private NodePresentationValidator() {
    }

    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[0]).toAbsolutePath().normalize();
        List<String> errors = new ArrayList<>();
        int nodes = 0;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile)
                .filter(value -> value.getFileName().toString().endsWith(".json"))
                .filter(value -> !value.getFileName().toString().startsWith("_")).sorted().toList()) {
                try {
                    Object source = CanonicalCodec.decodePermissive(Files.readAllBytes(path)).toJava();
                    List<?> definitions = source instanceof List<?> list ? list : List.of(source);
                    for (Object definition : definitions) {
                        validate(definition, errors);
                        nodes++;
                    }
                } catch (IllegalArgumentException failure) {
                    errors.add(path.getFileName() + ": " + failure.getMessage());
                }
            }
        }
        if (nodes == 0) {
            errors.add("Node catalog is empty");
        }
        System.out.println("nodePresentations=" + nodes + " errors=" + errors.size());
        if (!errors.isEmpty()) {
            errors.stream().limit(100).forEach(error -> System.err.println("[node-presentation-validation] " + error));
            throw new IllegalStateException("Node presentation validation failed with " + errors.size() + " error(s)");
        }
    }

    public static void validate(Object definition, List<String> errors) {
        if (!(definition instanceof Map<?, ?> node)) {
            errors.add("Node definition must be an object");
            return;
        }
        for (String direction : List.of("inputs", "outputs")) {
            if (!node.containsKey(direction)) {
                continue;
            }
            if (!(node.get(direction) instanceof List<?> pins)) {
                errors.add(node.get("id") + ": " + direction + " must be an array");
                continue;
            }
            for (Object value : pins) {
                String address = node.get("id") + "." + direction;
                try {
                    if (!(value instanceof Map<?, ?> pin)) {
                        throw new IllegalArgumentException("Pin must be an object");
                    }
                    address += "." + pin.get("id");
                    Object widget = pin.get("widget");
                    if (widget != null && !(widget instanceof String)) {
                        throw new IllegalArgumentException("Pin widget must be a string");
                    }
                    new PinPresentation((String) widget, List.of(), object(pin, "constraints"), object(pin, "visibleWhen")).validateGeneric();
                    if (pin.containsKey("defaultValue")) {
                        Object owner = node.get("owner");
                        CatalogSourceIngestor.validateDefaultValue(pin, OwnerId.of(owner == null ? "builtin" : owner.toString()));
                    }
                    if (pin.containsKey("options")) {
                        Object owner = node.get("owner");
                        CatalogSourceIngestor.validateStaticOptions(pin, OwnerId.of(owner == null ? "builtin" : owner.toString()));
                        if (!(pin.get("options") instanceof List<?> options)) {
                            throw new IllegalArgumentException("Pin options must be an array");
                        }
                        if (options.stream().anyMatch(option -> option instanceof String text && text.isBlank())) {
                            throw new IllegalArgumentException("Pin options cannot contain blank strings");
                        }
                    }
                } catch (IllegalArgumentException failure) {
                    errors.add(address + ": " + failure.getMessage());
                }
            }
        }
    }

    private static Map<String, Object> object(Map<?, ?> pin, String name) {
        if (!pin.containsKey(name)) {
            return Map.of();
        }
        if (!(pin.get(name) instanceof Map<?, ?> values)) {
            throw new IllegalArgumentException("Pin " + name + " must be an object");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("Pin " + name + " keys must be strings");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }
}
