package restudio.resync.worldgen.data;

import org.bukkit.Material;

import restudio.resync.worldgen.runtime.PlacementRules;

import java.util.ArrayList;
import java.util.List;

public class WorldGenSpawnRule {
    private transient PlacementRules placementRules = PlacementRules.DEFAULT;

    private String entityType = "minecraft:zombie";
    private int weight = 10;
    private int minGroup = 1;
    private int maxGroup = 4;
    private String category = "monster";
    private List<String> biomeFilters = new ArrayList<>();
    private int minY = -64;
    private int maxY = 320;
    private String blockBelow = "";
    private transient String resolvedBlockBelow;
    private transient Material blockBelowMaterial;
    private int minLight;
    private int maxLight = 15;
    private String time = "any";
    private String weather = "any";

    public WorldGenSpawnRule() {
    }

    public WorldGenSpawnRule(WorldGenSpawnRule source) {
        entityType = source.entityType;
        weight = source.weight;
        minGroup = source.minGroup;
        maxGroup = source.maxGroup;
        category = source.category;
        biomeFilters = source.biomeFilters == null ? new ArrayList<>() : new ArrayList<>(source.biomeFilters);
        minY = source.minY;
        maxY = source.maxY;
        blockBelow = source.blockBelow;
        minLight = source.minLight;
        maxLight = source.maxLight;
        time = source.time;
        weather = source.weather;
        placementRules = source.getPlacementRules();
    }

    public PlacementRules getPlacementRules() { return placementRules == null ? PlacementRules.DEFAULT : placementRules; }
    public void setPlacementRules(PlacementRules placementRules) { this.placementRules = placementRules == null ? PlacementRules.DEFAULT : placementRules; }
    public String getEntityType() { return entityType; }
    public void setEntityType(String entityType) { this.entityType = entityType; }
    public int getWeight() { return weight; }
    public void setWeight(int weight) { this.weight = weight; }
    public int getMinGroup() { return minGroup; }
    public void setMinGroup(int minGroup) { this.minGroup = minGroup; }
    public int getMaxGroup() { return maxGroup; }
    public void setMaxGroup(int maxGroup) { this.maxGroup = maxGroup; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public List<String> getBiomeFilters() { return biomeFilters; }
    public void setBiomeFilters(List<String> biomeFilters) { this.biomeFilters = biomeFilters != null ? biomeFilters : new ArrayList<>(); }
    public int getMinY() { return minY; }
    public void setMinY(int minY) { this.minY = minY; }
    public int getMaxY() { return maxY; }
    public void setMaxY(int maxY) { this.maxY = maxY; }
    public String getBlockBelow() { return blockBelow; }
    public void setBlockBelow(String blockBelow) { this.blockBelow = blockBelow; }
    public Material getBlockBelowMaterial() {
        if (blockBelow != null && !blockBelow.equals(resolvedBlockBelow)) {
            blockBelowMaterial = Material.matchMaterial(blockBelow);
            resolvedBlockBelow = blockBelow;
        }
        return blockBelowMaterial;
    }
    public int getMinLight() { return minLight; }
    public void setMinLight(int minLight) { this.minLight = minLight; }
    public int getMaxLight() { return maxLight; }
    public void setMaxLight(int maxLight) { this.maxLight = maxLight; }
    public String getTime() { return time; }
    public void setTime(String time) { this.time = time; }
    public String getWeather() { return weather; }
    public void setWeather(String weather) { this.weather = weather; }
}
