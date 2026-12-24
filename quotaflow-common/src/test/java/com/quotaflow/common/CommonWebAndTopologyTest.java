package com.quotaflow.common;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.mq.QuotaFlowRabbitTopology;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.web.AbstractQuotaFlowExceptionHandler;
import com.quotaflow.common.web.MdcRequestTraceFilter;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CommonWebAndTopologyTest {

    @Test
    void withMaxTokensClearsMaxCompletionTokensToAvoidDualFieldPayload() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "deepseek-flash",
                List.of(new ChatCompletionRequest.Message("user", "hello")),
                null,
                0.0,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                512
        );
        ChatCompletionRequest enforced = req.withMaxTokens(1024);
        assertEquals(1024, enforced.maxTokens());
        assertNull(enforced.maxCompletionTokens());
    }

    @Test
    void mdcFilterPopulatesAndClearsContextEvenOnException() {
        MdcRequestTraceFilter filter = new MdcRequestTraceFilter();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-common-1");
        req.addHeader(QuotaFlowConstants.HEADER_TENANT_ID, "7");
        AtomicReference<String> seenReq = new AtomicReference<>();
        AtomicReference<String> seenTenant = new AtomicReference<>();

        assertThrows(IllegalStateException.class, () -> filter.doFilter(req, new MockHttpServletResponse(), (r, s) -> {
            seenReq.set(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID));
            seenTenant.set(MDC.get(QuotaFlowConstants.MDC_TENANT_ID));
            throw new IllegalStateException("boom");
        }));

        assertEquals("req-common-1", seenReq.get());
        assertEquals("7", seenTenant.get());
        assertNull(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID));
        assertNull(MDC.get(QuotaFlowConstants.MDC_TENANT_ID));
    }

    @Test
    void abstractExceptionHandlerCoversMalformedAndCommittedResponses() {
        AbstractQuotaFlowExceptionHandler handler = new AbstractQuotaFlowExceptionHandler() {
            @Override
            protected String serviceName() {
                return "test-service";
            }
        };
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-err");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        ResponseEntity<ApiResponse<Void>> bad = handler.handleMalformedRequest(new IllegalArgumentException("bad"), req, resp);
        assertEquals(400, bad.getStatusCode().value());
        assertEquals("req-err", bad.getBody().requestId());

        ResponseEntity<ApiResponse<Void>> qf = handler.handleQuotaFlow(
                new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "missing"), req, resp);
        assertEquals(404, qf.getStatusCode().value());

        ResponseEntity<ApiResponse<Void>> unexpected = handler.handleUnexpected(new RuntimeException("oops"), req, resp);
        assertEquals(500, unexpected.getStatusCode().value());

        MockHttpServletResponse committed = new MockHttpServletResponse();
        committed.setCommitted(true);
        assertNull(handler.handleQuotaFlow(new QuotaFlowException(ErrorCode.BAD_REQUEST, "x"), req, committed));
        assertNull(handler.handleMalformedRequest(new RuntimeException("x"), req, committed));
        assertNull(handler.handleUnexpected(new RuntimeException("x"), req, committed));
    }

    @Test
    void rabbitTopologyBuildsConsistentExchangesQueuesAndBindings() {
        TopicExchange events = QuotaFlowRabbitTopology.eventsExchange();
        DirectExchange dlq = QuotaFlowRabbitTopology.dlqExchange();
        Queue usageQueue = QuotaFlowRabbitTopology.usageSettledQueue();
        Queue usageDlq = QuotaFlowRabbitTopology.usageDlq();
        DirectExchange delayEx = QuotaFlowRabbitTopology.reserveDelayExchange();
        DirectExchange timeoutEx = QuotaFlowRabbitTopology.reserveTimeoutExchange();
        Queue delayQ = QuotaFlowRabbitTopology.reserveDelayQueue(180_000);
        Queue timeoutQ = QuotaFlowRabbitTopology.reserveTimeoutQueue();
        Queue timeoutDlq = QuotaFlowRabbitTopology.reserveTimeoutDlq();

        assertEquals(QuotaFlowConstants.MQ_EVENTS_EXCHANGE, events.getName());
        assertEquals(180_000, delayQ.getArguments().get("x-message-ttl"));
        assertNotNull(QuotaFlowRabbitTopology.usageSettledBinding(usageQueue, events));
        assertNotNull(QuotaFlowRabbitTopology.usageDlqBinding(usageDlq, dlq));
        assertNotNull(QuotaFlowRabbitTopology.reserveDelayBinding(delayQ, delayEx));
        assertNotNull(QuotaFlowRabbitTopology.reserveTimeoutBinding(timeoutQ, timeoutEx));
        assertNotNull(QuotaFlowRabbitTopology.reserveTimeoutDlqBinding(timeoutDlq, dlq));
    }
}
