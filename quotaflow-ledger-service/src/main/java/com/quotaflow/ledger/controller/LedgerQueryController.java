package com.quotaflow.ledger.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import com.quotaflow.ledger.service.DlqReplayService;
import com.quotaflow.ledger.service.LedgerQueryService;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/ledger")
public class LedgerQueryController {

    private final LedgerQueryService queryService;
    private final DlqReplayService dlqReplayService;

    @Autowired
    public LedgerQueryController(LedgerQueryService queryService, DlqReplayService dlqReplayService) {
        this.queryService = queryService;
        this.dlqReplayService = dlqReplayService;
    }

    public LedgerQueryController(
            UsageLedgerRepository ledgerRepository,
            AlertRecordRepository alertRepository
    ) {
        this(new LedgerQueryService(ledgerRepository, alertRepository), new DlqReplayService(null, null));
    }

    public LedgerQueryController(
            UsageLedgerRepository ledgerRepository,
            AlertRecordRepository alertRepository,
            RabbitTemplate rabbitTemplate,
            AmqpAdmin amqpAdmin
    ) {
        this(new LedgerQueryService(ledgerRepository, alertRepository), new DlqReplayService(rabbitTemplate, amqpAdmin));
    }

    @GetMapping("/usage")
    public ApiResponse<List<UsageLedgerEntity>> recentUsage(
            @RequestParam(required = false) Long tenantId,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(queryService.recentUsage(tenantId, modelName, cursorId, limit), requestId);
    }

    @GetMapping("/usage/page")
    public ApiResponse<CursorPage> pagedUsage(
            @RequestParam(required = false) Long tenantId,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(queryService.pagedUsage(tenantId, modelName, cursorId, limit), requestId);
    }

    @GetMapping("/summary")
    public ApiResponse<UsageSummary> summary(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(queryService.summary(tenantId), requestId);
    }

    @GetMapping("/alerts")
    public ApiResponse<List<AlertRecordEntity>> recentAlerts(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(queryService.recentAlerts(tenantId), requestId);
    }

    @GetMapping("/breakdown")
    public ApiResponse<UsageBreakdown> breakdown(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(queryService.breakdown(tenantId), requestId);
    }

    @GetMapping("/dlq/stats")
    public ApiResponse<DlqStats> dlqStats(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(dlqReplayService.stats(), requestId);
    }

    @PostMapping("/dlq/replay")
    public ApiResponse<DlqReplayResult> replayDlq(
            @RequestParam(defaultValue = "20") int maxMessages,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(dlqReplayService.replay(maxMessages), requestId);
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
