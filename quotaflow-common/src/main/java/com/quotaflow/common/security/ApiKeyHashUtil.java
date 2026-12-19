package com.quotaflow.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Generates QuotaFlow API keys (qf_live_...) and computes SHA-256 digests so raw keys are never persisted.
 */
public final class ApiKeyHashUtil {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String KEY_PREFIX = "qf_live_";

    private ApiKeyHashUtil() {
    }

    public static String generateRawApiKey() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return KEY_PREFIX + HexFormat.of().formatHex(bytes);
    }

    public static String extractDisplayPrefix(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.length() <= 14) {
            return rawApiKey == null ? "" : rawApiKey;
        }
        return rawApiKey.substring(0, 14) + "..." + rawApiKey.substring(rawApiKey.length() - 4);
    }

    public static String sha256Hex(String rawApiKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(rawApiKey.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
