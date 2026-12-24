package com.quotaflow.billing.config;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MdcRequestTraceFilter extends com.quotaflow.common.web.MdcRequestTraceFilter {
}
