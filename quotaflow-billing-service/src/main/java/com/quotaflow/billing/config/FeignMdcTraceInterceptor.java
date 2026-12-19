package com.quotaflow.billing.config;

import com.quotaflow.common.constant.QuotaFlowConstants;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Propagates SLF4J MDC trace context (X-Request-Id, X-Tenant-Id) onto outbound OpenFeign calls
 * to tenant-service and ledger-service.
 */
@Component
public class FeignMdcTraceInterceptor implements RequestInterceptor {

    @Override
    public void apply(RequestTemplate template) {
        String requestId = MDC.get(QuotaFlowConstants.MDC_REQUEST_ID);
        if (requestId != null && !requestId.isBlank()) {
            template.header(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
        }
        String tenantId = MDC.get(QuotaFlowConstants.MDC_TENANT_ID);
        if (tenantId != null && !tenantId.isBlank()) {
            template.header(QuotaFlowConstants.HEADER_TENANT_ID, tenantId);
        }
    }
}
