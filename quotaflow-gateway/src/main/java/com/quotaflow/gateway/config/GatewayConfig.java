package com.quotaflow.gateway.config;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.gateway.service.GatewayApiKeyVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.ReactiveRedisMessageListenerContainer;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.netty.http.client.HttpClient;
import reactor.util.retry.Retry;

import java.time.Duration;

import static org.springframework.web.reactive.function.server.RequestPredicates.GET;

@Configuration
public class GatewayConfig {

    private static final Logger log = LoggerFactory.getLogger(GatewayConfig.class);

    @Bean
    @LoadBalanced
    public WebClient.Builder loadBalancedWebClientBuilder() {
        HttpClient httpClient = HttpClient.create()
                .responseTimeout(Duration.ofSeconds(5));
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient));
    }

    @Bean
    public RouterFunction<ServerResponse> indexRouter() {
        ClassPathResource indexHtml = new ClassPathResource("static/index.html");
        return RouterFunctions.route(
                GET("/"),
                request -> ServerResponse.ok().contentType(MediaType.TEXT_HTML).bodyValue(indexHtml)
        );
    }

    /**
     * Subscribes every Gateway instance to Redis Pub/Sub key-invalidation broadcasts so revoking
     * an API key evicts all local Caffeine L1 caches within milliseconds.
     */
    @Bean(destroyMethod = "destroy")
    public ReactiveRedisMessageListenerContainer apiKeyInvalidationListener(
            ReactiveRedisConnectionFactory connectionFactory,
            GatewayApiKeyVerifier keyVerifier
    ) {
        ReactiveRedisMessageListenerContainer container = new ReactiveRedisMessageListenerContainer(connectionFactory);
        container.receive(ChannelTopic.of(QuotaFlowConstants.REDIS_API_KEY_INVALIDATE_CHANNEL))
                .doOnNext(msg -> keyVerifier.evictLocal(msg.getMessage()))
                .doOnError(err -> log.warn("Redis Pub/Sub invalidation listener error, scheduling reconnect: {}", err.getMessage()))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1))
                        .maxBackoff(Duration.ofSeconds(30)))
                .subscribe();
        return container;
    }
}
