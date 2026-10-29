package restudio.resync.flow.graph;

import restudio.resync.flow.diagnostic.Diagnostic;

import java.util.List;
import java.util.stream.Collectors;

public final class GraphCompilationException extends IllegalArgumentException {
    private final ValidationResult validation;

    public GraphCompilationException(ValidationResult validation) {
        super(message(validation));
        this.validation = validation != null ? validation : ValidationResult.of(List.of());
    }

    public ValidationResult validation() {
        return validation;
    }

    private static String message(ValidationResult validation) {
        if (validation == null) return "Graph compilation failed with no diagnostic";
        String details = validation.diagnostics().stream().limit(8).map(GraphCompilationException::detail)
            .collect(Collectors.joining(" | "));
        return "Graph compilation failed with " + validation.diagnostics().size() + " diagnostic(s): " + details;
    }

    private static String detail(Diagnostic diagnostic) {
        String text = diagnostic.code() + " " + diagnostic.message() + " " + diagnostic.evidence();
        return text.length() <= 1024 ? text : text.substring(0, 1024);
    }
}
