# QuotaFlow Architecture & Request Lifecycle

This document describes the service boundaries, request lifecycle, concurrency controls, and persistence schemas of QuotaFlow.

---

## 1. Request Lifecycle (`POST /v1/chat/completions`)

```mermaid
sequenceDiagram
    actor C as Client (OpenAI SDK / AI Agent)
    participant G as Gateway (:8080)
    participant R as Redis 7.4
    participant T as Tenant Service (:8081)
    participant B as Billing Service (:8082)
    participant U as Upstream LLM (Primary/Backup)
    participant MQ as RabbitMQ 3.13
    participant L as Ledger Service (:8083)
    participant DB as MySQL 8.4 (3 Schemas)

    C->>G: POST /v1/chat/completions (Bearer qf_live_..., stream=false|true)
    G->>R: GET qf:apikey:{sha256}
    alt Cache Miss
        G->>T: POST /internal/apikeys/verify
        T->>DB: SELECT api_keys + tenants
        T->>R: SET qf:apikey:{sha256} (10m + jitter, or 60s __NULL__)
        T-->>G: ApiKeyVerifyResult
    end
    G->>R: EVAL rpm_sliding_window.lua (ZSET sliding window)
    alt Over RPM Limit
        G-->>C: 429 Too Many Requests + Retry-After: 60
    end
    G->>B: Strip untrusted headers; inject X-Tenant-Id / X-Api-Key-Id / X-Request-Id
    B->>R: SET NX EX qf:idem:{tenantId}:{key} (idempotency guard)
    B->>T: OpenFeign GET /internal/models/{model}/route
    B->>R: EVAL quota_reserve.lua (atomic balance pre-deduction)
    Note over B,R: On -2 (cold cache), Redisson RLock + TransactionTemplate hydrates from MySQL
    B->>MQ: Publish ReserveTimeoutEvent to TTL+DLX delay queue (60s)
    B->>U: Select healthy channels by priority (JSON or SSE with stream_options.include_usage)
    alt Upstream Channel Failure
        B->>R: INCR qf:channel:fail:{id} (3 failures in 60s -> 30s cooldown, failover to backup)
    end
    alt All Channels Failed
        B->>R: EVAL quota_rollback.lua (immediate idempotent refund)
        B-->>C: 502 Upstream Unavailable
    else Usage Received
        B->>R: EVAL quota_settle.lua (refund/charge delta atomically)
        B->>DB: INSERT billing_outbox (status=PENDING)
        B->>MQ: Publish UsageSettledEvent (exponential-backoff @Scheduled retry on failure)
        B-->>C: 200 OK (OpenAI JSON or text/event-stream + metering headers)
    end
    MQ->>L: Deliver UsageSettledEvent
    L->>R: SET NX qf:ledger:dedup:{requestId} (Layer 1 dedup)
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
- Shared OpenAI request/response DTOs, `UsageSettledEvent`, `ReserveTimeoutEvent`, and `TenantLedgerTotals`.

### `quotaflow-gateway` (`:8080`)
- **`ApiKeyAuthAndRateLimitFilter`** (`GlobalFilter`, `order = -100`):
  - Enforces constant-time `X-Admin-Token` authentication (`MessageDigest.isEqual`) on `/api/**`.
  - Validates Bearer API keys on `/v1/**` via **L1 Caffeine (jittered TTL) → L2 Reactive Redis → L3 `quotaflow-tenant-service`**, with **Redis Pub/Sub (`qf:pubsub:apikey:invalidate`)** sub-second cross-replica L1 eviction on key revocation.
  - Strips client-supplied `X-Tenant-Id` / `X-Api-Key-Id` / `X-Tpm-Limit` headers before injecting verified identity headers.
- **Dual-Dimension Rate Limiting**:
  - `lua/rpm_sliding_window.lua`: Atomic Redis `ZSET` 60-second sliding-window RPM limiter.
  - `lua/tpm_token_bucket.lua`: Atomic O(1) Redis Hash token-bucket TPM limiter using zero-copy `Content-Length` estimation at admission, paired with post-settlement `completion_tokens` deduction in `billing-service`.

### `quotaflow-tenant-service` (`:8081`, schema `quotaflow_tenant`)
- Manages tenants, SHA-256 hashed API keys (with per-key `rpm_limit` & `tpm_limit`, Flyway V4), model pricing, and prioritized upstream channels on **Java 21 Virtual Threads**.
- Implements Cache Aside with jittered TTL (`10m + 0..60s`), `60s` `__NULL__` anti-penetration sentinels, Redis L2 eviction + **Pub/Sub broadcast** on key disable/create, and exposes OpenAI-compatible `GET /v1/models`.

### `quotaflow-billing-service` (`:8082`, schema `quotaflow_billing`)
- **Java 21 Virtual Threads** (`spring.threads.virtual.enabled=true`) + shared virtual-thread-backed `HttpClient` pool for high-concurrency long-lived SSE streams.
- **Atomic Redis Lua Scripts** (`src/main/resources/lua/`):
  - `quota_reserve.lua` / `quota_settle.lua` / `quota_rollback.lua` + `tpm_token_bucket.lua` (`POST_DEDUCT` stage-2 completion token accounting).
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
- **`ReserveTimeoutConsumer`**: Consumes expired messages from the 60s TTL+DLX delay queue and runs `quota_rollback.lua` to release orphaned reservations.
- **Keyset Cursor Pagination** (`V2__add_ledger_cursor_indexes.sql` + `LedgerQueryController`): Uses `(tenant_id, id DESC)` and `(tenant_id, model_name, id DESC)` composite indexes with `WHERE id < :cursorId ORDER BY id DESC LIMIT (limit + 1)` to avoid deep `OFFSET` scans and `COUNT(*)` overhead.

---

## 3. Database-per-Service Isolation (Flyway + `ddl-auto: validate`)

| Schema | Owner Service | Tables | Key Indexes & Constraints |
| :--- | :--- | :--- | :--- |
| `quotaflow_tenant` | `quotaflow-tenant-service` | `tenants`, `api_keys`, `model_pricing`, `upstream_channels` | `api_keys.key_hash UNIQUE`, `model_pricing.model_name UNIQUE` |
| `quotaflow_billing` | `quotaflow-billing-service` | `tenant_wallets`, `wallet_topups`, `billing_outbox` | `wallet_topups.topup_ref UNIQUE`, `billing_outbox.request_id UNIQUE` |
| `quotaflow_ledger` | `quotaflow-ledger-service` | `usage_ledger`, `alert_records` | `usage_ledger.request_id UNIQUE`, `idx_usage_ledger_tenant_id (tenant_id, id DESC)` |
