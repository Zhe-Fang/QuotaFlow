package com.quotaflow.billing.service.upstream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.billing.service.ClientDisconnectDuringStreamException;
import com.quotaflow.billing.service.UpstreamProxyClient;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Built-in synthetic upstream simulator for {@code mock://} channels and fault-injection markers.
 */
public class MockUpstreamTransport {

    private final ObjectMapper objectMapper;

    public MockUpstreamTransport(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ChatCompletionResponse invoke(UpstreamChannelInfo channel, ChatCompletionRequest request, String requestId) {
        String lastPrompt = extractLastPrompt(request);
        checkFaultMarkers(lastPrompt, channel);

        int promptTokens = request.estimatePromptTokens();
        String replyText = "[QuotaFlow " + channel.name() + "] Processed prompt ("
                + Math.min(lastPrompt.length(), 80) + " chars) for model=" + request.model()
                + " [requestId=" + requestId + "]";
        int completionTokens = Math.max(12, Math.min(
                request.maxTokens() != null ? request.maxTokens() : 128,
                SseStreamRelay.estimateTokensFromChars(replyText.length()) + 16
        ));

        return new ChatCompletionResponse(
                "chatcmpl-" + shortUuid(),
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

    public UpstreamProxyClient.StreamCallResult stream(
            UpstreamChannelInfo channel,
            ChatCompletionRequest request,
            String requestId,
            OutputStream outputStream
    ) throws IOException {
        String lastPrompt = extractLastPrompt(request);
        checkFaultMarkers(lastPrompt, channel);

        String completionId = "chatcmpl-" + shortUuid();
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

            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", null);

            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("id", completionId);
            frame.put("object", "chat.completion.chunk");
            frame.put("created", created);
            frame.put("model", request.model());
            frame.put("choices", List.of(choice));

            String sseLine = "data: " + objectMapper.writeValueAsString(frame) + "\n\n";
            try {
                SseStreamRelay.writeSseLine(outputStream, sseLine);
                chunksDelivered++;
                streamedChars += piece.length();
            } catch (IOException clientIoEx) {
                if (chunksDelivered == 0) {
                    throw clientIoEx;
                }
                int partialCompletion = SseStreamRelay.estimateTokensFromChars(streamedChars);
                throw new ClientDisconnectDuringStreamException(
                        channel.name(), promptTokens, partialCompletion, streamedChars, chunksDelivered, clientIoEx
                );
            }
        }

        int completionTokens = Math.max(14, SseStreamRelay.estimateTokensFromChars(streamedChars) + 10);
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
        SseStreamRelay.writeSseLine(outputStream, "data: " + objectMapper.writeValueAsString(finalFrame) + "\n\n");
        SseStreamRelay.writeSseLine(outputStream, "data: [DONE]\n\n");
        return new UpstreamProxyClient.StreamCallResult(channel.name(), promptTokens, completionTokens, totalTokens);
    }

    private String extractLastPrompt(ChatCompletionRequest request) {
        return request.messages().stream()
                .map(ChatCompletionRequest.Message::contentAsText)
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

    private String shortUuid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
