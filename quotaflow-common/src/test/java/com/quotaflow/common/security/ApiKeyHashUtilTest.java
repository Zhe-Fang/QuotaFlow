package com.quotaflow.common.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiKeyHashUtilTest {

    @Test
    void generatesPrefixedKeysAndDeterministicSha256() {
        String key1 = ApiKeyHashUtil.generateRawApiKey();
        String key2 = ApiKeyHashUtil.generateRawApiKey();

        assertTrue(key1.startsWith("qf_live_"));
        assertNotEquals(key1, key2);
        assertEquals(64, ApiKeyHashUtil.sha256Hex(key1).length());
        assertEquals(ApiKeyHashUtil.sha256Hex(key1), ApiKeyHashUtil.sha256Hex(key1));
        assertTrue(ApiKeyHashUtil.extractDisplayPrefix(key1).contains("..."));
    }
}
