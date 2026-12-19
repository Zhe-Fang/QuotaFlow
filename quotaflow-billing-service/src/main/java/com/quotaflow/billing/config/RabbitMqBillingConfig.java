package com.quotaflow.billing.config;

import com.quotaflow.common.constant.QuotaFlowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMqBillingConfig {

    private static final Logger log = LoggerFactory.getLogger(RabbitMqBillingConfig.class);

    @Value("${quotaflow.reserve.timeout-ms:180000}")
    private int reserveTimeoutMs;

    @Bean
    public MessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory, MessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        template.setMandatory(true);
        template.setConfirmCallback((correlationData, ack, cause) -> {
            String id = correlationData == null ? "n/a" : correlationData.getId();
            if (!ack) {
                log.error("RabbitMQ publisher NACK for correlationId={}, cause={}", id, cause);
            }
        });
        template.setReturnsCallback(returned -> log.error(
                "RabbitMQ message unroutable: exchange={}, routingKey={}, replyText={}",
                returned.getExchange(), returned.getRoutingKey(), returned.getReplyText()
        ));
        return template;
    }

    @Bean
    public TopicExchange eventsExchange() {
        return new TopicExchange(QuotaFlowConstants.MQ_EVENTS_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange dlqExchange() {
        return new DirectExchange(QuotaFlowConstants.MQ_DLQ_EXCHANGE, true, false);
    }

    @Bean
    public Queue usageDlq() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_USAGE_DLQ).build();
    }

    @Bean
    public Binding usageDlqBinding() {
        return BindingBuilder.bind(usageDlq())
                .to(dlqExchange())
                .with(QuotaFlowConstants.MQ_USAGE_DLQ_ROUTING_KEY);
    }

    @Bean
    public Queue usageSettledQueue() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_USAGE_SETTLED_QUEUE)
                .withArgument("x-dead-letter-exchange", QuotaFlowConstants.MQ_DLQ_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", QuotaFlowConstants.MQ_USAGE_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding usageSettledBinding() {
        return BindingBuilder.bind(usageSettledQueue())
                .to(eventsExchange())
                .with(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY);
    }

    // Delay queue (TTL + DLX) for automatic rollback of un-settled quota reservations
    @Bean
    public DirectExchange reserveDelayExchange() {
        return new DirectExchange(QuotaFlowConstants.MQ_RESERVE_DELAY_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange reserveTimeoutExchange() {
        return new DirectExchange(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_EXCHANGE, true, false);
    }

    @Bean
    public Queue reserveDelayQueue() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_RESERVE_DELAY_QUEUE)
                .withArgument("x-message-ttl", reserveTimeoutMs)
                .withArgument("x-dead-letter-exchange", QuotaFlowConstants.MQ_RESERVE_TIMEOUT_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", QuotaFlowConstants.MQ_RESERVE_TIMEOUT_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding reserveDelayBinding() {
        return BindingBuilder.bind(reserveDelayQueue())
                .to(reserveDelayExchange())
                .with(QuotaFlowConstants.MQ_RESERVE_DELAY_ROUTING_KEY);
    }

    @Bean
    public Queue reserveTimeoutDlq() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_DLQ).build();
    }

    @Bean
    public Binding reserveTimeoutDlqBinding() {
        return BindingBuilder.bind(reserveTimeoutDlq())
                .to(dlqExchange())
                .with(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_DLQ_ROUTING_KEY);
    }

    @Bean
    public Queue reserveTimeoutQueue() {
        return QueueBuilder.durable(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_QUEUE)
                .withArgument("x-dead-letter-exchange", QuotaFlowConstants.MQ_DLQ_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", QuotaFlowConstants.MQ_RESERVE_TIMEOUT_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding reserveTimeoutBinding() {
        return BindingBuilder.bind(reserveTimeoutQueue())
                .to(reserveTimeoutExchange())
                .with(QuotaFlowConstants.MQ_RESERVE_TIMEOUT_ROUTING_KEY);
    }
}
