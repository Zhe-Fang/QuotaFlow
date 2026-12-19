package com.quotaflow.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCompletionRequestAndContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    void estimatesPromptTokensWithFloorMessagesAndToolsOverhead() {
        ChatCompletionRequest empty = new ChatCompletionRequest("gpt-6.1-sol", List.of(), 64, 0.0, false, null);
        assertEquals(8, empty.estimatePromptTokens(), "Empty messages must clamp to minimum 8 tokens");

        ChatCompletionRequest withTools = new ChatCompletionRequest(
                "deepseek-flash",
                List.of(
                        new ChatCompletionRequest.Message("system", "You are a helpful SQL assistant."),
                        new ChatCompletionRequest.Message("user", "查询本季度毛利率")
                ),
                128, 0.1, false, "u1",
                List.of(Map.of("type", "function", "function", Map.of("name", "run_dsl"))),
                "required", true, Map.of("type", "json_object"), Map.of("type", "disabled")
        );
        // 32 + 8 + 24 (framing) + 120 (tool) = 184 chars -> (184 + 2) / 3 = 62
        assertEquals(62, withTools.estimatePromptTokens());
    }

    @Test
    void preservesAgenticToolCallingAndPromptCacheFieldsDuringJsonRoundTrip() throws Exception {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "deepseek-flash",
                List.of(new ChatCompletionRequest.Message("user", "Run tool", null, null, null, null)),
                256, 0.0, false, null,
                List.of(Map.of("type", "function")), "auto", false,
                Map.of("type", "json_object"), Map.of("type", "enabled")
        );
        String json = objectMapper.writeValueAsString(req);
        assertTrue(json.contains("\"tool_choice\":\"auto\""));
        assertTrue(json.contains("\"parallel_tool_calls\":false"));
        assertFalse(json.contains("\"user\":"), "NON_NULL should omit null user field");

        ChatCompletionResponse.Usage usage = new ChatCompletionResponse.Usage(
                335, 57, 392, Map.of("cached_tokens", 128), 128, 207
        );
        String usageJson = objectMapper.writeValueAsString(usage);
        assertTrue(usageJson.contains("\"prompt_cache_hit_tokens\":128"));
        assertTrue(usageJson.contains("\"prompt_cache_miss_tokens\":207"));
    }

    @Test
    void mapsEveryErrorCodeToExpectedHttpStatusAndApiResponseEnvelope() {
        for (ErrorCode code : ErrorCode.values()) {
            assertNotNull(code.code());
            assertTrue(code.httpStatus() >= 400 && code.httpStatus() <= 599);
            assertNotNull(code.defaultMessage());
        }
        assertEquals(402, ErrorCode.INSUFFICIENT_QUOTA.httpStatus());
        assertEquals(429, ErrorCode.RATE_LIMIT_EXCEEDED.httpStatus());
        assertEquals(409, ErrorCode.DUPLICATE_REQUEST.httpStatus());
        assertEquals(502, ErrorCode.UPSTREAM_UNAVAILABLE.httpStatus());

        QuotaFlowException ex = new QuotaFlowException(ErrorCode.INSUFFICIENT_QUOTA);
        assertEquals(ErrorCode.INSUFFICIENT_QUOTA, ex.errorCode());
        assertEquals(ErrorCode.INSUFFICIENT_QUOTA.defaultMessage(), ex.getMessage());

        ApiResponse<String> ok = ApiResponse.ok("payload", "req-1");
        assertEquals("OK", ok.code());
        assertEquals("payload", ok.data());

        ApiResponse<Void> fail = ApiResponse.fail(ErrorCode.RATE_LIMIT_EXCEEDED, "Too fast", "req-2");
        assertEquals(ErrorCode.RATE_LIMIT_EXCEEDED.code(), fail.code());
        assertEquals("Too fast", fail.message());
    }

    @Test
    void apiKeyVerifyResultDefaultsTpmLimitAndInvalidSentinel() {
        ApiKeyVerifyResult legacy = new ApiKeyVerifyResult(true, 1L, 2L, "Team", "qf_...", 60, 1000L, "ACTIVE");
        assertEquals(ApiKeyVerifyResult.DEFAULT_TPM_LIMIT, legacy.tpmLimit());

        ApiKeyVerifyResult invalid = ApiKeyVerifyResult.invalid();
        assertFalse(invalid.valid());
        assertEquals("INVALID", invalid.status());
        assertEquals(0, invalid.tpmLimit());
    }
}
