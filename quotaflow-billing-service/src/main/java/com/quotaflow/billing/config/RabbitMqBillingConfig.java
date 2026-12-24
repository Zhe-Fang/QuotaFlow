package com.quotaflow.billing.config;

import com.quotaflow.common.mq.QuotaFlowRabbitTopology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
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

    @Bean public TopicExchange eventsExchange() { return QuotaFlowRabbitTopology.eventsExchange(); }
    @Bean public DirectExchange dlqExchange() { return QuotaFlowRabbitTopology.dlqExchange(); }
    @Bean public Queue usageDlq() { return QuotaFlowRabbitTopology.usageDlq(); }
    @Bean public Binding usageDlqBinding() { return QuotaFlowRabbitTopology.usageDlqBinding(usageDlq(), dlqExchange()); }
    @Bean public Queue usageSettledQueue() { return QuotaFlowRabbitTopology.usageSettledQueue(); }
    @Bean public Binding usageSettledBinding() { return QuotaFlowRabbitTopology.usageSettledBinding(usageSettledQueue(), eventsExchange()); }
    @Bean public DirectExchange reserveDelayExchange() { return QuotaFlowRabbitTopology.reserveDelayExchange(); }
    @Bean public DirectExchange reserveTimeoutExchange() { return QuotaFlowRabbitTopology.reserveTimeoutExchange(); }
    @Bean public Queue reserveDelayQueue() { return QuotaFlowRabbitTopology.reserveDelayQueue(reserveTimeoutMs); }
    @Bean public Binding reserveDelayBinding() { return QuotaFlowRabbitTopology.reserveDelayBinding(reserveDelayQueue(), reserveDelayExchange()); }
    @Bean public Queue reserveTimeoutDlq() { return QuotaFlowRabbitTopology.reserveTimeoutDlq(); }
    @Bean public Binding reserveTimeoutDlqBinding() { return QuotaFlowRabbitTopology.reserveTimeoutDlqBinding(reserveTimeoutDlq(), dlqExchange()); }
    @Bean public Queue reserveTimeoutQueue() { return QuotaFlowRabbitTopology.reserveTimeoutQueue(); }
    @Bean public Binding reserveTimeoutBinding() { return QuotaFlowRabbitTopology.reserveTimeoutBinding(reserveTimeoutQueue(), reserveTimeoutExchange()); }
}
