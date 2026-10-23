package restudio.resync.server;

import restudio.resync.contract.canonical.CanonicalDigests;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class JvmCanonicalDigests {
    private static final ThreadLocal<MessageDigest> SHA256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    });
    private static final CanonicalDigests.Sha256 ENGINE = parts -> {
        MessageDigest digest = SHA256.get();
        digest.reset();
        for (byte[] part : parts) digest.update(part);
        return digest.digest();
    };

    private JvmCanonicalDigests() {
    }

    public static void install() {
        CanonicalDigests.installSha256(ENGINE);
    }
}
