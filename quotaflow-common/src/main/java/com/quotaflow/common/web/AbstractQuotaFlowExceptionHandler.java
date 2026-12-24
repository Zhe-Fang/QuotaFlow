package com.quotaflow.common.web;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Shared Servlet REST exception handler producing consistent {@link ApiResponse} payloads
 * across tenant, billing, and ledger services while guarding already-committed SSE responses.
 */
public abstract class AbstractQuotaFlowExceptionHandler {

    private final Logger log = LoggerFactory.getLogger(getClass());

    protected abstract String serviceName();

    @ExceptionHandler(QuotaFlowException.class)
    public ResponseEntity<ApiResponse<Void>> handleQuotaFlow(
            QuotaFlowException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (response != null && response.isCommitted()) {
            log.warn("QuotaFlowException after response already committed in {}: {}", serviceName(), ex.getMessage());
            return null;
        }
        return jsonError(ex.errorCode(), ex.getMessage(), request, response);
    }

    public ResponseEntity<ApiResponse<Void>> handleQuotaFlow(QuotaFlowException ex, HttpServletRequest request) {
        return handleQuotaFlow(ex, request, null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(
            MethodArgumentNotValidException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (response != null && response.isCommitted()) {
            return null;
        }
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .orElse(ErrorCode.BAD_REQUEST.defaultMessage());
        return jsonError(ErrorCode.BAD_REQUEST, msg, request, response);
    }

    @ExceptionHandler({
            ConstraintViolationException.class,
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleMalformedRequest(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (response != null && response.isCommitted()) {
            return null;
        }
        return jsonError(ErrorCode.BAD_REQUEST, "Malformed request payload or parameter", request, response);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        log.error("Unhandled exception in {} [req={}]: {}", serviceName(), requestId, ex.getMessage(), ex);
        if (response != null && response.isCommitted()) {
            return null;
        }
        return jsonError(ErrorCode.INTERNAL_ERROR, "Internal server error", request, response);
    }

    protected ResponseEntity<ApiResponse<Void>> jsonError(
            ErrorCode code,
            String message,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (response != null) {
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        }
        String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
        return ResponseEntity.status(code.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(code, message, requestId));
    }
}
