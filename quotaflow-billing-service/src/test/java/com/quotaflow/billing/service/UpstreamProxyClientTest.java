package com.quotaflow.billing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpstreamProxyClientTest {

    private HttpServer server;
    private String baseUrl;
    private UpstreamProxyClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        client = new UpstreamProxyClient(null, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void streamRealHttpSendsIncludeUsageAndParsesExactTokens() {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String sse = """
                    data: {"id":"cmpl-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"Hello "}}]}

                    data: {"id":"cmpl-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"DataPilot"}}]}

                    data: {"id":"cmpl-1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":18,"completion_tokens":24,"total_tokens":42}}

                    data: [DONE]

                    """;
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        UpstreamChannelInfo ch = new UpstreamChannelInfo(1L, "real-http-sse", baseUrl, "sk-test", 1, 5000, true);
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "ping")),
                128,
                0.2,
                true,
                null
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        UpstreamProxyClient.StreamCallResult result = client.streamWithFailover(List.of(ch), req, "req-sse-1", out);

        assertTrue(receivedBody.get().contains("\"include_usage\":true"));
        assertEquals("real-http-sse", result.channelName());
        assertEquals(18, result.promptTokens());
        assertEquals(24, result.completionTokens());
        assertEquals(42, result.totalTokens());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("data: [DONE]"));
    }

    @Test
    void streamRealHttpRetriesWithoutStreamOptionsOn400AndFallsBackToCharEstimation() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            attempts.incrementAndGet();
            if (body.contains("stream_options")) {
                byte[] err = "{\"error\":\"unsupported parameter stream_options\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            String sse = """
                    data: {"id":"cmpl-2","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"legacy upstream text"}}]}

                    data: [DONE]

                    """;
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        UpstreamChannelInfo ch = new UpstreamChannelInfo(2L, "legacy-sse", baseUrl, "sk-test", 1, 5000, true);
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "hello legacy")),
                128,
                0.2,
                true,
                null
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        UpstreamProxyClient.StreamCallResult result = client.streamWithFailover(List.of(ch), req, "req-sse-2", out);

        assertEquals(2, attempts.get(), "Must retry once without stream_options on HTTP 400");
        assertTrue(result.completionTokens() > 0, "Must estimate completion tokens when upstream omits usage");
        assertEquals(result.promptTokens() + result.completionTokens(), result.totalTokens());
    }

    @Test
    void nonStreamingHttpFailsOverFrom503PrimaryToHealthyBackup() {
        server.createContext("/primary/chat/completions", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.createContext("/backup/chat/completions", exchange -> {
            String json = """
                    {
                      "id": "chatcmpl-backup",
                      "object": "chat.completion",
                      "created": 1700000000,
                      "model": "gpt-4o-mini",
                      "choices": [{"index": 0, "message": {"role": "assistant", "content": "Backup ok"}, "finish_reason": "stop"}]
                    }
                    """;
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        UpstreamChannelInfo primary = new UpstreamChannelInfo(10L, "http-primary", root + "/primary", "sk-1", 1, 5000, true);
        UpstreamChannelInfo backup = new UpstreamChannelInfo(11L, "http-backup", root + "/backup", "sk-2", 2, 5000, true);
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "failover check")),
                64,
                0.2,
                false,
                null
        );

        UpstreamProxyClient.UpstreamCallResult res = client.invokeWithFailover(List.of(primary, backup), req, "req-fo-1");
        assertEquals("http-backup", res.channelName());
        assertTrue(res.response().usage().totalTokens() > 0, "Fallback usage estimator must populate usage when omitted");
    }
}
