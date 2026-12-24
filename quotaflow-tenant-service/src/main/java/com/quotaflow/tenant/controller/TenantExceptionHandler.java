package com.quotaflow.tenant.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.web.AbstractQuotaFlowExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class TenantExceptionHandler extends AbstractQuotaFlowExceptionHandler {

    @Override
    protected String serviceName() {
        return "tenant-service";
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleDataIntegrity(
            DataIntegrityViolationException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return jsonError(ErrorCode.BAD_REQUEST, "Duplicate or invalid resource data", request, response);
    }
}
