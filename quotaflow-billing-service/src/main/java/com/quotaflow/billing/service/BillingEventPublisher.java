package com.quotaflow.billing.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.event.UsageSettledEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
public class BillingEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(BillingEventPublisher.class);
    private static final long CONFIRM_TIMEOUT_SECONDS = 5L;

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
        CorrelationData correlation = new CorrelationData("usage-" + event.requestId());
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
                correlation
        );
        // Wait for real RabbitMQ Broker Publisher Confirm so Outbox NEVER marks a NACKed/unroutable event as SENT
        try {
            CorrelationData.Confirm confirm = correlation.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (confirm == null || !confirm.isAck()) {
                throw new IllegalStateException("RabbitMQ broker NACK for requestId=" + event.requestId()
                        + (confirm != null && confirm.getReason() != null ? ": " + confirm.getReason() : ""));
            }
            if (correlation.getReturned() != null) {
                throw new IllegalStateException("RabbitMQ message unroutable for requestId=" + event.requestId()
                        + ": " + correlation.getReturned().getReplyText());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for RabbitMQ confirm for requestId=" + event.requestId(), ie);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new IllegalStateException("RabbitMQ publisher confirm failed for requestId=" + event.requestId()
                    + ": " + ex.getMessage(), ex);
        }
    }

    public void publishUsageSettled(UsageSettledEvent event) {
        try {
            publishUsageSettledOrThrow(event);
        } catch (Exception e) {
            log.error("Failed to publish usage settled event for requestId={}: {}", event.requestId(), e.getMessage());
        }
    }
}
