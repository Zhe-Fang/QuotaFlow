package com.quotaflow.common.api;

public class QuotaFlowException extends RuntimeException {
    private final ErrorCode errorCode;

    public QuotaFlowException(ErrorCode errorCode) {
        super(errorCode.defaultMessage());
        this.errorCode = errorCode;
    }

    public QuotaFlowException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}
