package com.quotaflow.billing.config;

import com.quotaflow.billing.service.ModelRouteCacheService;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * Subscribes billing-service pods to Redis Pub/Sub model route/pricing invalidations
 * so pricing or channel changes evict L1 Caffeine route caches across replicas immediately.
 */
@Configuration
public class RouteCachePubSubConfig {

    @Bean
    public RedisMessageListenerContainer modelRouteInvalidationListener(
            RedisConnectionFactory connectionFactory,
            ModelRouteCacheService modelRouteCacheService
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(
                (message, pattern) -> {
                    String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                    modelRouteCacheService.evict(payload);
                },
                new ChannelTopic(QuotaFlowConstants.REDIS_MODEL_ROUTE_INVALIDATE_CHANNEL)
        );
        return container;
    }
}
