package com.quotaflow.common.openai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible POST /v1/chat/completions request body.
 * Preserves Tool Calling, JSON Mode, and reasoning control fields for agentic clients.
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

        Map<String, Object> thinking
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
        this(model, messages, maxTokens, temperature, stream, user, null, null, null, null, null);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(
            @NotBlank(message = "message role is required")
            String role,

            String content,

            @JsonProperty("tool_calls")
            List<Map<String, Object>> toolCalls,

            @JsonProperty("tool_call_id")
            String toolCallId,

            String name,

            @JsonProperty("reasoning_content")
            String reasoningContent
    ) {
        public Message(String role, String content) {
            this(role, content, null, null, null, null);
        }
    }

    /**
     * Fast character-based prompt token estimator (~1 token per 3 chars, conservative for CJK + English mix).
     */
    public int estimatePromptTokens() {
        int chars = 0;
        if (messages != null) {
            for (Message msg : messages) {
                if (msg != null && msg.content() != null) {
                    chars += msg.content().length();
                }
                chars += 12; // role & framing overhead
            }
        }
        if (tools != null) {
            chars += tools.size() * 120;
        }
        return Math.max(8, (chars + 2) / 3);
    }
}
