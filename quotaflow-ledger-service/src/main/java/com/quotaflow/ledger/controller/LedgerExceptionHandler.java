package com.quotaflow.ledger.controller;

import com.quotaflow.common.web.AbstractQuotaFlowExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class LedgerExceptionHandler extends AbstractQuotaFlowExceptionHandler {

    @Override
    protected String serviceName() {
        return "ledger-service";
    }
}
