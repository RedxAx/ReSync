package restudio.resync.worldgen.pipeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class WorldGenCompileDiagnostics {
    private static final int MAX_DIAGNOSTICS = 100;
    private boolean success;
    private boolean structurallyValid;
    private boolean evaluationSupported;
    private final boolean worldGenerationVerified = false;
    private String supportScope = "";
    private long elapsedMillis;
    private int omittedDiagnostics;
    private List<WorldGenDiagnostic> diagnostics = new ArrayList<>();

    public boolean isSuccess() { return success; }
    public void setSuccess(boolean success) { this.success = success; }
    public boolean isStructurallyValid() { return structurallyValid; }
    public void setStructurallyValid(boolean structurallyValid) { this.structurallyValid = structurallyValid; }
    public boolean isEvaluationSupported() { return evaluationSupported; }
    public void setEvaluationSupported(boolean evaluationSupported) { this.evaluationSupported = evaluationSupported; }
    public boolean isWorldGenerationVerified() { return worldGenerationVerified; }
    public String getSupportScope() { return supportScope; }
    public void setSupportScope(String supportScope) { this.supportScope = bounded(supportScope, 256); }
    public long getElapsedMillis() { return elapsedMillis; }
    public void setElapsedMillis(long elapsedMillis) { this.elapsedMillis = elapsedMillis; }
    public List<WorldGenDiagnostic> getDiagnostics() { return diagnostics; }
    public void setDiagnostics(List<WorldGenDiagnostic> diagnostics) {
        List<WorldGenDiagnostic> source = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        this.diagnostics = new ArrayList<>();
        omittedDiagnostics = 0;
        for (WorldGenDiagnostic diagnostic : source) add(diagnostic.stage(), diagnostic.severity(), diagnostic.message());
    }

    public void add(String stage, String severity, String message) {
        if (diagnostics.size() >= MAX_DIAGNOSTICS) {
            omittedDiagnostics++;
            return;
        }
        diagnostics.add(new WorldGenDiagnostic(bounded(stage, 128), bounded(severity, 32), bounded(message, 2048)));
    }

    public Map<String, Object> toMap() {
        List<Map<String, Object>> entries = diagnostics.stream().limit(MAX_DIAGNOSTICS).map(entry -> Map.<String, Object>of(
            "stage", bounded(entry.stage(), 128), "severity", bounded(entry.severity(), 32), "message", bounded(entry.message(), 2048))).toList();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("valid", success);
        value.put("structurallyValid", structurallyValid);
        value.put("evaluationSupported", evaluationSupported);
        value.put("worldGenerationVerified", worldGenerationVerified);
        value.put("supportScope", supportScope);
        value.put("elapsedMillis", elapsedMillis);
        value.put("diagnostics", entries);
        value.put("omittedDiagnostics", omittedDiagnostics + Math.max(0, diagnostics.size() - MAX_DIAGNOSTICS));
        return Map.copyOf(value);
    }

    private static String bounded(String value, int maximum) {
        if (value == null) return "";
        return value.length() <= maximum ? value : value.substring(0, maximum - 3) + "...";
    }

    public record WorldGenDiagnostic(String stage, String severity, String message) {
    }
}
