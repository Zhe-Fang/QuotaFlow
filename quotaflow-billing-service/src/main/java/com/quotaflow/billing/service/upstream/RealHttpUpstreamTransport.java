package com.quotaflow.billing.service.upstream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quotaflow.billing.service.UpstreamProxyClient;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;

/**
 * Pooled HTTP/1.1 & HTTP/2 upstream LLM transport backed by a single virtual-thread JDK {@link HttpClient}.
 * Reuses connections across both JSON and SSE requests and shuts down cleanly via {@link #close()}.
 */
public class RealHttpUpstreamTransport implements AutoCloseable {

    private final ObjectMapper objectMapper;
    private final SseStreamRelay sseRelay;
    private final HttpClient sharedHttpClient;

    public RealHttpUpstreamTransport(ObjectMapper objectMapper, SseStreamRelay sseRelay) {
        this.objectMapper = objectMapper;
        this.sseRelay = sseRelay;
        this.sharedHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    public ChatCompletionResponse invoke(UpstreamChannelInfo channel, ChatCompletionRequest request) throws Exception {
        int timeoutMs = resolveTimeoutMs(channel, 30_000);
        String endpoint = resolveEndpoint(channel);
        String jsonBody = objectMapper.writeValueAsString(request);

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + channel.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = sharedHttpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Upstream returned HTTP " + resp.statusCode());
        }
        String body = resp.body();
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("Upstream returned empty completion response");
        }
        ChatCompletionResponse response = objectMapper.readValue(body, ChatCompletionResponse.class);
        if (response.usage() == null) {
            return synthesizeUsageFallback(request, response);
        }
        return response;
    }

    public UpstreamProxyClient.StreamCallResult stream(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request,
            OutputStream outputStream
    ) throws Exception {
        int timeoutMs = resolveTimeoutMs(channel, 30_000);
        String endpoint = resolveEndpoint(channel);

        // Copy full ChatCompletionRequest via Jackson ObjectNode so new fields never drift from JSON mode
        ObjectNode payload = objectMapper.valueToTree(request);
        payload.put("stream", true);
        ObjectNode streamOptions = payload.putObject("stream_options");
        streamOptions.put("include_usage", true);

        HttpResponse<InputStream> resp = sendStreamRequest(endpoint, channel, payload, timeoutMs);
        if (resp.statusCode() == 400) {
            // Close previous response stream before retrying without stream_options to prevent socket leaks
            closeQuietly(resp.body());
            payload.remove("stream_options");
            resp = sendStreamRequest(endpoint, channel, payload, timeoutMs);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            closeQuietly(resp.body());
            throw new IllegalStateException("Upstream SSE returned HTTP " + resp.statusCode());
        }
        return sseRelay.relay(channel, request.estimatePromptTokens(), resp.body(), outputStream);
    }

    private HttpResponse<InputStream> sendStreamRequest(
            String endpoint,
            UpstreamChannelInfo channel,
            ObjectNode payload,
            int timeoutMs
    ) throws Exception {
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + channel.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();
        return sharedHttpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
    }

    private ChatCompletionResponse synthesizeUsageFallback(
            ChatCompletionRequest request,
            ChatCompletionResponse response
    ) {
        int estPrompt = request.estimatePromptTokens();
        int contentChars = 0;
        if (response.choices() != null && !response.choices().isEmpty() && response.choices().get(0).message() != null) {
            ChatCompletionRequest.Message msg = response.choices().get(0).message();
            contentChars += msg.contentAsText().length();
            if (msg.reasoningContent() != null) {
                contentChars += msg.reasoningContent().length();
            }
            if (msg.toolCalls() != null) {
                contentChars += msg.toolCalls().toString().length();
            }
        }
        int estCompletion = Math.max(1, SseStreamRelay.estimateTokensFromChars(contentChars));
        return new ChatCompletionResponse(
                response.id(),
                response.object(),
                response.created(),
                response.model(),
                response.choices(),
                new ChatCompletionResponse.Usage(estPrompt, estCompletion, estPrompt + estCompletion)
        );
    }

    private String resolveEndpoint(UpstreamChannelInfo channel) {
        return channel.baseUrl().endsWith("/")
                ? channel.baseUrl() + "chat/completions"
                : channel.baseUrl() + "/chat/completions";
    }

    private int resolveTimeoutMs(UpstreamChannelInfo channel, int minMs) {
        int raw = channel.timeoutMs() > 0 ? channel.timeoutMs() : 15_000;
        return Math.max(raw, minMs);
    }

    private void closeQuietly(InputStream is) {
        if (is != null) {
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void close() {
        sharedHttpClient.close();
    }
}
