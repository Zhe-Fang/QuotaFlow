# QuotaFlow Architecture & Request Lifecycle

This document describes the service boundaries, request lifecycle, concurrency controls, and persistence schemas of QuotaFlow. For trade-off rationales and load-test bottleneck analysis, see [docs/design-decisions.md](design-decisions.md). For the full HTTP API contract, see [docs/openapi.yaml](openapi.yaml).

---

## 1. Request Lifecycle (`POST /v1/chat/completions`)

```mermaid
sequenceDiagram
    actor C as Client (OpenAI SDK / AI Agent)
    participant G as Gateway (:8080)
    participant L1 as Caffeine L1 (Gateway)
    participant R as Redis 7.4
    participant T as Tenant Service (:8081)
    participant B as Billing Service (:8082)
    participant U as Upstream LLM (Primary/Backup)
    participant MQ as RabbitMQ 3.13
    participant L as Ledger Service (:8083)
    participant DB as MySQL 8.4 (3 Schemas)

    C->>G: POST /v1/chat/completions (Bearer qf_live_..., stream=false|true)
    G->>L1: Lookup API key hash (jittered TTL)
    alt L1 Miss
        G->>R: GET qf:apikey:{sha256}
        alt L2 Miss
            G->>T: POST /internal/apikeys/verify
            T->>DB: SELECT api_keys + tenants
            T->>R: SET qf:apikey:{sha256} (10m + jitter, or 60s __NULL__)
            T-->>G: ApiKeyVerifyResult
        end
        G->>L1: Populate local L1 entry (evicted via Pub/Sub on revoke)
    end
    G->>R: EVAL rpm_sliding_window.lua (ZSET 60s sliding window)
    alt Over RPM Limit
        G-->>C: 429 Too Many Requests + Retry-After: 60
    end
    G->>R: EVAL tpm_token_bucket.lua (O(1) CHECK via Content-Length estimate)
    alt Over TPM Limit
        G-->>C: 429 Too Many Requests + Retry-After: 10
    end
    G->>B: Strip untrusted headers; inject X-Tenant-Id / X-Api-Key-Id / X-Tpm-Limit / X-Request-Id
    B->>R: SET NX EX qf:idem:{tenantId}:{key} (idempotency guard)
    B->>T: ModelRouteCacheService (L1 Caffeine 30s + Pub/Sub) -> miss: OpenFeign GET /internal/models/route
    B->>R: EVAL quota_reserve.lua (atomic balance pre-deduction)
    Note over B,R: On -2 (cold cache), Redisson RLock + TransactionTemplate hydrates from MySQL minus active holds
    B->>MQ: Publish ReserveTimeoutEvent to TTL+DLX delay queue (180s)
    B->>U: 3-state circuit breaker (CLOSED/OPEN/HALF_OPEN SET NX probe) + failover
    alt Pre-first-byte failure on all channels
        B->>R: EVAL quota_rollback.lua (immediate idempotent refund)
        B-->>C: 502 Upstream Unavailable
    else Mid-stream client disconnect (SSE)
        B->>R: EVAL quota_settle.lua (PARTIAL settlement for delivered tokens)
    else Usage received (JSON or SSE stream_options.include_usage)
        B->>R: EVAL quota_settle.lua (refund/charge delta atomically)
        B->>R: EVAL tpm_token_bucket.lua (POST_DEDUCT completion tokens)
        B->>DB: INSERT billing_outbox (status=PENDING)
        B-->>C: 200 OK (OpenAI JSON or text/event-stream + metering headers)
    end
    Note over B,MQ: 2-phase SKIP LOCKED Outbox Relay claims PROCESSING lease & publishes with Broker Confirm
    MQ->>L: Deliver UsageSettledEvent (Manual ACK + DLQ)
    L->>R: SET NX qf:ledger:dedup:{requestId} (Layer 1 dedup; cleared on transient DB error)
    L->>DB: INSERT usage_ledger (uk_request_id Layer 2 dedup)
    opt Balance <= Alert Threshold
        L->>R: SET NX EX qf:alert:cooldown:{tenantId} (300s cooldown)
        L->>DB: INSERT alert_records
    end
    L->>MQ: basicAck (non-recoverable errors -> basicNack requeue=false -> DLQ)
```

---

## 2. Service Responsibilities

### `quotaflow-common`
- **`MicroUsd`**: Integer micro-USD arithmetic (`1 USD = 1,000,000 microUSD`) with `ceilDiv` token pricing to avoid floating-point drift.
- **`ApiKeyHashUtil`**: `qf_live_` key generation and SHA-256 hex hashing (plaintext keys are never persisted).
- **Shared Redis Lua scripts** (`src/main/resources/lua/`): single source of truth for `quota_rollback.lua` (parameterized `targetStatus`) and `tpm_token_bucket.lua`.
- Shared OpenAI request/response DTOs, `UsageSettledEvent`, `ReserveTimeoutEvent`, and `TenantLedgerTotals`.

### `quotaflow-gateway` (`:8080`)
- **`ActuatorSecurityWebFilter`** (`WebFilter`, `HIGHEST_PRECEDENCE + 10`): Allows `/actuator/health` publicly for probes while requiring constant-time `X-Admin-Token` or `Authorization: Bearer <adminToken>` on all other local `/actuator/**` endpoints (e.g., `/actuator/prometheus`).
- **`ApiKeyAuthAndRateLimitFilter`** (`GlobalFilter`, `order = -100`):
  - Enforces constant-time `X-Admin-Token` authentication (`MessageDigest.isEqual`) on `/api/**`.
  - Validates Bearer API keys on `/v1/**` via **L1 Caffeine (jittered TTL) → L2 Reactive Redis → L3 `quotaflow-tenant-service`**, with **Redis Pub/Sub (`qf:pubsub:apikey:invalidate`)** sub-second cross-replica L1 eviction on key revocation.
  - Strips client-supplied `X-Tenant-Id` / `X-Api-Key-Id` / `X-Tpm-Limit` headers before injecting verified identity headers.
- **Dual-Dimension Rate Limiting**:
  - `lua/rpm_sliding_window.lua`: Atomic Redis `ZSET` 60-second sliding-window RPM limiter.
  - `lua/tpm_token_bucket.lua` (from `quotaflow-common`): Atomic O(1) Redis Hash token-bucket TPM limiter using zero-copy `Content-Length` estimation at admission, paired with post-settlement `completion_tokens` deduction in `billing-service`.

### `quotaflow-tenant-service` (`:8081`, schema `quotaflow_tenant`)
- Manages tenants, SHA-256 hashed API keys (with per-key `rpm_limit` & `tpm_limit`, Flyway V4), model pricing, and prioritized upstream channels on **Java 21 Virtual Threads**.
- Implements Cache Aside with jittered TTL (`10m + 0..60s`), `60s` `__NULL__` anti-penetration sentinels, Redis L2 eviction + **Pub/Sub broadcast** on key disable/create, and exposes OpenAI-compatible `GET /v1/models`.

### `quotaflow-billing-service` (`:8082`, schema `quotaflow_billing`)
- **Java 21 Virtual Threads** (`spring.threads.virtual.enabled=true`) + shared virtual-thread-backed `HttpClient` pool for high-concurrency long-lived SSE streams.
- **Atomic Redis Lua Scripts**: `quota_reserve.lua` and `quota_settle.lua` (local) plus shared `quota_rollback.lua` and `tpm_token_bucket.lua` (`POST_DEDUCT` stage-2 completion token accounting) from `quotaflow-common`.
- **SSE Anti-Free-Ride Partial Billing**: `UpstreamProxyClient` distinguishes pre-first-byte upstream failures (failover / full rollback) from mid-stream client aborts (`ClientDisconnectDuringStreamException` → `PARTIAL` settlement of delivered tokens without falsely penalizing the upstream circuit breaker).
- **`WalletService` & `WalletReconciliationService`**:
  - Wraps programmatic `TransactionTemplate` strictly inside Redisson `RLock` (`qf:lock:balance:{tenantId}`) so MySQL commits before Redis updates and lock release.
  - Runs `@Scheduled` checkpointing of drifted Redis balances to MySQL, plus deterministic OpenFeign reconciliation (`expected = totalTopup - ledgerTotalCost`) with optional `autoRepair=true`.
- **`ChannelHealthTracker`**:
  - Distributed Redis 3-state circuit breaker (`CLOSED → OPEN → HALF_OPEN`) with exponential backoff cooldown (`30s → 60s → 120s → 240s → 300s`) and atomic `SET NX EX` single-probe lease to prevent recovery thundering herds.
- **`BillingOutboxRelayService`**:
  - 2-phase Claim-then-Publish using `FORCE INDEX (idx_outbox_status_retry)` + `SELECT ... FOR UPDATE SKIP LOCKED` matching `(status, next_retry_at, id)` order (zero `Using filesort` lock amplification), stamping 30s `PROCESSING` leases before releasing DB locks for RabbitMQ I/O.
- **Observability**: `MdcRequestTraceFilter` + `FeignMdcTraceInterceptor` + AMQP header propagation + `BillingMetrics` exposed at `/actuator/prometheus`.

### `quotaflow-ledger-service` (`:8083`, schema `quotaflow_ledger`)
- **`UsageLedgerConsumer`**: Manual ACK, Redis `SET NX` (rolled back on transient DB write failure so DLQ replay never drops valid events) + MySQL `uk_request_id` dual idempotency, 300s low-balance alert cooldown, MDC trace binding, and DLQ routing (`quotaflow.usage.dlq`).
- **DLQ Operations** (`LedgerQueryController`): `GET /api/ledger/dlq/stats` and `POST /api/ledger/dlq/replay?maxMessages=20` for safe dead-letter inspection and replay.
- **`ReserveTimeoutConsumer`**: Consumes expired messages from the **180s** TTL+DLX delay queue and runs shared `quota_rollback.lua` (with `targetStatus = "ROLLED_BACK_TIMEOUT"`) to release orphaned reservations.
- **Keyset Cursor Pagination** (`V2__add_ledger_cursor_indexes.sql` + `LedgerQueryController`): Uses `(tenant_id, id DESC)` and `(tenant_id, model_name, id DESC)` composite indexes with `WHERE id < :cursorId ORDER BY id DESC LIMIT (limit + 1)` to avoid deep `OFFSET` scans and `COUNT(*)` overhead.

---

## 3. Database-per-Service Isolation (Flyway + `ddl-auto: validate`)

| Schema | Owner Service | Tables | Key Indexes & Constraints |
| :--- | :--- | :--- | :--- |
| `quotaflow_tenant` | `quotaflow-tenant-service` | `tenants`, `api_keys`, `model_pricing`, `upstream_channels` | `api_keys.key_hash UNIQUE`, `model_pricing.model_name UNIQUE` |
| `quotaflow_billing` | `quotaflow-billing-service` | `tenant_wallets`, `wallet_topups`, `billing_outbox` | `wallet_topups.topup_ref UNIQUE`, `billing_outbox.request_id UNIQUE` |
| `quotaflow_ledger` | `quotaflow-ledger-service` | `usage_ledger`, `alert_records` | `usage_ledger.request_id UNIQUE`, `idx_usage_ledger_tenant_id (tenant_id, id DESC)` |
