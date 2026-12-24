package com.quotaflow.billing.controller;

import com.quotaflow.common.web.AbstractQuotaFlowExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class BillingExceptionHandler extends AbstractQuotaFlowExceptionHandler {

    @Override
    protected String serviceName() {
        return "billing-service";
    }
}
