package com.quotaflow.tenant.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class TenantExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(TenantExceptionHandler.class);

    @ExceptionHandler(QuotaFlowException.class)
    public ResponseEntity<ApiResponse<Void>> handleQuotaFlow(QuotaFlowException ex, HttpServletRequest request) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        return ResponseEntity.status(ex.errorCode().httpStatus())
                .body(ApiResponse.fail(ex.errorCode(), ex.getMessage(), requestId));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest request) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .orElse(ErrorCode.BAD_REQUEST.defaultMessage());
        return ResponseEntity.status(ErrorCode.BAD_REQUEST.httpStatus())
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST, msg, requestId));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleDataIntegrity(DataIntegrityViolationException ex, HttpServletRequest request) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        return ResponseEntity.status(ErrorCode.BAD_REQUEST.httpStatus())
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST, "Duplicate or invalid resource data", requestId));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex, HttpServletRequest request) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        log.error("Unhandled exception in tenant-service [req={}]: {}", requestId, ex.getMessage(), ex);
        return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.httpStatus())
                .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR, "Internal server error", requestId));
    }
}
