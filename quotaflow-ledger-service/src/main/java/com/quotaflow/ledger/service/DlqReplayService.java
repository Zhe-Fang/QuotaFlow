package com.quotaflow.ledger.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.ledger.controller.LedgerQueryController;
import com.rabbitmq.client.GetResponse;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Properties;

/**
 * Inspects and replays dead-lettered usage events using manual basicGet + publisher confirms before ack.
 */
@Service
public class DlqReplayService {

    private final RabbitTemplate rabbitTemplate;
    private final AmqpAdmin amqpAdmin;

    @Autowired
    public DlqReplayService(RabbitTemplate rabbitTemplate, AmqpAdmin amqpAdmin) {
        this.rabbitTemplate = rabbitTemplate;
        this.amqpAdmin = amqpAdmin;
    }

    public LedgerQueryController.DlqStats stats() {
        return new LedgerQueryController.DlqStats(QuotaFlowConstants.MQ_USAGE_DLQ, getDlqMessageCount());
    }

    public LedgerQueryController.DlqReplayResult replay(int maxMessages) {
        if (rabbitTemplate == null) {
            return new LedgerQueryController.DlqReplayResult(0, 0);
        }
        int safeMax = Math.max(1, Math.min(maxMessages, 100));
        Integer replayedCount = rabbitTemplate.execute(channel -> {
            channel.confirmSelect();
            int count = 0;
            for (int i = 0; i < safeMax; i++) {
                GetResponse resp = channel.basicGet(QuotaFlowConstants.MQ_USAGE_DLQ, false);
                if (resp == null) {
                    break;
                }
                long tag = resp.getEnvelope().getDeliveryTag();
                try {
                    channel.basicPublish(
                            QuotaFlowConstants.MQ_EVENTS_EXCHANGE,
                            QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY,
                            true,
                            resp.getProps(),
                            resp.getBody()
                    );
                    channel.waitForConfirmsOrDie(5000L);
                    channel.basicAck(tag, false);
                    count++;
                } catch (Exception ex) {
                    channel.basicNack(tag, false, true);
                    throw ex;
                }
            }
            return count;
        });
        int replayed = replayedCount == null ? 0 : replayedCount;
        return new LedgerQueryController.DlqReplayResult(replayed, getDlqMessageCount());
    }

    private long getDlqMessageCount() {
        if (amqpAdmin == null) {
            return 0L;
        }
        Properties props = amqpAdmin.getQueueProperties(QuotaFlowConstants.MQ_USAGE_DLQ);
        if (props == null) {
            return 0L;
        }
        Object count = props.get("QUEUE_MESSAGE_COUNT");
        return count instanceof Number n ? n.longValue() : 0L;
    }
}
