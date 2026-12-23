package io.github.mislam09.settlement;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class Sha256 {

    private Sha256() {
    }

    public static String hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Half the digest, 32 characters. Enough to tell texts apart, and short enough for any index. */
    public static String shortHex(String text) {
        return hex(text.getBytes(StandardCharsets.UTF_8)).substring(0, 32);
    }
}
