package com.quotaflow.billing.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class BillingExceptionHandler {

    @ExceptionHandler(QuotaFlowException.class)
    public ResponseEntity<ApiResponse<Void>> handleQuotaFlow(
            QuotaFlowException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        if (!response.isCommitted()) {
            // Reset pre-configured text/event-stream content-type if SSE failed before first byte
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        }
        return ResponseEntity.status(ex.errorCode().httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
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
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(ErrorCode.BAD_REQUEST, msg, requestId));
    }
}
