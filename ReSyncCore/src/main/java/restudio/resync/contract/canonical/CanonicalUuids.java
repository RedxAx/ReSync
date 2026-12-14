package restudio.resync.contract.canonical;

import java.util.UUID;

public final class CanonicalUuids {
    private CanonicalUuids() {
    }

    public static int version(UUID value) {
        return Character.digit(value.toString().charAt(14), 16);
    }

    public static int variant(UUID value) {
        int nibble = Character.digit(value.toString().charAt(19), 16);
        if ((nibble & 0x8) == 0) {
            return 0;
        }
        if ((nibble & 0xC) == 0x8) {
            return 2;
        }
        if ((nibble & 0xE) == 0xC) {
            return 6;
        }
        return 7;
    }

    public record Bits(long most, long least) {
        public long xor() { return most ^ least; }
    }

    public static Bits bits(UUID value) {
        String text = canonical(value);
        return new Bits(most(text), least(text));
    }

    public static long mostSignificantBits(UUID value) {
        return most(canonical(value));
    }

    public static long leastSignificantBits(UUID value) {
        return least(canonical(value));
    }

    private static String canonical(UUID value) {
        String text = value.toString();
        if (text.length() != 36 || text.charAt(8) != '-' || text.charAt(13) != '-' || text.charAt(18) != '-' || text.charAt(23) != '-') {
            throw new IllegalArgumentException("Invalid UUID");
        }
        return text;
    }

    private static long most(String text) {
        return (long) hex(text, 0, 8) << 32 | (long) hex(text, 9, 13) << 16 | hex(text, 14, 18);
    }

    private static long least(String text) {
        return (long) hex(text, 19, 23) << 48 | (long) hex(text, 24, 28) << 32 | (hex(text, 28, 36) & 0xffffffffL);
    }

    private static int hex(String text, int start, int end) {
        int bits = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            int digit = c - '0';
            if (digit < 0 || digit > 9) {
                digit = (c | 32) - 'a' + 10;
                if (digit < 10 || digit > 15) throw new IllegalArgumentException("Invalid UUID");
            }
            bits = bits << 4 | digit;
        }
        return bits;
    }

    public static UUID fromBits(long most, long least) {
        char[] text = new char[36];
        text[8] = text[13] = text[18] = text[23] = '-';
        hex(text, 0, 8, (int) (most >>> 32));
        hex(text, 9, 13, (int) (most >>> 16));
        hex(text, 14, 18, (int) most);
        hex(text, 19, 23, (int) (least >>> 48));
        hex(text, 24, 28, (int) (least >>> 32));
        hex(text, 28, 36, (int) least);
        return UUID.fromString(new String(text));
    }

    private static void hex(char[] text, int start, int end, int bits) {
        for (int i = end - 1; i >= start; i--) {
            text[i] = "0123456789abcdef".charAt(bits & 15);
            bits >>>= 4;
        }
    }

    public static UUID nameUuidFromBytes(byte[] name) {
        byte[] digest = CanonicalDigests.md5(name);
        digest[6] = (byte) ((digest[6] & 0x0f) | 0x30);
        digest[8] = (byte) ((digest[8] & 0x3f) | 0x80);
        return fromBits(readLong(digest, 0), readLong(digest, 8));
    }

    private static long readLong(byte[] bytes, int offset) {
        return ((long) (bytes[offset] & 0xff) << 56)
            | ((long) (bytes[offset + 1] & 0xff) << 48)
            | ((long) (bytes[offset + 2] & 0xff) << 40)
            | ((long) (bytes[offset + 3] & 0xff) << 32)
            | ((long) (bytes[offset + 4] & 0xff) << 24)
            | ((long) (bytes[offset + 5] & 0xff) << 16)
            | ((long) (bytes[offset + 6] & 0xff) << 8)
            | (bytes[offset + 7] & 0xff);
    }
}
