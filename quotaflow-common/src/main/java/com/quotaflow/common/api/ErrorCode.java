package com.quotaflow.common.api;

public enum ErrorCode {
    BAD_REQUEST(400, "QF_400_BAD_REQUEST", "Invalid request parameters"),
    UNAUTHORIZED(401, "QF_401_UNAUTHORIZED", "Missing or invalid API key"),
    API_KEY_INVALID(401, "QF_401_API_KEY_INVALID", "API key not found"),
    API_KEY_DISABLED(403, "QF_403_API_KEY_DISABLED", "API key or tenant is disabled"),
    TENANT_NOT_FOUND(404, "QF_404_TENANT_NOT_FOUND", "Tenant not found"),
    MODEL_NOT_FOUND(404, "QF_404_MODEL_NOT_FOUND", "Model pricing or route not found"),
    DUPLICATE_REQUEST(409, "QF_409_DUPLICATE_REQUEST", "Duplicate request idempotency key"),
    INSUFFICIENT_QUOTA(402, "QF_402_INSUFFICIENT_QUOTA", "Insufficient tenant quota balance"),
    RATE_LIMIT_EXCEEDED(429, "QF_429_RATE_LIMIT_EXCEEDED", "Rate limit exceeded (RPM/TPM)"),
    UPSTREAM_UNAVAILABLE(502, "QF_502_UPSTREAM_UNAVAILABLE", "All upstream model channels failed"),
    SERVICE_UNAVAILABLE(503, "QF_503_SERVICE_UNAVAILABLE", "Downstream service temporarily unavailable"),
    INTERNAL_ERROR(500, "QF_500_INTERNAL_ERROR", "Internal server error");

    private final int httpStatus;
    private final String code;
    private final String defaultMessage;

    ErrorCode(int httpStatus, String code, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String code() {
        return code;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
