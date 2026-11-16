package restudio.resync.worldgen.pipeline;

public record FieldCell(float centerX, float centerZ, float distance, String cellId, float random, boolean chance) implements PipelineNode.Outputs {
    @Override
    public Object output(String pin) {
        return switch (pin) {
            case "center_x" -> centerX;
            case "center_z" -> centerZ;
            case "distance", "value" -> distance;
            case "cell_id" -> cellId;
            case "random" -> random;
            case "chance", "output_chance" -> chance;
            default -> throw new IllegalArgumentException("Unknown Cell Output: " + pin);
        };
    }
}
