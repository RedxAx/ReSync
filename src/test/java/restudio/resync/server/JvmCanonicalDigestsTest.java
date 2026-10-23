package restudio.resync.server;

import org.junit.jupiter.api.Test;
import restudio.resync.contract.canonical.CanonicalDigests;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class JvmCanonicalDigestsTest {
    @Test
    void acceleratedHashesPreserveCanonicalBytesAndMultipartBoundaries() throws Exception {
        List<byte[]> inputs = List.of(new byte[0], "abc".getBytes(StandardCharsets.UTF_8), new byte[1024]);
        List<byte[]> portable = inputs.stream().map(CanonicalDigests::sha256).toList();
        JvmCanonicalDigests.install();
        JvmCanonicalDigests.install();
        for (int index = 0; index < inputs.size(); index++) {
            byte[] actual = CanonicalDigests.sha256(inputs.get(index));
            assertArrayEquals(portable.get(index), actual);
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(inputs.get(index)), actual);
        }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            CanonicalDigests.hex(CanonicalDigests.sha256(new byte[]{97}, new byte[0], new byte[]{98, 99})));
    }
}
