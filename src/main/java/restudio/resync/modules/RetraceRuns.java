package restudio.resync.modules;

import restudio.rescreen.rebit.ReBit;
import restudio.resync.modules.RetraceBlocks.Dependency;
import restudio.resync.modules.RetraceBlocks.Digest;
import restudio.resync.modules.RetraceStore.Content;
import restudio.resync.modules.RetraceStore.Edit;

import static restudio.resync.modules.RetraceBlocks.MAX_RAW;
import static restudio.resync.modules.RetraceBlocks.MAX_ROWS;
import static restudio.resync.modules.RetraceBlocks.require;

final class RetraceRuns {
    static final int MODE = MAX_ROWS + 2;
    private static final int MIN = 32;
    private static final int LIMIT = 512;
    private static final ThreadLocal<int[]> SPANS = ThreadLocal.withInitial(() -> new int[3 * LIMIT]);

    static boolean write(ReBit.Writer out, Dependency source, Content base, Edit edit) {
        byte[] value = edit.data();
        int shift = base.length() - value.length;
        int[] spans = SPANS.get();
        int count = 0, copied = 0;
        for (int i = 0; i <= value.length - MIN && count < spans.length;) {
            int from = i;
            int length = base.common(from, value, i);
            if (length < MIN && shift != 0) {
                from = i + shift;
                length = base.common(from, value, i);
            }
            if (length < MIN) {
                i += MIN;
                continue;
            }
            spans[count++] = i;
            spans[count++] = from;
            spans[count++] = length;
            copied += length;
            i += length;
        }
        if (copied < 8192 || copied < value.length / 3) return false;
        out.number(MODE);
        out.number(source.sequence());
        source.digest().write(out);
        edit.digest().write(out);
        out.number(value.length);
        out.number(count / 3);
        int start = 0;
        for (int j = 0; j < count; j += 3) {
            int end = spans[j];
            out.number(end - start);
            out.bytes(value, start, end - start);
            out.number(spans[j + 1]);
            out.number(spans[j + 2]);
            start = end + spans[j + 2];
        }
        out.bytes(value, start, value.length - start);
        return true;
    }

    static Content read(ReBit.Reader in, Content base, int size, Digest verified) {
        int count = in.size(LIMIT);
        require(count > 0 && size >= 8192);
        byte[] result = base == null ? null : new byte[size];
        int offset = 0;
        for (int i = 0; i < count; i++) {
            int skip = in.size(size - offset);
            literal(in, result, offset, skip);
            offset += skip;
            int source = in.size(MAX_RAW);
            int length = in.size(size - offset);
            require(length >= MIN);
            if (base != null) {
                require(source <= base.length() - length);
                base.copyInto(source, result, offset, length);
            }
            offset += length;
        }
        literal(in, result, offset, size - offset);
        return result == null ? null : Content.decoded(result, verified);
    }

    private static void literal(ReBit.Reader in, byte[] result, int offset, int length) {
        if (result == null) in.skip(length);
        else in.bytes(result, offset, length);
    }
}
