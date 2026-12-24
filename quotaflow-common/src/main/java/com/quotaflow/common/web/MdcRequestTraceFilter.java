package com.quotaflow.common.web;

import com.quotaflow.common.constant.QuotaFlowConstants;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Shared Servlet MDC filter binding X-Request-Id and X-Tenant-Id for correlated structured logging.
 * Optional dependency in quotaflow-common so reactive quotaflow-gateway stays Servlet-free.
 */
public class MdcRequestTraceFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            String requestId = request.getHeader(QuotaFlowConstants.HEADER_REQUEST_ID);
            String tenantId = request.getHeader(QuotaFlowConstants.HEADER_TENANT_ID);
            if (requestId != null && !requestId.isBlank()) {
                MDC.put(QuotaFlowConstants.MDC_REQUEST_ID, requestId.trim());
            }
            if (tenantId != null && !tenantId.isBlank()) {
                MDC.put(QuotaFlowConstants.MDC_TENANT_ID, tenantId.trim());
            }
            filterChain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }
}
