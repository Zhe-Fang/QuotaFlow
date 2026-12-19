package com.quotaflow.common.openai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible POST /v1/chat/completions request body.
 * Preserves Tool Calling, JSON Mode, multimodal content parts, and reasoning control fields.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatCompletionRequest(
        @NotBlank(message = "model is required")
        String model,

        @NotEmpty(message = "messages must not be empty")
        @Valid
        List<Message> messages,

        @JsonProperty("max_tokens")
        @Min(value = 1, message = "max_tokens must be >= 1")
        Integer maxTokens,

        Double temperature,

        Boolean stream,

        String user,

        List<Map<String, Object>> tools,

        @JsonProperty("tool_choice")
        Object toolChoice,

        @JsonProperty("parallel_tool_calls")
        Boolean parallelToolCalls,

        @JsonProperty("response_format")
        Map<String, Object> responseFormat,

        Map<String, Object> thinking,

        @JsonProperty("max_completion_tokens")
        @Min(value = 1, message = "max_completion_tokens must be >= 1")
        Integer maxCompletionTokens
) {
    /**
     * Convenience constructor for basic chat completion callers and unit tests.
     */
    public ChatCompletionRequest(
            String model,
            List<Message> messages,
            Integer maxTokens,
            Double temperature,
            Boolean stream,
            String user
    ) {
        this(model, messages, maxTokens, temperature, stream, user, null, null, null, null, null, null);
    }

    /**
     * Backward-compatible 11-arg constructor.
     */
    public ChatCompletionRequest(
            String model,
            List<Message> messages,
            Integer maxTokens,
            Double temperature,
            Boolean stream,
            String user,
            List<Map<String, Object>> tools,
            Object toolChoice,
            Boolean parallelToolCalls,
            Map<String, Object> responseFormat,
            Map<String, Object> thinking
    ) {
        this(model, messages, maxTokens, temperature, stream, user, tools, toolChoice, parallelToolCalls, responseFormat, thinking, null);
    }

    public Integer effectiveMaxTokens() {
        if (maxTokens != null && maxTokens > 0) {
            return maxTokens;
        }
        if (maxCompletionTokens != null && maxCompletionTokens > 0) {
            return maxCompletionTokens;
        }
        return null;
    }

    public ChatCompletionRequest withMaxTokens(int enforcedMaxTokens) {
        return new ChatCompletionRequest(
                model,
                messages,
                enforcedMaxTokens,
                temperature,
                stream,
                user,
                tools,
                toolChoice,
                parallelToolCalls,
                responseFormat,
                thinking,
                maxCompletionTokens
        );
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(
            @NotBlank(message = "message role is required")
            String role,

            Object content,

            @JsonProperty("tool_calls")
            List<Map<String, Object>> toolCalls,

            @JsonProperty("tool_call_id")
            String toolCallId,

            String name,

            @JsonProperty("reasoning_content")
            String reasoningContent
    ) {
        public Message(String role, String content) {
            this(role, (Object) content, null, null, null, null);
        }

        public String contentAsText() {
            if (content == null) {
                return "";
            }
            if (content instanceof String s) {
                return s;
            }
            if (content instanceof List<?> parts) {
                StringBuilder sb = new StringBuilder();
                for (Object part : parts) {
                    if (part instanceof Map<?, ?> map) {
                        Object text = map.get("text");
                        if (text != null) {
                            sb.append(text);
                        } else {
                            sb.append(part);
                        }
                    } else if (part != null) {
                        sb.append(part);
                    }
                }
                return sb.toString();
            }
            return content.toString();
        }
    }

    /**
     * Fast character-based prompt token estimator (~1 token per 3 chars, conservative for CJK + English mix).
     * Accounts for text/multimodal content, tool_calls, reasoning_content, and tool JSON schemas.
     */
    public int estimatePromptTokens() {
        long chars = 0;
        if (messages != null) {
            for (Message msg : messages) {
                if (msg == null) {
                    continue;
                }
                chars += msg.contentAsText().length();
                if (msg.reasoningContent() != null) {
                    chars += msg.reasoningContent().length();
                }
                if (msg.toolCalls() != null) {
                    chars += msg.toolCalls().toString().length();
                }
                chars += 12; // role & framing overhead
            }
        }
        if (tools != null) {
            for (Map<String, Object> tool : tools) {
                if (tool != null) {
                    chars += Math.max(120L, tool.toString().length());
                }
            }
        }
        return (int) Math.min(Integer.MAX_VALUE / 2, Math.max(8L, (chars + 2L) / 3L));
    }
}
