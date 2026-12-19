package com.quotaflow.ledger;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.ledger.config.MdcRequestTraceFilter;
import com.quotaflow.ledger.controller.LedgerQueryController;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.domain.PageRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LedgerControllerAndDlqTest {

    @Mock
    private UsageLedgerRepository ledgerRepository;
    @Mock
    private AlertRecordRepository alertRepository;
    @Mock
    private RabbitTemplate rabbitTemplate;
    @Mock
    private AmqpAdmin amqpAdmin;

    private LedgerQueryController controller;

    @BeforeEach
    void setUp() {
        controller = new LedgerQueryController(ledgerRepository, alertRepository, rabbitTemplate, amqpAdmin);
    }

    @Test
    void returnsAggregatedSummaryAndModelChannelBreakdown() {
        when(ledgerRepository.aggregateSummary(1L))
                .thenReturn(Collections.singletonList(new Object[]{12L, 4500L, 980L, 64.5}));
        ApiResponse<LedgerQueryController.UsageSummary> sum = controller.summary(1L, "req-sum");
        assertEquals(12L, sum.data().totalRequests());
        assertEquals(4500L, sum.data().totalTokens());
        assertEquals(980L, sum.data().totalCostMicroUsd());

        when(ledgerRepository.breakdownByModel(1L))
                .thenReturn(Collections.singletonList(new Object[]{"deepseek-flash", 8L, 3000L, 600L, 52.0}));
        when(ledgerRepository.breakdownByChannel(1L))
                .thenReturn(Collections.singletonList(new Object[]{"deepseek-live", 8L, 3000L, 600L, 52.0}));
        ApiResponse<LedgerQueryController.UsageBreakdown> bd = controller.breakdown(1L, "req-bd");
        assertEquals("deepseek-flash", bd.data().byModel().get(0).name());
        assertEquals("deepseek-live", bd.data().byChannel().get(0).name());
    }

    @Test
    void clampsLimitOnRecentUsageAndQueriesAlertsByTenant() {
        UsageLedgerEntity row = new UsageLedgerEntity();
        row.setRequestId("req-u1");
        when(ledgerRepository.findCursorPage(eq(1L), eq("gpt-6.1-sol"), eq(null), eq(PageRequest.of(0, 100))))
                .thenReturn(List.of(row));

        ApiResponse<List<UsageLedgerEntity>> usage = controller.recentUsage(1L, " gpt-6.1-sol ", null, 500, "req-q1");
        assertEquals(1, usage.data().size());

        AlertRecordEntity alert = new AlertRecordEntity();
        alert.setAlertType("LOW_BALANCE");
        when(alertRepository.findTop30ByTenantIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(alert));
        assertEquals(1, controller.recentAlerts(1L, "req-a1").data().size());
    }

    @Test
    void reportsDlqStatsAndReplaysAvailableMessagesUntilEmpty() {
        Properties propsBefore = new Properties();
        propsBefore.put("QUEUE_MESSAGE_COUNT", 2);
        Properties propsAfter = new Properties();
        propsAfter.put("QUEUE_MESSAGE_COUNT", 0);
        when(amqpAdmin.getQueueProperties(QuotaFlowConstants.MQ_USAGE_DLQ)).thenReturn(propsBefore, propsAfter);

        assertEquals(2L, controller.dlqStats("req-dlq-1").data().deadLetterCount());

        Message m1 = new Message("{}".getBytes());
        Message m2 = new Message("{}".getBytes());
        when(rabbitTemplate.receive(QuotaFlowConstants.MQ_USAGE_DLQ, 200)).thenReturn(m1, m2, null);

        LedgerQueryController.DlqReplayResult result = controller.replayDlq(10, "req-dlq-2").data();
        assertEquals(2, result.replayed());
        assertEquals(0L, result.remaining());
        verify(rabbitTemplate, times(2)).send(
                eq(QuotaFlowConstants.MQ_EVENTS_EXCHANGE),
                eq(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY),
                any(Message.class)
        );
    }

    @Test
    void mdcFilterBindsAndClearsTraceContextInLedgerService() throws Exception {
        MdcRequestTraceFilter filter = new MdcRequestTraceFilter();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-led-mdc");
        req.addHeader(QuotaFlowConstants.HEADER_TENANT_ID, "5");
        AtomicReference<String> seen = new AtomicReference<>();

        filter.doFilter(req, new MockHttpServletResponse(), (r, s) -> seen.set(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID)));
        assertEquals("req-led-mdc", seen.get());
        assertNull(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID));
    }
}
