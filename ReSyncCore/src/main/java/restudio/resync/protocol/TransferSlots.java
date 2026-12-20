package restudio.resync.protocol;

import java.util.ArrayList;
import java.util.List;

public record TransferSlots(int fromBefore, int toBefore, int fromAfter, int toAfter, Container source, Container destination) {
    public record Stack(int slot, String id, int count) {}

    public record Container(String type, int size, List<Stack> unchanged) {
        public Container {
            unchanged = List.copyOf(unchanged);
        }

        private void append(StringBuilder out) {
            out.append(type).append(',').append(size);
            for (Stack stack : unchanged) out.append(';').append(stack.slot).append(',').append(stack.id).append(',').append(stack.count);
        }

        private static Container read(String text) {
            if (text.isEmpty()) return null;
            String[] parts = text.split(";", -1);
            String[] header = parts[0].split(",", -1);
            if (header.length != 2 || !header[0].startsWith("minecraft:")) return null;
            int size = Integer.parseInt(header[1]);
            if (size < 1 || size > 256 || parts.length > size) return null;
            var stacks = new ArrayList<Stack>(parts.length - 1);
            int last = -1;
            for (int i = 1; i < parts.length; i++) {
                String[] fields = parts[i].split(",", -1);
                if (fields.length != 3 || !fields[1].startsWith("minecraft:")) return null;
                int slot = Integer.parseInt(fields[0]), count = Integer.parseInt(fields[2]);
                if (slot <= last || slot >= size || count <= 0) return null;
                stacks.add(new Stack(slot, fields[1], count));
                last = slot;
            }
            return new Container(header[0], size, stacks);
        }
    }

    public static String counts(int from, int to) {
        return "slots:" + from + "," + to;
    }

    public static String quantities(String before) {
        int split = before.indexOf('|');
        return split < 0 ? before : before.substring(0, split);
    }

    public static String before(int from, int to, Container source, Container destination) {
        String counts = counts(from, to);
        if (source == null && destination == null) return counts;
        var out = new StringBuilder(counts).append('|');
        if (source != null) source.append(out);
        out.append('|');
        if (destination != null) destination.append(out);
        return out.length() <= 6144 ? out.toString() : counts;
    }

    public static TransferSlots read(String before, String after) {
        if (!before.startsWith("slots:") || !after.startsWith("slots:")) return null;
        String[] parts = before.substring(6).split("\\|", -1);
        String[] a = parts[0].split(",", -1), b = after.substring(6).split(",", -1);
        if (a.length != 2 || b.length != 2) return null;
        try {
            return new TransferSlots(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(b[0]), Integer.parseInt(b[1]),
                parts.length == 3 ? Container.read(parts[1]) : null, parts.length == 3 ? Container.read(parts[2]) : null);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
