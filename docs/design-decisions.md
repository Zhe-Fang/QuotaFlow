# Architecture Decision Records (ADR) & Bottleneck Analysis

This document captures the key engineering trade-offs behind QuotaFlow and an honest bottleneck analysis of the single-host load test.

---

## ADR-001: Atomic Redis Lua Two-Phase Billing vs. Distributed Locks (`RLock`)

- **Context**: Every `POST /v1/chat/completions` request must pre-deduct worst-case budget before hitting an upstream LLM, then settle actual usage (or roll back on failure) under high concurrency without ever going negative.
- **Decision**: Execute `quota_reserve.lua`, `quota_settle.lua`, and `quota_rollback.lua` atomically inside Redis's single-threaded event loop; reserve `Redisson RLock` only for cold-cache hydration, top-ups, and wallet reconciliation.
- **Why not Redisson locks on the hot path?** Lock acquisition + renewal + DB round-trip + release adds multiple network RTTs, contention tail latency, and deadlock/lease-expiry complexity on every inference request. Redis Lua completes check-and-deduct in **1 RTT** with strict atomicity and idempotency keys (`qf:reserve:{requestId}`).
- **Trade-off**: Redis holds hot balance state, mitigated by AOF persistence, scheduled MySQL checkpointing, cold-cache hydration summing genuinely active reservations (preventing double-credit), and deterministic OpenFeign ledger reconciliation.
- **Exact Overdraft Boundary (`quota_settle.lua`)**: Concurrent `reserve` enforces **zero-overdraw admission** (requests are rejected with `402` once available balance is exhausted). At settlement time, however, `quota_settle.lua` intentionally allows bounded post-settlement debt in two cases:
  1. When real upstream token cost exceeds the conservative pre-deducted estimate (`actual > reserved`);
  2. When a slow upstream call completes after the 180s `ROLLED_BACK_TIMEOUT` guard (`SETTLED_LATE` compensatory `DECRBY`).
  This avoids silently writing off real upstream token spend and keeps hot wallets aligned with `usage_ledger`, while blocking subsequent new requests at reserve time until topped up.

## ADR-002: Integer `long` Micro-USD vs. `BigDecimal` / `double`

- **Context**: Token pricing operates at sub-cent granularity (e.g., `$0.15 / 1M` tokens = `150 microUSD / 1K` tokens).
- **Decision**: Standardize monetary values across Java, SQL (`BIGINT`), Redis Lua, and JSON contracts as signed integer `long` micro-USD (`1 USD = 1,000,000 microUSD`) using `ceilDiv` in `MicroUsd`.
- **Why**: Eliminates IEEE-754 floating-point drift, maps natively to Redis `INCRBY` integer operations (which reject decimals), avoids `BigDecimal` heap allocation on hot paths, and supports up to `±9.22 × 10¹² USD` without overflow.

## ADR-003: Transactional Outbox (`FOR UPDATE SKIP LOCKED`) vs. 2PC / RocketMQ Transaction Messages

- **Context**: Settled usage must eventually appear in `quotaflow_ledger.usage_ledger` (separate MySQL schema/service) without losing events or blocking RabbitMQ I/O inside DB transactions.
- **Decision**: Write `billing_outbox` (`status=PENDING`) in the billing database, then relay asynchronously via a 2-phase Claim (`FORCE INDEX (idx_outbox_status_retry)` + `FOR UPDATE SKIP LOCKED` with a 30s `PROCESSING` lease) before publishing to RabbitMQ with Publisher Confirms and manual-ACK dual-idempotent consumption.
- **Why**: Works across standard RabbitMQ + MySQL 8.4 without introducing XA/2PC locks or a separate broker vendor lock-in; matching the index order `(status, next_retry_at, id)` eliminates `Using filesort` lock amplification across multiple billing replicas.

## ADR-004: SSE Pre-First-Byte Failover vs. Mid-Stream `PARTIAL` Settlement

- **Context**: When streaming (`stream=true`), a client disconnecting after receiving 2,000 tokens should not trigger a 100% refund ("free-riding") or falsely trip the upstream channel's circuit breaker.
- **Decision**: `UpstreamProxyClient` distinguishes pre-first-byte upstream failures (eligible for backup failover and full rollback) from mid-stream client disconnects (`ClientDisconnectDuringStreamException` → settle delivered tokens with status `PARTIAL` and do not penalize channel health) and mid-stream upstream aborts (`MidStreamUpstreamAbortException`).
- **Concurrency model**: Java 21 Virtual Threads isolate long-lived streaming calls without exhausting a fixed 200-thread servlet pool.

## ADR-005: Two-Tier API Key Cache (Caffeine L1 + Redis L2) with Pub/Sub Eviction

- **Context**: Checking Redis on every `/v1/**` request adds unnecessary network pressure for hot API keys, while a pure local cache risks stale revoked keys across gateway replicas.
- **Decision**: Gateway checks Caffeine L1 (jittered TTL) → Redis L2 (with `60s` `__NULL__` anti-penetration sentinels) → Tenant Service L3. Disabling or rotating a key deletes Redis L2 and publishes `qf:pubsub:apikey:invalidate` so every gateway pod evicts its L1 entry in sub-second time.

## ADR-006: Shared Lua Scripts in `quotaflow-common` & Hardened `/actuator/**`

- **Context**: Duplicating `quota_rollback.lua` and `tpm_token_bucket.lua` across modules invites silent drift; exposing `/actuator/prometheus` and `/actuator/metrics` publicly on gateway `:8080` leaks operational telemetry.
- **Decision**: Keep shared Lua scripts solely under `quotaflow-common/src/main/resources/lua/` (parameterizing rollback target status via `ARGV[2]`, defaulting to `'ROLLED_BACK'`). Allow `/actuator/health` publicly for probes while gating all other `/actuator/**` endpoints behind constant-time `X-Admin-Token` or `Authorization: Bearer <adminToken>`.

## ADR-007: Cross-Store Consistency Window (Redis Settlement vs. MySQL Outbox)

- **Context**: In `ChatCompletionProxyService.settleAndEnqueueOutbox`, execution follows `Redis quota_settle.lua` → `MySQL INSERT billing_outbox` → `RabbitMQ publish`.
- **Honest Boundary**: The Transactional Outbox reliably closes the gap between **MySQL persistence and RabbitMQ delivery**, but it does **not** make cross-store **Redis + MySQL** writes atomic. If the billing JVM crashes between Redis settlement and `INSERT billing_outbox`, Redis has already deducted the charge while no ledger event exists in MySQL.
- **Behavior Under Reconciliation**: Because `WalletReconciliationService` treats `totalTopup - ledgerTotalCost` as the durable source of truth, a subsequent `autoRepair=true` reconciliation treats that missing outbox charge as drift and restores the Redis balance—preserving wallet-vs-ledger consistency at the cost of a single-request revenue leak during that narrow crash window.
- **Production Evolution Paths**:
  1. Persist a `PENDING` settlement intent in MySQL before finalizing the Redis settlement (or reconcile asynchronously against a durable append-only settlement log / Redis Stream consumer group).
  2. Emit an alert counter whenever reconciliation detects non-zero drift before executing `autoRepair`.

---

## Single-Host Load-Test Bottleneck Analysis (25c → 40c)

In [BENCHMARK.md](benchmarks/BENCHMARK.md), single-host Docker throughput peaked at **79.78 req/s at 25 concurrency** (`P95 171 ms`) and dipped slightly to **72.18 req/s at 40 concurrency** (`P95 244 ms`), while keeping **0 micro-USD drift** across all tiers.

**Root causes (observed from the architecture & single-host topology):**
1. **CPU contention on one host**: 4 Spring Boot JVMs + MySQL 8.4 + Redis 7.4 + RabbitMQ 3.13 + Nacos 2.4 + the PowerShell load driver all share the same Docker Desktop VM CPU cores.
2. **Synchronous per-request OpenFeign metadata lookup**: `billing-service` resolves model routing and pricing from `tenant-service` per request over HTTP rather than a short-TTL L1/L2 route cache.
3. **Synchronous pre-flight broker publish & DB outbox writes**: Every request publishes a `ReserveTimeoutEvent` (`180s` TTL+DLX guard) and inserts a `billing_outbox` row inside the hot path.
4. **Sequential per-tenant Redis balance key**: Hot requests against a single demo tenant serialize briefly on Redis's single thread (still fast, but queues at higher concurrency).

**Production scaling levers (and implemented optimization):**
- **Implemented in `v1.1.0`**: Added `ModelRouteCacheService` (short-TTL 30s Caffeine L1 cache with Redis Pub/Sub `qf:pubsub:model-route:invalidate` eviction) in `billing-service`. On single-host benchmarks (`10c/25c/40c`), L1 hit rate reached **99.2%** (`133 → 1` Feign calls), raising 40-concurrency throughput from **`67.34 → 91.52 req/s` (+35.9%)** and lowering P95 latency from **`246 → 147 ms` (-40.2%)** with zero micro-USD drift.
- Horizontally scale stateless `gateway`, `billing-service`, and `ledger-service` replicas (`SKIP LOCKED` outbox and Pub/Sub L1 eviction are already multi-pod ready).
- Batch outbox relay publishing and separate Prometheus/Grafana and middleware onto dedicated nodes.
