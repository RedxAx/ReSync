package restudio.resync.hologram;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class HologramGlyphLayout {
    public record Glyph(double advance, double boldOffset, boolean space, boolean newline) {
        public Glyph(double advance, boolean space, boolean newline) {
            this(advance, 0, space, newline);
        }

        public Glyph {
            if (!Double.isFinite(advance) || advance < -8192 || advance > 8192) throw new IllegalArgumentException("Character advance exceeds the layout bounds");
            if (!Double.isFinite(boldOffset) || boldOffset < 0 || boldOffset > 32) throw new IllegalArgumentException("Bold character spacing exceeds the layout bounds");
        }
    }

    public record Position(int index, double x, double y, int row) {}

    public record Layout(List<Position> glyphs, int width, int height, int rows) {
        public Layout { glyphs = List.copyOf(glyphs); }
    }

    private record Placed(int index, Glyph glyph, float x) {}

    private HologramGlyphLayout() {}

    public static Layout layout(List<Glyph> glyphs, int lineWidth, String alignment) {
        glyphs = List.copyOf(Objects.requireNonNull(glyphs));
        if (lineWidth < 1 || lineWidth > 2048) throw new IllegalArgumentException("Text line width must be between 1 and 2048 pixels");
        if (!List.of("left", "center", "right").contains(alignment)) throw new IllegalArgumentException("Text alignment must be left, center or right");
        if (glyphs.size() > 4096) throw new IllegalArgumentException("Character layout exceeds 4096 input tokens");
        if (glyphs.stream().filter(glyph -> !glyph.newline()).count() > 512) throw new IllegalArgumentException("Character motion supports at most 512 visible characters");
        List<List<Placed>> rows = new ArrayList<>();
        List<Placed> row = new ArrayList<>();
        float cursor = 0;
        int space = -1;
        for (int index = 0; index < glyphs.size(); index++) {
            Glyph glyph = glyphs.get(index);
            if (glyph.newline()) {
                rows.add(List.copyOf(row));
                row.clear(); cursor = 0; space = -1;
                continue;
            }
            float advance = advance(glyph);
            if (!row.isEmpty() && cursor + advance > lineWidth) {
                int end = space < 0 ? row.size() : space;
                rows.add(List.copyOf(row.subList(0, end)));
                row = space < 0 ? new ArrayList<>() : new ArrayList<>(row.subList(space + 1, row.size()));
                float origin = row.isEmpty() ? 0 : row.getFirst().x();
                for (int moved = 0; moved < row.size(); moved++) {
                    Placed value = row.get(moved);
                    row.set(moved, new Placed(value.index(), value.glyph(), value.x() - origin));
                }
                cursor = width(row); space = -1;
                for (int moved = 0; moved < row.size(); moved++) if (row.get(moved).glyph().space()) space = moved;
            }
            row.add(new Placed(index, glyph, cursor));
            if (glyph.space()) space = row.size() - 1;
            cursor += advance;
        }
        rows.add(List.copyOf(row));
        int width = (int) Math.ceil(rows.stream().mapToDouble(HologramGlyphLayout::width).max().orElse(0));
        List<Position> positions = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            List<Placed> values = rows.get(index);
            float offset = switch (alignment) {
                case "left" -> 0;
                case "right" -> width - (float) Math.ceil(width(values));
                default -> (width - (float) Math.ceil(width(values))) / 2;
            };
            for (Placed value : values) {
                double x = (value.x() + offset + Math.ceil(advance(value.glyph())) / 2 - width / 2.0) * 0.025;
                positions.add(new Position(value.index(), x, (rows.size() - 1 - index) * 0.25, index));
            }
        }
        return new Layout(positions, width, rows.size() * 10 - 1, rows.size());
    }

    private static float width(List<Placed> row) {
        if (row.isEmpty()) return 0;
        Placed last = row.getLast();
        return last.x() + (float) last.glyph().advance() + (float) last.glyph().boldOffset();
    }

    private static float advance(Glyph glyph) { return (float) glyph.advance() + (float) glyph.boldOffset(); }
}
