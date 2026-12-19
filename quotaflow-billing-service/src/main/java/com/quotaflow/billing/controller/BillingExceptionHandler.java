package com.quotaflow.billing.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class BillingExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(BillingExceptionHandler.class);

    @ExceptionHandler(QuotaFlowException.class)
    public ResponseEntity<ApiResponse<Void>> handleQuotaFlow(
            QuotaFlowException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (response.isCommitted()) {
            log.warn("QuotaFlowException after response already committed: {}", ex.getMessage());
            return null;
        }
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        // Reset pre-configured text/event-stream content-type if SSE failed before first byte
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        return ResponseEntity.status(ex.errorCode().httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(ex.errorCode(), ex.getMessage(), requestId));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(
            MethodArgumentNotValidException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (response.isCommitted()) {
            return null;
        }
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .orElse(ErrorCode.BAD_REQUEST.defaultMessage());
        return ResponseEntity.status(ErrorCode.BAD_REQUEST.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST, msg, requestId));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        log.error("Unhandled exception in billing-service [req={}]: {}", requestId, ex.getMessage(), ex);
        if (response.isCommitted()) {
            return null;
        }
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR, "Internal server error", requestId));
    }
}
