<div align="center">

# QuotaFlow

**Multi-Tenant AI API Gateway & Real-Time Micro-USD Billing Microservices**

Two-Phase Redis Lua Reserve/Settle · SSE Anti-Free-Ride Partial Billing · Java 21 Virtual Threads · Multi-Pod `SKIP LOCKED` Outbox · 3-State Half-Open Circuit Breaker · Caffeine L1 + Redis L2 Pub/Sub · RPM+TPM Dual Limiting

[![CI](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml)
[![Java 21 + Spring Boot 3.5](https://img.shields.io/badge/Backend-Java%2021%20%2B%20Spring%20Boot%203.5%20%2B%20Spring%20Cloud%202025-6DB33F?logo=springboot&logoColor=white)](pom.xml)
[![React 19 + TypeScript](https://img.shields.io/badge/Console-React%2019%20%2B%20TypeScript%20%2B%20Vite-61DAFB?logo=react&logoColor=black)](frontend/package.json)
[![Tests](https://img.shields.io/badge/Tests-83%20Unit%20%2B%2018%20IT%20%2B%2010%20Frontend-2EA043)](.github/workflows/ci.yml)
[![JaCoCo Line Coverage](https://img.shields.io/badge/JaCoCo%20Line-75.55%25%20(Gateway%2085.00%25%20%C2%B7%20Common%2083.72%25%20%C2%B7%20Ledger%2083.38%25)-2EA043)](docs/benchmarks/BENCHMARK.md)
[![MySQL 8.4 200K Pagination](https://img.shields.io/badge/200K%20Deep%20Pagination-95.2ms%20%E2%86%92%200.05ms-2EA043)](docs/benchmarks/BENCHMARK.md)
[![Docker Compose](https://img.shields.io/badge/Deploy-Docker%20Compose-2496ED?logo=docker&logoColor=white)](docker/docker-compose.full.yml)
[![Live Demo](https://img.shields.io/badge/Live%20Demo-GitHub%20Pages%20(Interactive)-2563EB?logo=githubpages&logoColor=white)](https://zhe-fang.github.io/QuotaFlow/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**English** | [简体中文](README.zh-CN.md)

[Architecture](#system-architecture) · [Why This Design](#why-this-design) · [Console Previews](#console-previews) · [Verified Benchmarks](#verified-benchmarks--ci-gate) · [Quick Start](#quick-start) · [Documentation](#repository-layout--documentation)

</div>

---

> **Overview**: An OpenAI-compatible, multi-tenant AI API gateway and real-time billing platform built with Java 21 and Spring Cloud microservices. Any OpenAI SDK client switches `base_url` and `api_key` in **2 lines of code** to gain centralized API key auth, sliding-window RPM rate limiting, zero-overdraw atomic micro-USD metering (JSON + SSE `stream=true`), circuit-broken multi-channel failover, outbox-backed immutable ledgers, keyset deep pagination, and deterministic wallet-vs-ledger reconciliation.

---

## System Architecture

Cleanly scoped to **1 shared contract module + 4 Spring Boot microservices** with strict **Database-per-Service** isolation (3 Flyway-managed MySQL 8.4 schemas):

```mermaid
flowchart TB
    Client["OpenAI SDK / AI Agents / Web Console"]
    Gateway["quotaflow-gateway (:8080)<br/>Caffeine L1 + Redis L2 Pub/Sub · Lua RPM + TPM · Anti-Spoof · Prometheus"]
    Tenant["quotaflow-tenant-service (:8081)<br/>Tenants · SHA-256 Keys · Pub/Sub Eviction · Pricing · Channels · Virtual Threads"]
    Billing["quotaflow-billing-service (:8082)<br/>Lua Reserve/Settle · SSE Partial Billing · 3-State Breaker · SKIP LOCKED Outbox · Virtual Threads"]
    Ledger["quotaflow-ledger-service (:8083)<br/>Dual-Idempotent Consumer · Keyset Pagination · DLQ Replay · Delay Rollback · MDC"]
    Upstream["Upstream LLM Channels<br/>Built-in Mock Primary/Backup · Any OpenAI-Compatible Endpoint"]

    Redis[("Redis 7.4<br/>Atomic Lua Balances · ZSET RPM · Cooldown")]
    MQ[["RabbitMQ 3.13<br/>Usage Topic · TTL+DLX Delay Queue · DLQ"]]
    MySQL[("MySQL 8.4 (3 Schemas)<br/>quotaflow_tenant · quotaflow_billing · quotaflow_ledger")]
    Nacos(("Nacos 2.4<br/>Service Discovery"))

    Client -->|"POST /v1/chat/completions<br/>GET /v1/models"| Gateway
    Gateway -.->|"Cache Miss / WebClient"| Tenant
    Gateway -->|"lb://quotaflow-billing-service"| Billing
    Billing -->|"OpenFeign Route/Pricing"| Tenant
    Billing -->|"OpenFeign Ledger Totals"| Ledger
    Billing -->|"Healthy-First Failover"| Upstream

    Gateway <--> Redis
    Tenant <--> Redis
    Billing <--> Redis
    Ledger <--> Redis

    Billing -->|"Outbox UsageSettledEvent<br/>+ 180s Delay Rollback Guard"| MQ
    MQ -->|"Manual ACK + DLQ"| Ledger

    Tenant --> MySQL
    Billing --> MySQL
    Ledger --> MySQL
    Gateway -.-> Nacos
    Tenant -.-> Nacos
    Billing -.-> Nacos
    Ledger -.-> Nacos
```

> Full service boundaries, sequence diagram, Lua scripts, and schema design: [docs/architecture.md](docs/architecture.md) · OpenAPI 3.0 spec: [docs/openapi.yaml](docs/openapi.yaml) · ADRs & bottleneck analysis: [docs/design-decisions.md](docs/design-decisions.md).

---

## Why This Design?

Rather than stopping at a basic reverse proxy, QuotaFlow directly solves ten real-world production failure modes of multi-tenant LLM gateways with verifiable implementations and real-middleware integration tests:

| Production Failure Mode | Typical Single-Process / Naive Proxy | QuotaFlow Implementation & Verified Result |
| :--- | :--- | :--- |
| **Concurrent overdraw & float rounding drift** | Read-modify-write balance in app memory with `double` USD math | Exact integer `long` micro-USD (`1 USD = 1,000,000`) + 3 atomic Redis Lua scripts (`reserve` → `settle` → `rollback`); **50 concurrent threads** competing for 10 units yield **exactly 10 OK / 40 insufficient / final balance `0`** |
| **SSE mid-stream disconnect free-riding & thread starvation** | Client aborts after 2K streamed tokens → proxy catches `IOException` and refunds 100%, tripping channel circuit breaker; long SSE holds exhaust Tomcat's 200-thread pool | Distinguishes pre-first-byte upstream errors (failover/full rollback) from mid-stream client aborts (`ClientDisconnectDuringStreamException` → **`PARTIAL` settlement** of delivered tokens without penalizing upstream health); **Java 21 Virtual Threads** + shared pooled `HttpClient` isolate long SSE streams |
| **Multi-pod Outbox duplicate dispatch & InnoDB lock amplification** | Multiple replicas poll the same `PENDING` rows concurrently; `OR`/`ORDER BY id` triggers `Using filesort` locking all matching rows before `LIMIT` | 2-phase Claim (`PROCESSING` + 30s lease) via `FORCE INDEX (idx_outbox_status_retry)` + **`FOR UPDATE SKIP LOCKED`** matching `(status, next_retry_at, id)` order; verified **3+3 disjoint claims** across overlapping InnoDB transactions with zero blocking + safe DLQ replay endpoint |
| **Circuit-breaker recovery thundering herd** | Cooldown TTL expires → 100 concurrent requests stampede a half-dead upstream simultaneously | Distributed 3-state circuit breaker (`CLOSED → OPEN → HALF_OPEN`) using Redis `SET NX EX` single-probe lease + exponential backoff cooldown (`30s → 60s → 120s → 240s → 300s`); **6 concurrent threads in `HALF_OPEN`** yield **exactly 1 probe / 5 fast failovers** |
| **LLM burst bypasses RPM-only limits & hot-key Redis pressure** | A single 80K-token Agent prompt blows past RPM-only limits; every request hits Redis over network RTT | **Two-stage RPM (Lua ZSET sliding window) + TPM (Lua O(1) token bucket)** — zero-copy `Content-Length` edge admission + exact post-settlement `completion_tokens` deduction; **Caffeine L1 (jittered TTL) + Redis L2 + Redis Pub/Sub** key-revocation broadcast (<500ms cross-pod L1 eviction) |
| **Lock-before-commit race on concurrent top-ups** | `@Transactional` wraps Redisson `RLock`, releasing the lock before MySQL commits | Redisson `RLock` strictly wraps programmatic `TransactionTemplate` (MySQL commits *before* Redis increments and lock releases) + unique `topup_ref`; verified under **8-thread concurrent duplicate top-up IT** |
| **Orphaned frozen quota on mid-flight crash** | Process crashes during upstream LLM call; reserved budget is leaked forever | Every reservation publishes a `ReserveTimeoutEvent` into a RabbitMQ **TTL + DLX delay queue (180s)**; `ReserveTimeoutConsumer` runs shared `quota_rollback.lua` (`ROLLED_BACK_TIMEOUT`) to refund any unsettled lock |
| **Deep-offset pagination slowdown on audit ledgers** | `ORDER BY occurred_at DESC LIMIT 20 OFFSET 90000` scans & discards 90K rows + runs `COUNT(*)` | Composite Flyway V2 indexes `(tenant_id, id DESC)` + **Keyset cursor pagination** (`id < cursorId`, `limit+1` `hasMore`); MySQL 8.4 `EXPLAIN ANALYZE` on **200K interleaved rows** drops `OFFSET 90K` from **95.20 ms (90,020 rows) → 0.050 ms (40 rows) — 1,904× faster** |
| **Redis AOF loss / hot-cold balance drift** | Hot Redis balance diverges silently from durable MySQL ledgers | Scheduled Redis→MySQL checkpointing + `POST /api/billing/wallets/{id}/reconcile?autoRepair=true` verifying `totalTopup - ledgerTotalCost` via OpenFeign and repairing both MySQL & Redis atomically under Redisson lock |
| **Blind production debugging across async services** | No unified trace ID across HTTP/Feign/MQ logs or business Golden Signal metrics | End-to-end **SLF4J MDC** (`requestId`, `tenantId`) across Gateway → OpenFeign → Billing → RabbitMQ headers → Ledger + hardened **`/actuator/prometheus`** Golden Signals + ready-to-run **Prometheus & Grafana** observability stack (`docker/docker-compose.observability.yml`) |

---

## Console Previews & Live Demo

> **[Launch Interactive Browser Demo](https://zhe-fang.github.io/QuotaFlow/)** (zero-install static preview powered by an in-memory mock interceptor supporting SSE streaming, failover, rollback, top-up, and reconciliation — enable GitHub Pages via *GitHub Actions* in repository Settings).

| End-to-End Interactive Walkthrough (Overview → SSE Stream → Backup Failover → Dark Ledger → Trace Drawer) |
| :---: |
| ![QuotaFlow Interactive Demo](docs/assets/quotaflow-demo.gif) |

| Overview Dashboard · Swiss Light (KPIs, P50/P95 Latency, Model Donut & Wallet Reconciliation) |
| :---: |
| ![QuotaFlow Overview Light](docs/assets/console-overview-light.png) |

| Usage Ledger & Trace Inspector · Zinc Dark (Keyset Pagination + Reserve → Actual Settlement Breakdown) |
| :---: |
| ![QuotaFlow Ledger Dark](docs/assets/console-ledger-dark.png) |

| Prometheus + Grafana Live Observability (`docker/docker-compose.observability.yml` · Real Scraped Metrics) |
| :---: |
| ![QuotaFlow Grafana Observability](docs/assets/grafana-observability.png) |

---

## Verified Benchmarks & CI Gate

All numbers are reproducible locally and verified automatically in [GitHub Actions CI](.github/workflows/ci.yml) against real `mysql:8.4`, `redis:7.4-alpine`, and `rabbitmq:3.13-alpine` service containers. Full tables and raw `EXPLAIN ANALYZE` output live in [docs/benchmarks/BENCHMARK.md](docs/benchmarks/BENCHMARK.md):

| Verification Item | Measured Baseline |
| :--- | :--- |
| **Automated CI Test Gate** | **83 backend unit + 18 real-middleware ITs (`*IT.java`) + 10 frontend Vitest = 111 passing** (plus ESLint & multi-target Docker builds) |
| **JaCoCo Merged Line Coverage** | **75.55% overall** (`1,941 / 2,569`; `gateway` **85.00%** · `common` **83.72%** · `ledger` **83.38%** · `billing` **73.96%** · `tenant` **63.64%**, `jacoco:check >= 60%` per module) |
| **MySQL 8.4 Deep Pagination (200K Rows)** | `OFFSET 90,000`: **95.20 ms** (`90,020` rows) → Keyset `id < cursorId`: **0.050 ms** (`40` rows) (**1,904× speedup**) |
| **Route-Cache Optimization (Before → After)** | Billing L1 Caffeine + Pub/Sub invalidation (**99.2% hit rate**, `133 → 1` Feign calls): **40c throughput `67.34 → 91.52 req/s` (+35.9%)**, **P95 `246 → 147 ms` (-40.2%)**, **0 micro-USD drift** |
| **Production Fault-Injection ITs** | Concurrency-verified: **3+3 disjoint `SKIP LOCKED` Outbox**, **1/6 single `HALF_OPEN` probe**, **SSE `PARTIAL` billing**, **Pub/Sub L1 eviction**, **O(1) TPM bucket**, **DLQ replay** |

> *Honest scope note*: Benchmarks run on single-host Docker + built-in mock upstreams to prove concurrency correctness, SQL query plans, and billing zero-drift; they do not claim multi-region cluster throughput or external LLM network latency.

---

## Quick Start

### Option 1: Full-Stack Docker Compose (No Local JDK Required)

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml up --build -d

# Optional: include Prometheus (:9090) + pre-provisioned Grafana (:3000) dashboard
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml -f docker/docker-compose.observability.yml up --build -d
```

On macOS / Linux, a root [Makefile](Makefile) wraps common tasks (`make up`, `make up-observability`, `make verify`, `make e2e`, `make frontend-check`, `make demo`).

### Option 2: Local Dev Stack (JDK 21+ & Docker Desktop)

> MySQL maps to host port **`3307`** so it never collides with an existing local MySQL on `3306`. Maven Wrapper (`mvnw` / `mvnw.cmd`) is bundled.

```powershell
# 1. Start MySQL 8.4, Redis 7.4, RabbitMQ 3.13, and Nacos 2.4
.\scripts\start-infra.ps1

# 2. Build and start all 4 microservices
.\scripts\start-services.ps1
```

Once running:
- **Web Console**: `http://localhost:8080/` (default local admin token: `qf_admin_local_2026`, configurable via `QF_ADMIN_TOKEN` in [`.env.example`](.env.example))
- **Grafana / Prometheus** (when using observability overlay): `http://localhost:3000/` (`admin` / `quotaflow_grafana`, anonymous Viewer enabled) · `http://localhost:9090/`
- **Nacos Console**: `http://localhost:8848/nacos`
- **RabbitMQ Management**: `http://localhost:15672` (`quotaflow` / `quotaflow_mq_pass`)

### Reproducible Verification & Benchmarks

```powershell
# Full unit + real-middleware integration suite + JaCoCo coverage
.\mvnw.cmd verify -Pintegration-tests -B

# End-to-end verification (PowerShell or Bash)
.\scripts\verify-e2e.ps1
# macOS / Linux: bash ./scripts/verify-e2e.sh

# 200K-row MySQL 8.4 deep-pagination benchmark (OFFSET vs Keyset + EXPLAIN ANALYZE, auto-cleans synthetic rows)
.\scripts\bench-deep-pagination.ps1

# Multi-concurrency zero-drift load test
.\scripts\load-test.ps1 -Requests 50 -Concurrency 25

# Python OpenAI SDK client demo (includes SSE stream=true & failover check)
python .\examples\openai_client_demo.py
```

### 2-Line Drop-In OpenAI SDK Integration

Built-in zero-cost demo accounts:
- **Tenant #1** (`60 RPM`, `$10.00` seed): `qf_live_datapilot_demo_key_2026`
- **Tenant #2** (`5 RPM`, `$0.50` seed, for instant `429` & low-balance testing): `qf_live_demolab_rate_test_2026`

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://localhost:8080/v1",
    api_key="qf_live_datapilot_demo_key_2026",
)

resp = client.chat.completions.create(
    model="gpt-6.1-sol",
    messages=[{"role": "user", "content": "Analyze Q4 revenue anomaly"}],
    max_tokens=256,
)
print(resp.choices[0].message.content)
```

---

## Repository Layout & Documentation

```text
QuotaFlow/
├── quotaflow-common/           # Shared contracts, MicroUsd integer math, SHA-256 key hash, OpenAI DTOs
├── quotaflow-gateway/          # Spring Cloud Gateway: API Key & Admin Token auth, Lua ZSET RPM limiter, Web Console
├── quotaflow-tenant-service/   # Tenants, hashed API Keys, model pricing, upstream channels, Cache Aside + __NULL__ guard
├── quotaflow-billing-service/  # 2-phase Redis Lua billing, SSE proxy, circuit cooldown, Outbox relay, Redisson reconcile
├── quotaflow-ledger-service/   # Dual-idempotent RabbitMQ consumer, TTL+DLX delay rollback, Keyset deep-paging ledger
├── frontend/                   # React 19 + TypeScript + Vite console (builds into gateway static resources)
├── docker/                     # Middleware, full-stack & Prometheus/Grafana observability overlays
├── scripts/                    # Lifecycle, E2E (PowerShell + Bash), load test & 200K pagination scripts
├── examples/                   # OpenAI-compatible Python client demo (JSON + SSE)
├── Dockerfile                  # Multi-target build (backend without frontend overhead + gateway)
├── Makefile                    # Cross-platform shortcuts for Docker, Maven, E2E & frontend checks
├── CHANGELOG.md                # Release notes starting at v1.0.0
└── docs/
    ├── architecture.md               # Service boundaries, sequence diagram & DB isolation
    ├── design-decisions.md           # ADRs & single-host load-test bottleneck analysis
    ├── openapi.yaml                  # OpenAPI 3.0.3 contract specification
    ├── benchmarks/BENCHMARK.md       # Verified load test, 200K SQL EXPLAIN ANALYZE & coverage report
    └── assets/                       # Console UI preview screenshots
```

---

## License

Released under the [MIT License](LICENSE).
