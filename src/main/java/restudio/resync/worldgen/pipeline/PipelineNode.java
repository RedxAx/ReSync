package restudio.resync.worldgen.pipeline;

import java.util.Map;

@FunctionalInterface
public interface PipelineNode {
    Object evaluate(EvalContext context, Map<String, PipelineNode> upstreams);

    interface Outputs {
        Object output(String pin);
    }

    record Projection(PipelineNode source, String pin) implements PipelineNode {
        @Override
        public Object evaluate(EvalContext context, Map<String, PipelineNode> upstreams) {
            Object value = source.evaluate(context, upstreams);
            return value instanceof Outputs outputs ? outputs.output(pin) : value;
        }
    }
}
