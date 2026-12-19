package com.quotaflow.common.dto;

public record ApiKeyVerifyResult(
        boolean valid,
        Long keyId,
        Long tenantId,
        String tenantName,
        String keyPrefix,
        int rpmLimit,
        long alertThresholdMicroUsd,
        String status
) {
    public static ApiKeyVerifyResult invalid() {
        return new ApiKeyVerifyResult(false, null, null, null, null, 0, 0L, "INVALID");
    }
}
