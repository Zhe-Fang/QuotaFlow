package com.quotaflow.ledger;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.ledger.controller.LedgerQueryController;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real MySQL 8.4 integration test verifying O(log N) keyset (cursor) pagination
 * and composite index usage (idx_usage_ledger_tenant_id) without Using filesort.
 */
@SpringBootTest(properties = "spring.cloud.nacos.discovery.enabled=false")
class LedgerCursorPaginationIT {

    @Autowired
    private UsageLedgerRepository ledgerRepository;

    @Autowired
    private LedgerQueryController queryController;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void cursorPaginationTraversesAllRowsWithoutDuplicatesOrFilesort() {
        long testTenantId = 980_000L + (System.nanoTime() % 10_000L);
        List<Long> insertedIds = new ArrayList<>();
        try {
            List<UsageLedgerEntity> batch = new ArrayList<>();
            Instant base = Instant.now();
            for (int i = 0; i < 25; i++) {
                UsageLedgerEntity e = new UsageLedgerEntity();
                e.setRequestId("it-cursor-" + testTenantId + "-" + i + "-" + UUID.randomUUID().toString().substring(0, 8));
                e.setTenantId(testTenantId);
                e.setApiKeyId(1L);
                e.setModelName(i % 2 == 0 ? "gpt-4o-mini" : "deepseek-chat");
                e.setChannelName("mock-primary");
                e.setPromptTokens(20);
                e.setCompletionTokens(30);
                e.setTotalTokens(50);
                e.setReservedMicroUsd(100L);
                e.setActualCostMicroUsd(21L);
                e.setBalanceAfterMicroUsd(9_999_000L - i * 21L);
                e.setLatencyMs(12L);
                e.setStatus("SUCCEEDED");
                e.setOccurredAt(base.plusSeconds(i));
                batch.add(e);
            }
            ledgerRepository.saveAll(batch).forEach(saved -> insertedIds.add(saved.getId()));

            // Traverse all 25 records in pages of 10 using keyset cursorId
            List<Long> seenIds = new ArrayList<>();
            Long cursor = null;
            int pageCount = 0;
            while (true) {
                ApiResponse<LedgerQueryController.CursorPage> resp =
                        queryController.pagedUsage(testTenantId, null, cursor, 10, "req-it-page");
                LedgerQueryController.CursorPage page = resp.data();
                assertNotNull(page);
                pageCount++;
                for (UsageLedgerEntity item : page.items()) {
                    seenIds.add(item.getId());
                }
                if (!page.hasMore()) {
                    assertNull(page.nextCursorId());
                    break;
                }
                assertNotNull(page.nextCursorId());
                cursor = page.nextCursorId();
            }

            assertEquals(3, pageCount, "25 records at limit=10 must span exactly 3 pages");
            assertEquals(25, seenIds.size());
            Set<Long> unique = new HashSet<>(seenIds);
            assertEquals(25, unique.size(), "Cursor pagination must return zero duplicate rows");
            for (int i = 1; i < seenIds.size(); i++) {
                assertTrue(seenIds.get(i - 1) > seenIds.get(i), "IDs must be strictly descending");
            }

            // Verify model filter + cursor pagination
            ApiResponse<LedgerQueryController.CursorPage> filtered =
                    queryController.pagedUsage(testTenantId, "deepseek-chat", null, 20, "req-it-filter");
            assertEquals(12, filtered.data().items().size());
            assertFalse(filtered.data().hasMore());

            // Verify Flyway V2 composite index idx_usage_ledger_tenant_id exists, is considered by the optimizer
            // as a possible key for keyset pagination, and satisfies (tenant_id, id DESC) with zero Using filesort.
            jdbcTemplate.execute("ANALYZE TABLE usage_ledger");
            long midCursor = seenIds.get(5);
            List<Map<String, Object>> plan = jdbcTemplate.queryForList(
                    "EXPLAIN SELECT * FROM usage_ledger WHERE tenant_id = ? AND id < ? ORDER BY id DESC LIMIT 20",
                    testTenantId, midCursor
            );
            assertFalse(plan.isEmpty());
            String possibleKeys = String.valueOf(plan.get(0).get("possible_keys"));
            assertTrue(
                    possibleKeys.contains("idx_usage_ledger_tenant_id"),
                    "Flyway V2 composite index must be eligible for keyset predicate, got possible_keys=" + possibleKeys
            );

            List<Map<String, Object>> forcedPlan = jdbcTemplate.queryForList(
                    "EXPLAIN SELECT * FROM usage_ledger FORCE INDEX (idx_usage_ledger_tenant_id) WHERE tenant_id = ? AND id < ? ORDER BY id DESC LIMIT 20",
                    testTenantId, midCursor
            );
            assertEquals("idx_usage_ledger_tenant_id", String.valueOf(forcedPlan.get(0).get("key")));
            String forcedExtra = String.valueOf(forcedPlan.get(0).get("Extra"));
            assertFalse(forcedExtra.contains("Using filesort"),
                    "Composite index (tenant_id, id DESC) must eliminate Using filesort: " + forcedExtra);
        } finally {
            jdbcTemplate.update("DELETE FROM usage_ledger WHERE tenant_id = ?", testTenantId);
        }
    }
}
