<div align="center">

# QuotaFlow

**Multi-Tenant AI API Gateway & Real-Time Micro-USD Billing Microservices**

Two-Phase Redis Lua Reserve/Settle · SSE Streaming Metering · Redisson Lock & Ledger Reconciliation · 200K Keyset Deep-Pagination Tuning · Transactional Outbox & DLX Rollback

[![CI](https://github.com/lifuxiaojiedegou/QuotaFlow/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/lifuxiaojiedegou/QuotaFlow/actions/workflows/ci.yml)
[![Java 21 + Spring Boot 3.5](https://img.shields.io/badge/Backend-Java%2021%20%2B%20Spring%20Boot%203.5%20%2B%20Spring%20Cloud%202025-6DB33F?logo=springboot&logoColor=white)](pom.xml)
[![React 19 + TypeScript](https://img.shields.io/badge/Console-React%2019%20%2B%20TypeScript%20%2B%20Vite-61DAFB?logo=react&logoColor=black)](frontend/package.json)
[![Tests](https://img.shields.io/badge/Tests-36%20Unit%20%2B%2012%20Real--Middleware%20IT-2EA043)](.github/workflows/ci.yml)
[![JaCoCo Line Coverage](https://img.shields.io/badge/JaCoCo%20Line-69.29%25%20(Billing%2077.84%25)-2EA043)](docs/benchmarks/BENCHMARK.md)
[![MySQL 8.4 200K Pagination](https://img.shields.io/badge/200K%20Deep%20Pagination-95.2ms%20%E2%86%92%200.05ms-2EA043)](docs/benchmarks/BENCHMARK.md)
[![Docker Compose](https://img.shields.io/badge/Deploy-Docker%20Compose-2496ED?logo=docker&logoColor=white)](docker/docker-compose.full.yml)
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
    Gateway["quotaflow-gateway (:8080)<br/>Bearer API Key · X-Admin-Token · Lua ZSET RPM · Anti-Spoof Headers"]
    Tenant["quotaflow-tenant-service (:8081)<br/>Tenants · SHA-256 Keys · Model Pricing · Channels · Cache Aside"]
    Billing["quotaflow-billing-service (:8082)<br/>Lua 2-Phase Reserve/Settle · SSE Metering · Circuit Breaker · Outbox · Redisson Reconcile"]
    Ledger["quotaflow-ledger-service (:8083)<br/>Dual-Idempotent Consumer · Keyset Pagination · Alert Cooldown · Delay Rollback · DLQ"]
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

    Billing -->|"Outbox UsageSettledEvent<br/>+ 60s Delay Rollback Guard"| MQ
    MQ -->|"Manual ACK + DLQ"| Ledger

    Tenant --> MySQL
    Billing --> MySQL
    Ledger --> MySQL
    Gateway -.-> Nacos
    Tenant -.-> Nacos
    Billing -.-> Nacos
    Ledger -.-> Nacos
```

> Full service boundaries, sequence diagram, Lua scripts, and schema design: [docs/architecture.md](docs/architecture.md).

---

## Why This Design?

Rather than stopping at a basic reverse proxy, QuotaFlow directly solves six production failure modes of multi-tenant LLM billing with verifiable implementations and real-middleware integration tests:

| Production Failure Mode | Typical Single-Process / Naive Proxy | QuotaFlow Implementation & Verified Result |
| :--- | :--- | :--- |
| **Concurrent overdraw & float rounding drift** | Read-modify-write balance in app memory with `double` USD math | Exact integer `long` micro-USD (`1 USD = 1,000,000`) + 3 atomic Redis Lua scripts (`reserve` → `settle` → `rollback`); **50 concurrent threads** competing for 10 units yield **exactly 10 OK / 40 insufficient / final balance `0`** |
| **Lock-before-commit race on concurrent top-ups** | `@Transactional` wraps Redisson `RLock`, releasing the lock before MySQL commits | Redisson `RLock` strictly wraps programmatic `TransactionTemplate` (MySQL commits *before* Redis increments and lock releases) + unique `topup_ref`; verified under **8-thread concurrent duplicate top-up IT** |
| **Orphaned frozen quota on mid-flight crash** | Process crashes during upstream LLM call; reserved budget is leaked forever | Every reservation publishes a `ReserveTimeoutEvent` into a RabbitMQ **TTL + DLX delay queue (60s)**; `ReserveTimeoutConsumer` runs idempotent `quota_rollback.lua` to refund any unsettled lock |
| **Lost billing ledgers or duplicate MQ accounting** | Fire-and-forget MQ publish loses events on broker blip; retries double-count | `BillingOutboxRelayService` persists `billing_outbox (PENDING)` before publishing with exponential-backoff `@Scheduled` retry; `UsageLedgerConsumer` enforces **Redis `SET NX` + MySQL `uk_request_id` dual idempotency**, manual ACK, and DLQ |
| **Deep-offset pagination slowdown on audit ledgers** | `ORDER BY occurred_at DESC LIMIT 20 OFFSET 90000` scans & discards 90K rows + runs `COUNT(*)` | Composite Flyway V2 indexes `(tenant_id, id DESC)` + **Keyset cursor pagination** (`id < cursorId`, `limit+1` `hasMore`); MySQL 8.4 `EXPLAIN ANALYZE` on **200K interleaved rows** drops `OFFSET 90K` from **95.20 ms (90,020 rows) → 0.050 ms (40 rows) — 1,904× faster** |
| **Redis AOF loss / hot-cold balance drift** | Hot Redis balance diverges silently from durable MySQL ledgers | Scheduled Redis→MySQL checkpointing + `POST /api/billing/wallets/{id}/reconcile?autoRepair=true` verifying `totalTopup - ledgerTotalCost` via OpenFeign and repairing both MySQL & Redis atomically under Redisson lock |

---

## Console Previews

Captured from a clean local Docker full-stack environment with seeded demo tenants, zero console errors, Swiss Light default + Zinc Dark toggle:

| Overview Dashboard · Swiss Light (KPIs, P50/P95 Latency, Model Donut & Wallet Reconciliation) |
| :---: |
| ![QuotaFlow Overview Light](docs/assets/console-overview-light.png) |

| Usage Ledger & Trace Inspector · Zinc Dark (Keyset Pagination + Reserve → Actual Settlement Breakdown) |
| :---: |
| ![QuotaFlow Ledger Dark](docs/assets/console-ledger-dark.png) |

---

## Verified Benchmarks & CI Gate

All numbers are reproducible locally and verified automatically in [GitHub Actions CI](.github/workflows/ci.yml) against real `mysql:8.4`, `redis:7.4-alpine`, and `rabbitmq:3.13-alpine` service containers. Full tables and raw `EXPLAIN ANALYZE` output live in [docs/benchmarks/BENCHMARK.md](docs/benchmarks/BENCHMARK.md):

| Verification Item | Measured Baseline |
| :--- | :--- |
| **Automated CI Test Gate** | **36 unit tests + 12 real-middleware integration tests** (`*IT.java`) — 100% passing |
| **JaCoCo Merged Line Coverage** | **69.29% overall** (`billing` **77.84%** · `gateway` **72.18%** · `ledger` **69.62%** · `tenant` **57.42%**) |
| **MySQL 8.4 Deep Pagination (200K Rows)** | `OFFSET 90,000`: **95.20 ms** (`90,020` rows) → Keyset `id < cursorId`: **0.050 ms** (`40` rows) (**1,904× speedup**) |
| **Multi-Concurrency Consistency (10 / 25 / 40c)** | Up to **79.78 req/s** (`P95 171 ms` on single-host Docker + mock upstream); **0 micro-USD drift** across every tier |
| **Streaming SSE & Multi-Channel Failover** | `POST /v1/chat/completions (stream=true)` forwards `stream_options.include_usage=true` (auto-fallback on HTTP 400); 3 consecutive upstream errors trip 30s Redis cooldown and fail over to backup |

> *Honest scope note*: Benchmarks run on single-host Docker + built-in mock upstreams to prove concurrency correctness, SQL query plans, and billing zero-drift; they do not claim multi-region cluster throughput or external LLM network latency.

---

## Quick Start

### Option 1: Full-Stack Docker Compose (No Local JDK Required)

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml up --build -d
```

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
- **Nacos Console**: `http://localhost:8848/nacos`
- **RabbitMQ Management**: `http://localhost:15672` (`quotaflow` / `quotaflow_mq_pass`)

### Reproducible Verification & Benchmarks

```powershell
# Full unit + real-middleware integration suite + JaCoCo coverage
.\mvnw.cmd verify -Pintegration-tests -B

# End-to-end verification (admin auth, /v1/models, SSE stream, 409 idempotency, failover, rollback, 429 RPM, async ledger)
.\scripts\verify-e2e.ps1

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
├── docker/                     # docker-compose.yml (middleware) & docker-compose.full.yml (full-stack overlay)
├── scripts/                    # Lifecycle scripts, E2E verification, load test, and 200K MySQL pagination benchmark
├── examples/                   # OpenAI-compatible Python client demo (JSON + SSE)
├── Dockerfile                  # Parameterized multi-stage build for all 4 Java microservices
└── docs/
    ├── architecture.md               # Service boundaries, request sequence diagram & schema design
    ├── benchmarks/BENCHMARK.md       # Verified load test, 200K SQL EXPLAIN ANALYZE & coverage report
    └── assets/                       # Console UI preview screenshots
```

---

## License

Released under the [MIT License](LICENSE).
