package com.quotaflow.billing.service.upstream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.billing.service.ClientDisconnectDuringStreamException;
import com.quotaflow.billing.service.MidStreamUpstreamAbortException;
import com.quotaflow.billing.service.UpstreamProxyClient;
import com.quotaflow.common.dto.UpstreamChannelInfo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Relays upstream OpenAI SSE streams to the client output stream while tracking delivered chunks,
 * usage telemetry, and mid-stream interruption exceptions (preventing empty-stream billing and free-riding).
 */
public class SseStreamRelay {

    private final ObjectMapper objectMapper;

    public SseStreamRelay(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public UpstreamProxyClient.StreamCallResult relay(
            UpstreamChannelInfo channel,
            int initialPromptTokens,
            InputStream upstreamBody,
            OutputStream clientOutputStream
    ) throws IOException {
        int promptTokens = initialPromptTokens;
        int completionTokens = 0;
        int streamedChars = 0;
        int chunksDelivered = 0;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(upstreamBody, StandardCharsets.UTF_8))) {
            while (true) {
                String line;
                try {
                    line = reader.readLine();
                } catch (IOException upstreamIoEx) {
                    if (chunksDelivered > 0) {
                        int partialCompletion = completionTokens > 0
                                ? completionTokens
                                : estimateTokensFromChars(streamedChars);
                        throw new MidStreamUpstreamAbortException(
                                channel.name(), promptTokens, partialCompletion, streamedChars, chunksDelivered, upstreamIoEx
                        );
                    }
                    throw upstreamIoEx;
                }
                if (line == null) {
                    break;
                }
                try {
                    writeSseLine(clientOutputStream, line + "\n");
                } catch (IOException clientIoEx) {
                    if (chunksDelivered == 0) {
                        // Zero chunks flushed to client -> do not charge PARTIAL
                        throw clientIoEx;
                    }
                    int partialCompletion = completionTokens > 0
                            ? completionTokens
                            : (streamedChars == 0 ? 0 : estimateTokensFromChars(streamedChars));
                    throw new ClientDisconnectDuringStreamException(
                            channel.name(), promptTokens, partialCompletion, streamedChars, chunksDelivered, clientIoEx
                    );
                }
                if (isDataFrame(line)) {
                    chunksDelivered++;
                    ParsedFrame parsed = parseDataFrame(line);
                    if (parsed.hasUsage()) {
                        promptTokens = parsed.promptTokens() >= 0 ? parsed.promptTokens() : promptTokens;
                        completionTokens = parsed.completionTokens();
                    }
                    streamedChars += parsed.deltaChars();
                }
            }
        }

        if (chunksDelivered == 0 && completionTokens == 0) {
            throw new IllegalStateException("Upstream SSE channel '" + channel.name() + "' returned an empty HTTP 200 stream");
        }
        if (completionTokens == 0) {
            completionTokens = estimateTokensFromChars(streamedChars);
        }
        return new UpstreamProxyClient.StreamCallResult(channel.name(), promptTokens, completionTokens, promptTokens + completionTokens);
    }

    public static void writeSseLine(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public static int estimateTokensFromChars(int chars) {
        return chars <= 0 ? 0 : Math.max(1, (chars + 2) / 3);
    }

    private boolean isDataFrame(String line) {
        if (!line.startsWith("data:")) {
            return false;
        }
        String trimmed = line.trim();
        return !"data: [DONE]".equals(trimmed) && !"data:[DONE]".equals(trimmed);
    }

    private ParsedFrame parseDataFrame(String line) {
        try {
            String jsonPart = line.substring(line.indexOf(':') + 1).trim();
            JsonNode node = objectMapper.readTree(jsonPart);
            boolean hasUsage = false;
            int prompt = -1;
            int completion = 0;
            JsonNode usage = node.path("usage");
            if (!usage.isMissingNode() && !usage.isNull() && usage.has("total_tokens")) {
                hasUsage = true;
                prompt = usage.path("prompt_tokens").asInt(-1);
                completion = usage.path("completion_tokens").asInt(0);
            }
            int chars = 0;
            JsonNode delta = node.path("choices").path(0).path("delta");
            JsonNode content = delta.path("content");
            if (content.isTextual()) {
                chars += content.asText().length();
            }
            JsonNode reasoning = delta.path("reasoning_content");
            if (reasoning.isTextual()) {
                chars += reasoning.asText().length();
            }
            JsonNode toolCalls = delta.path("tool_calls");
            if (!toolCalls.isMissingNode() && !toolCalls.isNull()) {
                chars += toolCalls.toString().length();
            }
            return new ParsedFrame(hasUsage, prompt, completion, chars);
        } catch (Exception ignored) {
            return new ParsedFrame(false, -1, 0, 0);
        }
    }

    private record ParsedFrame(boolean hasUsage, int promptTokens, int completionTokens, int deltaChars) {}
}
