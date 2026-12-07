package dev.jnav.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class Hashing {
    private final MessageDigest md;

    public Hashing() {
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Hashing add(String s) {
        md.update((s == null ? "<null>" : s).getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        return this;
    }

    public Hashing add(byte[] b) {
        md.update(b);
        md.update((byte) 0);
        return this;
    }

    /** First 32 hex chars of the digest: enough for cache keys. */
    public String hex() {
        return HexFormat.of().formatHex(md.digest()).substring(0, 32);
    }

    public static String of(String... parts) {
        Hashing h = new Hashing();
        for (String p : parts) h.add(p);
        return h.hex();
    }
}
