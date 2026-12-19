package com.quotaflow.billing.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.event.UsageSettledEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class BillingEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(BillingEventPublisher.class);

    private final RabbitTemplate rabbitTemplate;

    public BillingEventPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void publishReserveDelayGuard(ReserveTimeoutEvent event) {
        try {
            rabbitTemplate.convertAndSend(
                    QuotaFlowConstants.MQ_RESERVE_DELAY_EXCHANGE,
                    QuotaFlowConstants.MQ_RESERVE_DELAY_ROUTING_KEY,
                    event,
                    msg -> {
                        if (event.requestId() != null) {
                            msg.getMessageProperties().setHeader(QuotaFlowConstants.HEADER_REQUEST_ID, event.requestId());
                        }
                        if (event.tenantId() != null) {
                            msg.getMessageProperties().setHeader(QuotaFlowConstants.HEADER_TENANT_ID, String.valueOf(event.tenantId()));
                        }
                        return msg;
                    },
                    new CorrelationData("delay-" + event.requestId())
            );
        } catch (Exception e) {
            log.warn("Failed to publish reserve delay guard for requestId={}: {}", event.requestId(), e.getMessage());
        }
    }

    public void publishUsageSettledOrThrow(UsageSettledEvent event) {
        rabbitTemplate.convertAndSend(
                QuotaFlowConstants.MQ_EVENTS_EXCHANGE,
                QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY,
                event,
                msg -> {
                    if (event.requestId() != null) {
                        msg.getMessageProperties().setHeader(QuotaFlowConstants.HEADER_REQUEST_ID, event.requestId());
                    }
                    if (event.tenantId() != null) {
                        msg.getMessageProperties().setHeader(QuotaFlowConstants.HEADER_TENANT_ID, String.valueOf(event.tenantId()));
                    }
                    return msg;
                },
                new CorrelationData("usage-" + event.requestId())
        );
    }

    public void publishUsageSettled(UsageSettledEvent event) {
        try {
            publishUsageSettledOrThrow(event);
        } catch (Exception e) {
            log.error("Failed to publish usage settled event for requestId={}: {}", event.requestId(), e.getMessage());
        }
    }
}
