package com.quotaflow.billing.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

/**
 * Forwards OpenAI-compatible chat completion requests (both non-streaming JSON and SSE stream=true)
 * across prioritized upstream channels with Redis 3-state circuit breaker and automatic failover.
 * Uses a shared virtual-thread-backed HttpClient pool to prevent socket/thread leaks under long SSE streams.
 */
@Component
public class UpstreamProxyClient {

    private static final Logger log = LoggerFactory.getLogger(UpstreamProxyClient.class);

    private final ChannelHealthTracker healthTracker;
    private final ObjectMapper objectMapper;
    private final HttpClient sharedHttpClient;

    public UpstreamProxyClient() {
        this(null, new ObjectMapper());
    }

    @Autowired
    public UpstreamProxyClient(ChannelHealthTracker healthTracker, ObjectMapper objectMapper) {
        this.healthTracker = healthTracker;
        this.objectMapper = objectMapper;
        this.sharedHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    public UpstreamCallResult invokeWithFailover(
            List<UpstreamChannelInfo> channels,
            ChatCompletionRequest request,
            String requestId
    ) {
        List<UpstreamChannelInfo> candidates = selectCandidateChannels(channels, requestId);
        Exception lastError = null;
        for (UpstreamChannelInfo channel : candidates) {
            try {
                ChatCompletionResponse response = callSingleChannel(channel, request, requestId);
                if (healthTracker != null) {
                    healthTracker.recordSuccess(channel.channelId());
                }
                return new UpstreamCallResult(channel.name(), response);
            } catch (Exception ex) {
                lastError = ex;
                if (healthTracker != null) {
                    healthTracker.recordFailure(channel.channelId(), channel.name());
                }
                log.warn("Upstream channel '{}' failed for requestId={}, trying next fallback channel: {}",
                        channel.name(), requestId, ex.getMessage());
            }
        }

        String detail = lastError == null ? "No channel succeeded" : lastError.getMessage();
        throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "All upstream channels failed: " + detail);
    }

    /**
     * Streams OpenAI SSE chunks directly to the HTTP output stream and returns exact token usage for settlement.
     */
    public StreamCallResult streamWithFailover(
            List<UpstreamChannelInfo> channels,
            ChatCompletionRequest request,
            String requestId,
            OutputStream outputStream
    ) {
        List<UpstreamChannelInfo> candidates = selectCandidateChannels(channels, requestId);
        Exception lastError = null;
        for (UpstreamChannelInfo channel : candidates) {
            try {
                StreamCallResult result = channel.baseUrl().startsWith("mock://")
                        ? streamMockChannel(channel, request, requestId, outputStream)
                        : streamRealHttpChannel(channel, request, outputStream);
                if (healthTracker != null) {
                    healthTracker.recordSuccess(channel.channelId());
                }
                return result;
            } catch (ClientDisconnectDuringStreamException disconnect) {
                // Client closed SSE socket mid-stream: upstream is healthy! Do NOT penalize circuit breaker or failover.
                if (healthTracker != null) {
                    healthTracker.recordSuccess(channel.channelId());
                }
                throw disconnect;
            } catch (Exception ex) {
                lastError = ex;
                if (healthTracker != null) {
                    healthTracker.recordFailure(channel.channelId(), channel.name());
                }
                log.warn("Streaming upstream channel '{}' failed for requestId={}, trying fallback: {}",
                        channel.name(), requestId, ex.getMessage());
            }
        }
        String detail = lastError == null ? "No streaming channel succeeded" : lastError.getMessage();
        throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "All upstream channels failed: " + detail);
    }

    private List<UpstreamChannelInfo> selectCandidateChannels(List<UpstreamChannelInfo> channels, String requestId) {
        if (channels == null || channels.isEmpty()) {
            throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "No enabled upstream channels configured");
        }
        List<UpstreamChannelInfo> enabled = channels.stream().filter(UpstreamChannelInfo::enabled).toList();
        if (enabled.isEmpty()) {
            throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "No enabled upstream channels configured");
        }
        if (healthTracker == null) {
            return enabled;
        }
        List<UpstreamChannelInfo> permitted = new ArrayList<>();
        List<UpstreamChannelInfo> rejected = new ArrayList<>();
        for (UpstreamChannelInfo ch : enabled) {
            ChannelHealthTracker.RoutePermit permit = healthTracker.tryAcquirePermit(ch.channelId(), requestId);
            if (permit == ChannelHealthTracker.RoutePermit.ALLOW_CLOSED
                    || permit == ChannelHealthTracker.RoutePermit.ALLOW_HALF_OPEN_PROBE) {
                permitted.add(ch);
            } else {
                rejected.add(ch);
            }
        }
        // Prefer permitted channels (CLOSED or single HALF_OPEN probe).
        // If every channel is OPEN/probing simultaneously, allow last-resort fallback to prevent permanent deadlock.
        return permitted.isEmpty() ? rejected : permitted;
    }

    private ChatCompletionResponse callSingleChannel(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request,
            String requestId
    ) {
        if (channel.baseUrl().startsWith("mock://")) {
            return invokeMockChannel(channel, request, requestId);
        }
        return invokeRealHttpChannel(channel, request);
    }

    private ChatCompletionResponse invokeMockChannel(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request,
            String requestId
    ) {
        String lastPrompt = extractLastPrompt(request);
        checkFaultMarkers(lastPrompt, channel);

        int promptTokens = request.estimatePromptTokens();
        String replyText = "[QuotaFlow " + channel.name() + "] Processed prompt ("
                + Math.min(lastPrompt.length(), 80) + " chars) for model=" + request.model()
                + " [requestId=" + requestId + "]";
        int completionTokens = Math.max(12, Math.min(
                request.maxTokens() != null ? request.maxTokens() : 128,
                (replyText.length() + 2) / 3 + 16
        ));

        return new ChatCompletionResponse(
                "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                "chat.completion",
                Instant.now().getEpochSecond(),
                request.model(),
                List.of(new ChatCompletionResponse.Choice(
                        0,
                        new ChatCompletionRequest.Message("assistant", replyText),
                        "stop"
                )),
                new ChatCompletionResponse.Usage(promptTokens, completionTokens, promptTokens + completionTokens)
        );
    }

    private StreamCallResult streamMockChannel(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request,
            String requestId,
            OutputStream outputStream
    ) throws IOException {
        String lastPrompt = extractLastPrompt(request);
        checkFaultMarkers(lastPrompt, channel);

        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        long created = Instant.now().getEpochSecond();
        List<String> chunks = List.of(
                "[QuotaFlow " + channel.name() + " SSE] ",
                "Streaming response for ",
                request.model() + " ",
                "(requestId=" + requestId + ")."
        );

        int promptTokens = request.estimatePromptTokens();
        int streamedChars = 0;
        int chunksDelivered = 0;

        for (int i = 0; i < chunks.size(); i++) {
            String piece = chunks.get(i);
            Map<String, Object> delta = new LinkedHashMap<>();
            if (i == 0) {
                delta.put("role", "assistant");
            }
            delta.put("content", piece);
            Map<String, Object> frame = Map.of(
                    "id", completionId,
                    "object", "chat.completion.chunk",
                    "created", created,
                    "model", request.model(),
                    "choices", List.of(Map.of("index", 0, "delta", delta, "finish_reason", ""))
            );
            String sseLine = "data: " + objectMapper.writeValueAsString(frame) + "\n\n";
            try {
                writeSseLine(outputStream, sseLine);
                chunksDelivered++;
                streamedChars += piece.length();
            } catch (IOException clientIoEx) {
                int partialCompletion = chunksDelivered == 0 ? 0 : Math.max(1, (streamedChars + 2) / 3);
                throw new ClientDisconnectDuringStreamException(
                        channel.name(), promptTokens, partialCompletion, streamedChars, chunksDelivered, clientIoEx
                );
            }
        }

        int completionTokens = Math.max(14, streamedChars / 3 + 10);
        int totalTokens = promptTokens + completionTokens;

        Map<String, Object> finalFrame = Map.of(
                "id", completionId,
                "object", "chat.completion.chunk",
                "created", created,
                "model", request.model(),
                "choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", "stop")),
                "usage", Map.of(
                        "prompt_tokens", promptTokens,
                        "completion_tokens", completionTokens,
                        "total_tokens", totalTokens
                )
        );
        try {
            writeSseLine(outputStream, "data: " + objectMapper.writeValueAsString(finalFrame) + "\n\n");
            writeSseLine(outputStream, "data: [DONE]\n\n");
        } catch (IOException clientIoEx) {
            throw new ClientDisconnectDuringStreamException(
                    channel.name(), promptTokens, completionTokens, streamedChars, chunksDelivered, clientIoEx
            );
        }
        return new StreamCallResult(channel.name(), promptTokens, completionTokens, totalTokens);
    }

    private StreamCallResult streamRealHttpChannel(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request,
            OutputStream outputStream
    ) throws Exception {
        int timeoutMs = channel.timeoutMs() > 0 ? channel.timeoutMs() : 15000;
        String endpoint = channel.baseUrl().endsWith("/")
                ? channel.baseUrl() + "chat/completions"
                : channel.baseUrl() + "/chat/completions";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", request.model());
        payload.put("messages", request.messages());
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));
        if (request.maxTokens() != null) payload.put("max_tokens", request.maxTokens());
        if (request.temperature() != null) payload.put("temperature", request.temperature());
        if (request.tools() != null) payload.put("tools", request.tools());
        if (request.toolChoice() != null) payload.put("tool_choice", request.toolChoice());
        if (request.parallelToolCalls() != null) payload.put("parallel_tool_calls", request.parallelToolCalls());
        if (request.responseFormat() != null) payload.put("response_format", request.responseFormat());
        if (request.thinking() != null) payload.put("thinking", request.thinking());

        HttpResponse<java.io.InputStream> resp = sendStreamRequest(sharedHttpClient, endpoint, channel, payload, timeoutMs);
        if (resp.statusCode() == 400) {
            // Some legacy OpenAI-compatible gateways reject stream_options; retry gracefully without it
            payload.remove("stream_options");
            resp = sendStreamRequest(sharedHttpClient, endpoint, channel, payload, timeoutMs);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Upstream SSE returned HTTP " + resp.statusCode());
        }

        int promptTokens = request.estimatePromptTokens();
        int completionTokens = 0;
        int streamedChars = 0;
        int chunksDelivered = 0;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    writeSseLine(outputStream, line + "\n");
                } catch (IOException clientIoEx) {
                    int partialCompletion = completionTokens > 0
                            ? completionTokens
                            : (streamedChars == 0 ? 0 : Math.max(1, (streamedChars + 2) / 3));
                    throw new ClientDisconnectDuringStreamException(
                            channel.name(), promptTokens, partialCompletion, streamedChars, chunksDelivered, clientIoEx
                    );
                }
                if (line.startsWith("data: ") && !line.equals("data: [DONE]")) {
                    chunksDelivered++;
                    try {
                        JsonNode node = objectMapper.readTree(line.substring(6));
                        JsonNode usage = node.path("usage");
                        if (!usage.isMissingNode() && !usage.isNull() && usage.has("total_tokens")) {
                            promptTokens = usage.path("prompt_tokens").asInt(promptTokens);
                            completionTokens = usage.path("completion_tokens").asInt(completionTokens);
                        }
                        JsonNode deltaContent = node.path("choices").path(0).path("delta").path("content");
                        if (deltaContent.isTextual()) {
                            streamedChars += deltaContent.asText().length();
                        }
                        JsonNode reasoningDelta = node.path("choices").path(0).path("delta").path("reasoning_content");
                        if (reasoningDelta.isTextual()) {
                            streamedChars += reasoningDelta.asText().length();
                        }
                    } catch (Exception ignored) {
                        // Non-JSON comment or partial metadata frame
                    }
                }
            }
        }
        if (completionTokens == 0) {
            completionTokens = Math.max(1, (streamedChars + 2) / 3);
        }
        return new StreamCallResult(channel.name(), promptTokens, completionTokens, promptTokens + completionTokens);
    }

    private ChatCompletionResponse invokeRealHttpChannel(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request
    ) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        int timeout = channel.timeoutMs() > 0 ? channel.timeoutMs() : 15000;
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(Math.max(timeout, 30000));

        String endpoint = channel.baseUrl().endsWith("/")
                ? channel.baseUrl() + "chat/completions"
                : channel.baseUrl() + "/chat/completions";

        RestClient client = RestClient.builder().requestFactory(factory).build();
        ChatCompletionResponse response = client.post()
                .uri(endpoint)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + channel.apiKey())
                .body(request)
                .retrieve()
                .body(ChatCompletionResponse.class);

        if (response == null) {
            throw new IllegalStateException("Upstream returned empty completion response");
        }
        if (response.usage() == null) {
            // Graceful fallback for compatible upstreams that omit the usage block
            int estPrompt = request.estimatePromptTokens();
            int contentChars = (response.choices() != null && !response.choices().isEmpty()
                    && response.choices().get(0).message() != null
                    && response.choices().get(0).message().content() != null)
                    ? response.choices().get(0).message().content().length() : 0;
            int estCompletion = Math.max(1, (contentChars + 2) / 3);
            return new ChatCompletionResponse(
                    response.id(),
                    response.object(),
                    response.created(),
                    response.model(),
                    response.choices(),
                    new ChatCompletionResponse.Usage(estPrompt, estCompletion, estPrompt + estCompletion)
            );
        }
        return response;
    }

    private HttpResponse<java.io.InputStream> sendStreamRequest(
            HttpClient client,
            String endpoint,
            UpstreamChannelInfo channel,
            Map<String, Object> payload,
            int timeoutMs
    ) throws Exception {
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofMillis(Math.max(timeoutMs, 30000)))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + channel.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        return client.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
    }

    private String extractLastPrompt(ChatCompletionRequest request) {
        return request.messages().stream()
                .map(m -> m.content() == null ? "" : m.content())
                .reduce((first, second) -> second)
                .orElse("");
    }

    private void checkFaultMarkers(String lastPrompt, UpstreamChannelInfo channel) {
        if (lastPrompt.contains("[SIMULATE_ALL_FAIL]")) {
            throw new IllegalStateException("Simulated total upstream outage on " + channel.name());
        }
        if (lastPrompt.contains("[SIMULATE_PRIMARY_FAIL]") && channel.priority() == 1) {
            throw new IllegalStateException("Simulated 503 failure on primary channel " + channel.name());
        }
    }

    private void writeSseLine(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public record UpstreamCallResult(String channelName, ChatCompletionResponse response) {}

    public record StreamCallResult(String channelName, int promptTokens, int completionTokens, int totalTokens) {}
}
