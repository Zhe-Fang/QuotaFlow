package com.quotaflow.ledger;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.ledger.config.MdcRequestTraceFilter;
import com.quotaflow.ledger.controller.LedgerQueryController;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.ChannelCallback;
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

        Channel mockChannel = org.mockito.Mockito.mock(Channel.class);
        GetResponse r1 = new GetResponse(new Envelope(1L, false, "", ""), new AMQP.BasicProperties(), "{}".getBytes(), 1);
        GetResponse r2 = new GetResponse(new Envelope(2L, false, "", ""), new AMQP.BasicProperties(), "{}".getBytes(), 0);
        try {
            when(mockChannel.basicGet(QuotaFlowConstants.MQ_USAGE_DLQ, false)).thenReturn(r1, r2, null);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        when(rabbitTemplate.execute(any(ChannelCallback.class))).thenAnswer(inv -> {
            ChannelCallback<?> cb = inv.getArgument(0);
            return cb.doInRabbit(mockChannel);
        });

        LedgerQueryController.DlqReplayResult result = controller.replayDlq(10, "req-dlq-2").data();
        assertEquals(2, result.replayed());
        assertEquals(0L, result.remaining());
        try {
            verify(mockChannel).confirmSelect();
            verify(mockChannel, times(2)).basicPublish(
                    eq(QuotaFlowConstants.MQ_EVENTS_EXCHANGE),
                    eq(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY),
                    eq(true),
                    any(AMQP.BasicProperties.class),
                    any(byte[].class)
            );
            verify(mockChannel, times(2)).waitForConfirmsOrDie(5000L);
            verify(mockChannel).basicAck(1L, false);
            verify(mockChannel).basicAck(2L, false);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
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
