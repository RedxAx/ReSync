package restudio.resync.worldgen.data;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class WorldGenProject {
    public static final int CURRENT_VERSION = 3;
    private String id;
    private int version;
    private WorldGenGraph terrainGraph;
    private WorldGenGraph biomeGraph;
    private WorldGenGraph surfaceGraph;
    private WorldGenGraph caveGraph;
    private WorldGenGraph featureGraph;
    private WorldGenGraph structureGraph;
    private WorldGenGraph spawnGraph;
    private Map<String, WorldGenGraph> fields;
    private WorldGenProjectSettings settings;
    private List<WorldGenBiomeProfile> biomeProfiles;
    private transient JsonObject opaquePayload;

    public WorldGenProject() {
        this.id = UUID.randomUUID().toString();
        this.version = CURRENT_VERSION;
        this.terrainGraph = new WorldGenGraph();
        this.biomeGraph = new WorldGenGraph();
        this.surfaceGraph = new WorldGenGraph();
        this.caveGraph = new WorldGenGraph();
        this.featureGraph = new WorldGenGraph();
        this.structureGraph = new WorldGenGraph();
        this.spawnGraph = new WorldGenGraph();
        this.fields = new LinkedHashMap<>();
        this.settings = new WorldGenProjectSettings();
        this.biomeProfiles = new ArrayList<>();
    }

    public void rebuildIndices() {
        if (terrainGraph != null) terrainGraph.rebuildIndices();
        if (biomeGraph != null) biomeGraph.rebuildIndices();
        if (surfaceGraph != null) surfaceGraph.rebuildIndices();
        if (caveGraph != null) caveGraph.rebuildIndices();
        if (featureGraph != null) featureGraph.rebuildIndices();
        if (structureGraph != null) structureGraph.rebuildIndices();
        if (spawnGraph != null) spawnGraph.rebuildIndices();
        if (fields != null) fields.values().forEach(graph -> { if (graph != null) graph.rebuildIndices(); });
    }

    public WorldGenGraph graph(WorldGenStage stage) {
        return switch (stage) {
            case TERRAIN -> terrainGraph;
            case BIOME -> biomeGraph;
            case SURFACE -> surfaceGraph;
            case CAVE -> caveGraph;
            case FEATURE -> featureGraph;
            case STRUCTURE -> structureGraph;
            case SPAWN -> spawnGraph;
        };
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public int getVersion() { return version; }
    public void setVersion(int version) { this.version = version; }
    public WorldGenGraph getTerrainGraph() { return terrainGraph; }
    public void setTerrainGraph(WorldGenGraph terrainGraph) { this.terrainGraph = terrainGraph; }
    public WorldGenGraph getBiomeGraph() { return biomeGraph; }
    public void setBiomeGraph(WorldGenGraph biomeGraph) { this.biomeGraph = biomeGraph; }
    public WorldGenGraph getSurfaceGraph() { return surfaceGraph; }
    public void setSurfaceGraph(WorldGenGraph surfaceGraph) { this.surfaceGraph = surfaceGraph; }
    public WorldGenGraph getCaveGraph() { return caveGraph; }
    public void setCaveGraph(WorldGenGraph caveGraph) { this.caveGraph = caveGraph; }
    public WorldGenGraph getFeatureGraph() { return featureGraph; }
    public void setFeatureGraph(WorldGenGraph featureGraph) { this.featureGraph = featureGraph; }
    public WorldGenGraph getStructureGraph() { return structureGraph; }
    public void setStructureGraph(WorldGenGraph structureGraph) { this.structureGraph = structureGraph; }
    public WorldGenGraph getSpawnGraph() { return spawnGraph; }
    public void setSpawnGraph(WorldGenGraph spawnGraph) { this.spawnGraph = spawnGraph; }
    public Map<String, WorldGenGraph> getFields() { return fields; }
    public void setFields(Map<String, WorldGenGraph> fields) { this.fields = fields != null ? fields : new LinkedHashMap<>(); }
    public WorldGenProjectSettings getSettings() { return settings; }
    public void setSettings(WorldGenProjectSettings settings) { this.settings = settings; }
    public List<WorldGenBiomeProfile> getBiomeProfiles() { return biomeProfiles; }
    public void setBiomeProfiles(List<WorldGenBiomeProfile> biomeProfiles) { this.biomeProfiles = biomeProfiles != null ? biomeProfiles : new ArrayList<>(); }

    JsonObject opaquePayload() {
        return opaquePayload == null ? null : opaquePayload.deepCopy();
    }

    void setOpaquePayload(JsonObject opaquePayload) {
        this.opaquePayload = opaquePayload == null ? null : opaquePayload.deepCopy();
    }

    public void setGraph(WorldGenStage stage, WorldGenGraph graph) {
        switch (stage) {
            case TERRAIN -> terrainGraph = graph != null ? graph : new WorldGenGraph();
            case BIOME -> biomeGraph = graph != null ? graph : new WorldGenGraph();
            case SURFACE -> surfaceGraph = graph != null ? graph : new WorldGenGraph();
            case CAVE -> caveGraph = graph != null ? graph : new WorldGenGraph();
            case FEATURE -> featureGraph = graph != null ? graph : new WorldGenGraph();
            case STRUCTURE -> structureGraph = graph != null ? graph : new WorldGenGraph();
            case SPAWN -> spawnGraph = graph != null ? graph : new WorldGenGraph();
        }
    }
}
