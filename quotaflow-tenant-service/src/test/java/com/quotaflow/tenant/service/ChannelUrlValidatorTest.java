package com.quotaflow.tenant.service;

import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChannelUrlValidatorTest {

    private final ChannelUrlValidator validator = new ChannelUrlValidator();

    @Test
    void blocksLoopbackMetadataAndPrivateAddresses() {
        for (String blocked : new String[]{
                "http://127.0.0.1:8081/v1",
                "http://[::1]:8848/nacos",
                "http://localhost:8080/v1",
                "http://sub.localhost/v1",
                "http://[fc00::1]/v1",
                "http://[fd12:3456::1]/v1",
                "http://169.254.169.254/latest/meta-data",
                "http://10.0.0.5:8080/v1",
                "http://tenant-service:8081/internal",
                "ftp://example.com/v1"
        }) {
            QuotaFlowException ex = assertThrows(QuotaFlowException.class,
                    () -> validator.validateBaseUrl(blocked),
                    "Expected SSRF block for: " + blocked);
            assertEquals(ErrorCode.BAD_REQUEST, ex.errorCode());
        }
    }

    @Test
    void allowsMockAndPublicHttpsUrls() {
        assertEquals("mock://primary", validator.validateBaseUrl("  mock://primary  "));
        assertEquals("https://api.deepseek.com/v1", validator.validateBaseUrl("https://api.deepseek.com/v1"));
    }

    @Test
    void validatesTimeoutBounds() {
        assertEquals(8000, validator.validateTimeoutMs(0));
        assertEquals(15000, validator.validateTimeoutMs(15000));
        assertThrows(QuotaFlowException.class, () -> validator.validateTimeoutMs(200));
        assertThrows(QuotaFlowException.class, () -> validator.validateTimeoutMs(130_000));
    }
}
