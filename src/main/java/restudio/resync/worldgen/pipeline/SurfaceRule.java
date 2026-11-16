package restudio.resync.worldgen.pipeline;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import restudio.resync.worldgen.runtime.BlockState;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

public sealed interface SurfaceRule {
    SurfaceRule NONE = new Sequence(List.of());

    BlockData resolve(SurfaceContext context);

    static SurfaceRule block(Object value) {
        if (value == null) return NONE;
        if (value instanceof SurfaceRule rule) return rule;
        if (value instanceof BlockData data) return new Block(data);
        if (value instanceof Material material) return new Block(material.createBlockData());
        String id = value instanceof BlockState state ? state.id() : value instanceof String text ? text : null;
        if (id == null || id.isBlank()) {
            throw new CompilationException("Surface Block Must Be A Block State Or Surface Rule");
        }
        try {
            return new Block(Bukkit.createBlockData(id.strip().toLowerCase(Locale.ROOT)));
        } catch (IllegalArgumentException exception) {
            throw new CompilationException("Invalid Surface Block State: " + id);
        }
    }

    static SurfaceRule layers(SurfaceRule top, SurfaceRule filler, int depth) {
        return new Layers(top, filler, Math.max(0, depth));
    }

    static SurfaceRule layer(SurfaceRule block, int depth) {
        return new Layer(block, Math.max(0, depth));
    }

    static SurfaceRule conditional(boolean condition, SurfaceRule rule, SurfaceRule fallback) {
        return new Conditional(condition, rule, fallback);
    }

    static SurfaceRule sequence(List<SurfaceRule> rules) {
        return new Sequence(rules);
    }

    final class Block implements SurfaceRule {
        private final BlockData data;

        private Block(BlockData data) {
            this.data = data.clone();
        }

        @Override
        public BlockData resolve(SurfaceContext context) {
            return data.clone();
        }
    }

    record Layers(SurfaceRule top, SurfaceRule filler, int depth) implements SurfaceRule {
        public Layers {
            Objects.requireNonNull(top);
            Objects.requireNonNull(filler);
            depth = Math.max(0, depth);
        }

        @Override
        public BlockData resolve(SurfaceContext context) {
            if (context.depth() < 0f) return null;
            if (context.depth() < 1f) return top.resolve(context);
            return context.depth() <= depth ? filler.resolve(context) : null;
        }
    }

    record Layer(SurfaceRule block, int depth) implements SurfaceRule {
        public Layer {
            Objects.requireNonNull(block);
            depth = Math.max(0, depth);
        }

        @Override
        public BlockData resolve(SurfaceContext context) {
            return context.depth() >= 0f && context.depth() < depth ? block.resolve(context) : null;
        }
    }

    record Conditional(boolean condition, SurfaceRule rule, SurfaceRule fallback) implements SurfaceRule {
        public Conditional {
            Objects.requireNonNull(rule);
            Objects.requireNonNull(fallback);
        }

        @Override
        public BlockData resolve(SurfaceContext context) {
            return (condition ? rule : fallback).resolve(context);
        }
    }

    record Sequence(List<SurfaceRule> rules) implements SurfaceRule {
        public Sequence {
            rules = List.copyOf(rules);
        }

        @Override
        public BlockData resolve(SurfaceContext context) {
            for (SurfaceRule rule : rules) {
                BlockData block = rule.resolve(context);
                if (block != null) return block;
            }
            return null;
        }
    }
}
