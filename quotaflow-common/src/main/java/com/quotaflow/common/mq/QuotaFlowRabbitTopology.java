package com.quotaflow.common.mq;

import com.quotaflow.common.constant.QuotaFlowConstants;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;

/**
 * Shared RabbitMQ exchange, queue, DLQ, and delay-queue topology factory
 * preventing PRECONDITION_FAILED parameter drift between billing-service and ledger-service.
 */
public final class QuotaFlowRabbitTopology {

    private QuotaFlowRabbitTopology() {
    }

    public static TopicExchange eventsExchange() {
        return new TopicExchange(QuotaFlowConstants.MQ_EVENTS_EXCHANGE, true, false);
    }

    public static DirectExchange dlqExchange() {
        return new DirectExchange(QuotaFlowConstants.MQ_DLQ_EXCHANGE, true, false);
    }

    public static Queue usageDlq() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_USAGE_DLQ).build();
    }

    public static Binding usageDlqBinding(Queue usageDlq, DirectExchange dlqExchange) {
        return BindingBuilder.bind(usageDlq)
                .to(dlqExchange)
                .with(QuotaFlowConstants.MQ_USAGE_DLQ_ROUTING_KEY);
    }

    public static Queue usageSettledQueue() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_USAGE_SETTLED_QUEUE)
                .withArgument("x-dead-letter-exchange", QuotaFlowConstants.MQ_DLQ_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", QuotaFlowConstants.MQ_USAGE_DLQ_ROUTING_KEY)
                .build();
    }

    public static Binding usageSettledBinding(Queue usageSettledQueue, TopicExchange eventsExchange) {
        return BindingBuilder.bind(usageSettledQueue)
                .to(eventsExchange)
                .with(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY);
    }

    public static DirectExchange reserveDelayExchange() {
        return new DirectExchange(QuotaFlowConstants.MQ_RESERVE_DELAY_EXCHANGE, true, false);
    }

    public static DirectExchange reserveTimeoutExchange() {
        return new DirectExchange(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_EXCHANGE, true, false);
    }

    public static Queue reserveDelayQueue(int reserveTimeoutMs) {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_RESERVE_DELAY_QUEUE)
                .withArgument("x-message-ttl", reserveTimeoutMs)
                .withArgument("x-dead-letter-exchange", QuotaFlowConstants.MQ_RESERVE_TIMEOUT_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", QuotaFlowConstants.MQ_RESERVE_TIMEOUT_ROUTING_KEY)
                .build();
    }

    public static Binding reserveDelayBinding(Queue reserveDelayQueue, DirectExchange reserveDelayExchange) {
        return BindingBuilder.bind(reserveDelayQueue)
                .to(reserveDelayExchange)
                .with(QuotaFlowConstants.MQ_RESERVE_DELAY_ROUTING_KEY);
    }

    public static Queue reserveTimeoutDlq() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_DLQ).build();
    }

    public static Binding reserveTimeoutDlqBinding(Queue reserveTimeoutDlq, DirectExchange dlqExchange) {
        return BindingBuilder.bind(reserveTimeoutDlq)
                .to(dlqExchange)
                .with(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_DLQ_ROUTING_KEY);
    }

    public static Queue reserveTimeoutQueue() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_QUEUE)
                .withArgument("x-dead-letter-exchange", QuotaFlowConstants.MQ_DLQ_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", QuotaFlowConstants.MQ_RESERVE_TIMEOUT_DLQ_ROUTING_KEY)
                .build();
    }

    public static Binding reserveTimeoutBinding(Queue reserveTimeoutQueue, DirectExchange reserveTimeoutExchange) {
        return BindingBuilder.bind(reserveTimeoutQueue)
                .to(reserveTimeoutExchange)
                .with(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_ROUTING_KEY);
    }
}
