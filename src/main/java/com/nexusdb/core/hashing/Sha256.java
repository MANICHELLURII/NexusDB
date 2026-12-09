package com.nexusdb.core.hashing;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class Sha256 {
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");

    private Sha256() {}

    public static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Java requires SHA-256 support", e);
        }
    }

    public static String finish(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }

    public static String hash(byte[] data) {
        return HexFormat.of().formatHex(digest().digest(data));
    }

    public static String hash(InputStream input) throws IOException {
        MessageDigest digest = digest();
        byte[] buffer = new byte[8192];
        for (int read; (read = input.read(buffer)) != -1;) {
            digest.update(buffer, 0, read);
        }
        return finish(digest);
    }

    public static String requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Expected a lowercase, 64-character SHA-256 identifier");
        }
        return id;
    }
}
