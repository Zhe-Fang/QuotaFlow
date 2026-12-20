package com.quotaflow.ledger.consumer;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.money.MicroUsd;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;

/**
 * Consumes expired reservation guard messages from RabbitMQ TTL+DLX delay queue.
 * If a billing-service instance crashed mid-request before settling, atomically refunds the frozen quota in Redis.
 */
@Component
public class ReserveTimeoutConsumer {

    private static final Logger log = LoggerFactory.getLogger(ReserveTimeoutConsumer.class);

    private final StringRedisTemplate redisTemplate;
    private final AlertRecordRepository alertRepository;
    private final DefaultRedisScript<List> rollbackScript;

    public ReserveTimeoutConsumer(
            StringRedisTemplate redisTemplate,
            AlertRecordRepository alertRepository
    ) {
        this.redisTemplate = redisTemplate;
        this.alertRepository = alertRepository;
        this.rollbackScript = new DefaultRedisScript<>();
        this.rollbackScript.setLocation(new ClassPathResource("lua/quota_rollback.lua"));
        this.rollbackScript.setResultType(List.class);
    }

    @RabbitListener(queues = QuotaFlowConstants.MQ_RESERVE_TIMEOUT_QUEUE)
    public void onReserveTimeout(
            ReserveTimeoutEvent event,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag
    ) throws IOException {
        try {
            if (event != null && event.tenantId() != null && event.requestId() != null) {
                MDC.put(QuotaFlowConstants.MDC_REQUEST_ID, event.requestId());
                MDC.put(QuotaFlowConstants.MDC_TENANT_ID, String.valueOf(event.tenantId()));
                String balanceKey = QuotaFlowConstants.REDIS_BALANCE_PREFIX + event.tenantId();
                String reserveKey = QuotaFlowConstants.REDIS_RESERVE_PREFIX + event.requestId();
                String activeKey = QuotaFlowConstants.REDIS_TENANT_RESERVE_ACTIVE_PREFIX + event.tenantId();
                List<?> result = redisTemplate.execute(
                        rollbackScript,
                        List.of(balanceKey, reserveKey, activeKey),
                        event.requestId(),
                        "ROLLED_BACK_TIMEOUT"
                );
                int code = (result != null && !result.isEmpty() && result.get(0) != null)
                        ? ((Number) result.get(0)).intValue() : 0;
                long balanceAfter = (result != null && result.size() > 1 && result.get(1) != null)
                        ? ((Number) result.get(1)).longValue() : 0L;

                if (code == -2) {
                    throw new IllegalStateException("Balance key missing in Redis during timeout rollback for tenantId="
                            + event.tenantId() + ", requestId=" + event.requestId());
                }

                if (code == 1) {
                    try {
                        AlertRecordEntity alert = new AlertRecordEntity();
                        alert.setTenantId(event.tenantId());
                        alert.setAlertType("RESERVE_TIMEOUT_ROLLBACK");
                        alert.setBalanceMicroUsd(balanceAfter);
                        alert.setThresholdMicroUsd(event.reservedMicroUsd());
                        alert.setMessage("Auto-refunded orphaned reservation " + event.requestId()
                                + " (" + MicroUsd.formatUsd(event.reservedMicroUsd()) + ") after timeout");
                        alertRepository.save(alert);
                    } catch (Exception alertEx) {
                        log.warn("Refund succeeded for requestId={}, but saving timeout alert failed: {}",
                                event.requestId(), alertEx.getMessage());
                    }
                    log.warn("Auto-rolled back orphaned reservation requestId={}, refunded={} microUSD",
                            event.requestId(), event.reservedMicroUsd());
                }
            }
            channel.basicAck(deliveryTag, false);
        } catch (Exception ex) {
            log.error("Error handling ReserveTimeoutEvent requestId={}: {}",
                    event == null ? "null" : event.requestId(), ex.getMessage(), ex);
            channel.basicNack(deliveryTag, false, false);
        } finally {
            MDC.clear();
        }
    }
}
