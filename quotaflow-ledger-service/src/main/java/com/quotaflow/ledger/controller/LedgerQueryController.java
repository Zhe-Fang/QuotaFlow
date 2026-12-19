package com.quotaflow.ledger.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import com.rabbitmq.client.GetResponse;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Properties;

@RestController
@RequestMapping("/api/ledger")
public class LedgerQueryController {

    private final UsageLedgerRepository ledgerRepository;
    private final AlertRecordRepository alertRepository;
    private final RabbitTemplate rabbitTemplate;
    private final AmqpAdmin amqpAdmin;

    public LedgerQueryController(
            UsageLedgerRepository ledgerRepository,
            AlertRecordRepository alertRepository
    ) {
        this(ledgerRepository, alertRepository, null, null);
    }

    @Autowired
    public LedgerQueryController(
            UsageLedgerRepository ledgerRepository,
            AlertRecordRepository alertRepository,
            RabbitTemplate rabbitTemplate,
            AmqpAdmin amqpAdmin
    ) {
        this.ledgerRepository = ledgerRepository;
        this.alertRepository = alertRepository;
        this.rabbitTemplate = rabbitTemplate;
        this.amqpAdmin = amqpAdmin;
    }

    @GetMapping("/usage")
    public ApiResponse<List<UsageLedgerEntity>> recentUsage(
            @RequestParam(required = false) Long tenantId,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String normalizedModel = (modelName == null || modelName.isBlank()) ? null : modelName.trim();
        List<UsageLedgerEntity> rows = ledgerRepository.findCursorPage(
                tenantId, normalizedModel, cursorId, PageRequest.of(0, safeLimit));
        return ApiResponse.ok(rows, requestId);
    }

    /**
     * Keyset (cursor) paginated ledger endpoint: fetches limit+1 rows to determine hasMore
     * without running an expensive COUNT(*) or deep OFFSET scan.
     */
    @GetMapping("/usage/page")
    public ApiResponse<CursorPage> pagedUsage(
            @RequestParam(required = false) Long tenantId,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String normalizedModel = (modelName == null || modelName.isBlank()) ? null : modelName.trim();
        List<UsageLedgerEntity> fetched = ledgerRepository.findCursorPage(
                tenantId, normalizedModel, cursorId, PageRequest.of(0, safeLimit + 1));
        boolean hasMore = fetched.size() > safeLimit;
        List<UsageLedgerEntity> items = hasMore ? fetched.subList(0, safeLimit) : fetched;
        Long nextCursorId = (hasMore && !items.isEmpty()) ? items.get(items.size() - 1).getId() : null;
        return ApiResponse.ok(new CursorPage(items, nextCursorId, hasMore, safeLimit), requestId);
    }

    @GetMapping("/summary")
    public ApiResponse<UsageSummary> summary(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        List<Object[]> rows = ledgerRepository.aggregateSummary(tenantId);
        Object[] row = rows.isEmpty() ? new Object[]{0L, 0L, 0L, 0.0} : rows.get(0);
        long totalRequests = ((Number) row[0]).longValue();
        long totalTokens = ((Number) row[1]).longValue();
        long totalCostMicroUsd = ((Number) row[2]).longValue();
        double avgLatencyMs = ((Number) row[3]).doubleValue();
        return ApiResponse.ok(new UsageSummary(totalRequests, totalTokens, totalCostMicroUsd, avgLatencyMs), requestId);
    }

    @GetMapping("/alerts")
    public ApiResponse<List<AlertRecordEntity>> recentAlerts(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        List<AlertRecordEntity> alerts = (tenantId == null)
                ? alertRepository.findTop30ByOrderByCreatedAtDesc()
                : alertRepository.findTop30ByTenantIdOrderByCreatedAtDesc(tenantId);
        return ApiResponse.ok(alerts, requestId);
    }

    @GetMapping("/breakdown")
    public ApiResponse<UsageBreakdown> breakdown(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        List<BreakdownItem> byModel = ledgerRepository.breakdownByModel(tenantId).stream()
                .map(r -> new BreakdownItem(
                        String.valueOf(r[0]),
                        ((Number) r[1]).longValue(),
                        ((Number) r[2]).longValue(),
                        ((Number) r[3]).longValue(),
                        ((Number) r[4]).doubleValue()
                ))
                .toList();
        List<BreakdownItem> byChannel = ledgerRepository.breakdownByChannel(tenantId).stream()
                .map(r -> new BreakdownItem(
                        String.valueOf(r[0]),
                        ((Number) r[1]).longValue(),
                        ((Number) r[2]).longValue(),
                        ((Number) r[3]).longValue(),
                        ((Number) r[4]).doubleValue()
                ))
                .toList();
        return ApiResponse.ok(new UsageBreakdown(byModel, byChannel), requestId);
    }

    @GetMapping("/dlq/stats")
    public ApiResponse<DlqStats> dlqStats(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        long count = getDlqMessageCount();
        return ApiResponse.ok(new DlqStats(QuotaFlowConstants.MQ_USAGE_DLQ, count), requestId);
    }

    /**
     * Safely replays dead-lettered usage events back into the primary events exchange.
     * Uses manual basicGet (autoAck=false) + publisher confirms before basicAck so no DLQ message is lost on broker failure.
     */
    @PostMapping("/dlq/replay")
    public ApiResponse<DlqReplayResult> replayDlq(
            @RequestParam(defaultValue = "20") int maxMessages,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        if (rabbitTemplate == null) {
            return ApiResponse.ok(new DlqReplayResult(0, 0), requestId);
        }
        int safeMax = Math.max(1, Math.min(maxMessages, 100));
        Integer replayedCount = rabbitTemplate.execute(channel -> {
            channel.confirmSelect();
            int count = 0;
            for (int i = 0; i < safeMax; i++) {
                GetResponse resp = channel.basicGet(QuotaFlowConstants.MQ_USAGE_DLQ, false);
                if (resp == null) {
                    break;
                }
                long tag = resp.getEnvelope().getDeliveryTag();
                try {
                    channel.basicPublish(
                            QuotaFlowConstants.MQ_EVENTS_EXCHANGE,
                            QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY,
                            true,
                            resp.getProps(),
                            resp.getBody()
                    );
                    channel.waitForConfirmsOrDie(5000L);
                    channel.basicAck(tag, false);
                    count++;
                } catch (Exception ex) {
                    channel.basicNack(tag, false, true);
                    throw ex;
                }
            }
            return count;
        });
        int replayed = replayedCount == null ? 0 : replayedCount;
        return ApiResponse.ok(new DlqReplayResult(replayed, getDlqMessageCount()), requestId);
    }

    private long getDlqMessageCount() {
        if (amqpAdmin == null) {
            return 0L;
        }
        Properties props = amqpAdmin.getQueueProperties(QuotaFlowConstants.MQ_USAGE_DLQ);
        if (props == null) {
            return 0L;
        }
        Object count = props.get("QUEUE_MESSAGE_COUNT");
        return count instanceof Number n ? n.longValue() : 0L;
    }

    public record DlqStats(String queueName, long deadLetterCount) {}

    public record DlqReplayResult(int replayed, long remaining) {}

    public record UsageSummary(
            long totalRequests,
            long totalTokens,
            long totalCostMicroUsd,
            double avgLatencyMs
    ) {}

    public record BreakdownItem(
            String name,
            long requests,
            long totalTokens,
            long totalCostMicroUsd,
            double avgLatencyMs
    ) {}

    public record UsageBreakdown(
            List<BreakdownItem> byModel,
            List<BreakdownItem> byChannel
    ) {}

    public record CursorPage(
            List<UsageLedgerEntity> items,
            Long nextCursorId,
            boolean hasMore,
            int limit
    ) {}
}
