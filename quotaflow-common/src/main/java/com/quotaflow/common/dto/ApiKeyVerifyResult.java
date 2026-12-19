package com.quotaflow.common.dto;

public record ApiKeyVerifyResult(
        boolean valid,
        Long keyId,
        Long tenantId,
        String tenantName,
        String keyPrefix,
        int rpmLimit,
        int tpmLimit,
        long alertThresholdMicroUsd,
        String status
) {
    public static final int DEFAULT_TPM_LIMIT = 60_000;

    public ApiKeyVerifyResult(
            boolean valid,
            Long keyId,
            Long tenantId,
            String tenantName,
            String keyPrefix,
            int rpmLimit,
            long alertThresholdMicroUsd,
            String status
    ) {
        this(valid, keyId, tenantId, tenantName, keyPrefix, rpmLimit, DEFAULT_TPM_LIMIT, alertThresholdMicroUsd, status);
    }

    public static ApiKeyVerifyResult invalid() {
        return new ApiKeyVerifyResult(false, null, null, null, null, 0, 0, 0L, "INVALID");
    }

    public static ApiKeyVerifyResult unavailable() {
        return new ApiKeyVerifyResult(false, null, null, null, null, 0, 0, 0L, "SERVICE_UNAVAILABLE");
    }
}
