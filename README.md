<div align="center">

# QuotaFlow

**Multi-tenant OpenAI-compatible AI API gateway & real-time micro-USD billing**

Two-phase Redis Lua billing · SSE partial metering · Outbox & DLX recovery · Keyset ledger

[![CI](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml)
[![Java 21](https://img.shields.io/badge/Java-21-5382A1)](pom.xml)
[![React 19](https://img.shields.io/badge/React-19-087EA4?logo=react&logoColor=white)](frontend/package.json)
[![Docker Compose](https://img.shields.io/badge/Docker-Compose-1868DB?logo=docker&logoColor=white)](docker/docker-compose.full.yml)
[![Tests](https://img.shields.io/badge/Tests-111%20passing-526780)](docs/benchmarks/BENCHMARK.md)
[![License: MIT](https://img.shields.io/badge/License-MIT-326A5A)](LICENSE)

**English** | [简体中文](README.zh-CN.md)

[End-to-end demo](#end-to-end-demo) · [How a request flows](#how-a-request-flows) · [Console & observability](#console--observability) · [Benchmarks](#verified-benchmarks--ci-gate) · [Works with DataPilot](#works-with-datapilot) · [Quick start](#quick-start)

</div>

---

![QuotaFlow interactive walkthrough: overview dashboard, SSE stream, backup failover, dark ledger, and trace inspector](docs/assets/quotaflow-demo.gif)

**Point any OpenAI SDK client at QuotaFlow in 2 lines of code** to centralize API key auth, RPM+TPM rate limiting, atomic micro-USD reservation & exact token settlement (JSON + SSE `stream=true`), circuit-broken channel failover, and auditable ledgers across **4 Spring Boot microservices + 1 React 19 console**.

## End-to-end demo

The recording above was captured from a live local stack (`quotaflow-gateway` + 3 backend services + MySQL 8.4 + Redis 7.4 + RabbitMQ 3.13 + Nacos 2.4) with built-in mock upstreams.

| Step | View | What to check |
| :--- | :--- | :--- |
| 1 | Overview (Swiss Light) | Real-time KPIs, P50/P95 latency distribution, model breakdown, and Redis-vs-MySQL wallet snapshots |
| 2 | Playground (`stream=true`) | Live SSE streaming with `stream_options.include_usage` and instant micro-USD billing receipt |
| 3 | Primary → Backup Failover | `[SIMULATE_PRIMARY_FAIL]` switches transparently to `mock-backup` with HTTP `200` |
| 4 | Usage Ledger (Zinc Dark) | Keyset cursor pagination (`id < cursorId`) avoiding deep `OFFSET` scans and `COUNT(*)` |
| 5 | Trace Inspector Drawer | Exact `Reserve → Actual → Refund` breakdown (`$0.000795 → $0.000339`, refund `+$0.000456`) |

---

## How a request flows

Cleanly scoped to **1 shared contract module + 4 Spring Boot microservices** with strict **Database-per-Service** isolation (3 Flyway-managed MySQL 8.4 schemas):

```mermaid
flowchart TB
    Client["OpenAI SDK / AI Agents / Web Console"]
    Gateway["quotaflow-gateway (:8080)<br/>L1 Caffeine + L2 Redis Pub/Sub · RPM + TPM · Actuator WebFilter"]
    Tenant["quotaflow-tenant-service (:8081)<br/>Tenants · SHA-256 Keys · Pricing · Channels"]
    Billing["quotaflow-billing-service (:8082)<br/>Lua Reserve/Settle · SSE Partial Billing · 3-State Breaker · SKIP LOCKED Outbox"]
    Ledger["quotaflow-ledger-service (:8083)<br/>Dual-Idempotent Consumer · Keyset Pagination · DLQ Replay · Delay Rollback"]
    Upstream["Upstream LLM Channels<br/>Built-in Mock Primary/Backup · Any OpenAI-Compatible Endpoint"]

    Redis[("Redis 7.4")]
    MQ[["RabbitMQ 3.13"]]
    MySQL[("MySQL 8.4 (3 Schemas)")]
    Nacos(("Nacos 2.4"))

    Client -->|"POST /v1/chat/completions<br/>GET /v1/models"| Gateway
    Gateway -.->|"Cache Miss / Pub/Sub"| Tenant
    Gateway -->|"lb://quotaflow-billing-service"| Billing
    Billing -->|"L1 Route Cache / OpenFeign"| Tenant
    Billing -->|"OpenFeign Totals"| Ledger
    Billing -->|"Healthy-First Failover"| Upstream

    Gateway <--> Redis
    Tenant <--> Redis
    Billing <--> Redis
    Ledger <--> Redis
    Billing -->|"Outbox + 180s Delay Guard"| MQ
    MQ -->|"Manual ACK + DLQ"| Ledger
    Tenant & Billing & Ledger --> MySQL
    Gateway & Tenant & Billing & Ledger -.-> Nacos
```

Following one `POST /v1/chat/completions` call end to end:

1. **Edge Auth & Dual Limiting (`gateway`)**: Validates Bearer API keys via **Caffeine L1 → Redis L2 → Tenant L3** (sub-second L1 eviction on revoke via Redis Pub/Sub), strips spoofable headers, and enforces atomic Redis Lua **RPM** (ZSET sliding window) + **TPM** (O(1) token bucket). Local `/actuator/health` stays public while `/actuator/prometheus` and other actuator endpoints are protected by `ActuatorSecurityWebFilter`.
2. **Route Lookup & Two-Phase Reserve (`billing`)**: Resolves model pricing and healthy upstream channels via a **30s L1 Caffeine route cache** (invalidated via Pub/Sub on pricing/channel commits), pre-deducts estimated integer `long` micro-USD atomically with `quota_reserve.lua` (cold cache hydrates under Redisson `RLock` minus active holds), and schedules a **180s RabbitMQ TTL+DLX** rollback guard against mid-flight crashes.
3. **Resilient Upstream Call & SSE Partial Metering (`billing`)**: A Redis **3-state circuit breaker** (`CLOSED → OPEN → HALF_OPEN` with `SET NX EX` single-probe lease) fails over pre-first-byte errors to backup channels or rolls back fully. On mid-stream client disconnects during SSE, delivered tokens are settled as `PARTIAL` without penalizing upstream channel health.
4. **Atomic Settlement & Outbox Relay (`billing` → `MQ`)**: `quota_settle.lua` reconciles reserved vs. actual cost (allowing bounded post-settlement debt when `actual > reserved` or on late post-timeout completion `SETTLED_LATE`, so real upstream spend is never silently dropped while subsequent calls are blocked at reserve time). A 2-phase `FOR UPDATE SKIP LOCKED` Outbox relay claims `PROCESSING` leases and publishes with Broker Confirms.
5. **Dual-Idempotent Ledger & Reconciliation (`ledger`)**: Manual-ACK consumers deduplicate via Redis `SET NX` (rolled back on transient DB failure) + MySQL `uk_request_id`, serve O(log N) **keyset cursor pagination**, support safe **DLQ replay**, and feed deterministic OpenFeign wallet-vs-ledger reconciliation.

> **Known engineering boundaries (documented honestly in [docs/design-decisions.md](docs/design-decisions.md))**:
> - Concurrent **reservation** guarantees zero overdraw at admission (`402` once balance is exhausted), whereas **settlement** can briefly turn negative on overrun or `SETTLED_LATE` compensation (ADR-001).
> - Execution follows `Redis settle → MySQL INSERT billing_outbox → RabbitMQ`: Transactional Outbox guarantees reliable MySQL→MQ delivery, while a crash *between* Redis and MySQL remains a cross-store window handled via reconciliation (ADR-007).
> - Full sequence diagram, schemas, and API contract: [docs/architecture.md](docs/architecture.md) · [docs/openapi.yaml](docs/openapi.yaml).

---

## Console & observability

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

## Verified benchmarks & CI gate

All metrics are reproducible locally and verified in [GitHub Actions CI](.github/workflows/ci.yml) against real `mysql:8.4`, `redis:7.4-alpine`, and `rabbitmq:3.13-alpine` containers. Full tables and raw `EXPLAIN ANALYZE` plans live in [docs/benchmarks/BENCHMARK.md](docs/benchmarks/BENCHMARK.md).

| Verification Item | Measured Baseline |
| :--- | :--- |
| **Automated CI Test Gate** | **83 backend unit + 18 real-middleware ITs (`*IT.java`) + 10 frontend Vitest = 111 passing** (plus ESLint & multi-target Docker builds) |
| **JaCoCo Merged Line Coverage** | **75.55% overall** (`1,941 / 2,569`; `gateway` **85.00%** · `common` **83.72%** · `ledger` **83.38%** · `billing` **73.96%** · `tenant` **63.64%**, `jacoco:check >= 60%` per module) |
| **MySQL 8.4 Deep Pagination (200K Rows)** | `OFFSET 90,000`: **95.20 ms** (`90,020` rows) → Keyset `id < cursorId`: **0.050 ms** (`40` rows) (**1,904× speedup**) |
| **Route-Cache Optimization (Before → After)** | Billing L1 Caffeine + Pub/Sub invalidation (**99.2% hit rate**, `133 → 1` Feign calls): **40c throughput `67.34 → 91.52 req/s` (+35.9%)**, **P95 `246 → 147 ms` (-40.2%)**, **0 micro-USD drift** |
| **Fault-Injection & Concurrency ITs** | **50-thread Lua reserve** (`10 OK / 40 insufficient / balance 0`), **8-thread Redisson top-up idempotency**, **3+3 disjoint `SKIP LOCKED` Outbox**, **1/6 single `HALF_OPEN` probe**, **SSE `PARTIAL` billing**, **Pub/Sub L1 eviction**, **O(1) TPM bucket**, **DLQ replay** |

> *Scope note*: Benchmarks run on single-host Docker + built-in mock upstreams to verify concurrency correctness, SQL query plans, and billing drift; they do not represent multi-region throughput or external LLM network latency.

---

## Quick start

### Option 1: Full-stack Docker Compose

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml up --build -d

# Optional: include Prometheus (:9090) + pre-provisioned Grafana (:3000) dashboard
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml -f docker/docker-compose.observability.yml up --build -d
```

On macOS / Linux, a root [Makefile](Makefile) wraps common tasks (`make up`, `make up-observability`, `make verify`, `make e2e`, `make frontend-check`, `make demo`).

### Option 2: Local dev stack (JDK 21+ & Docker Desktop)

> MySQL maps to host port **`3307`** to avoid conflicting with a local MySQL on `3306`. Maven Wrapper (`mvnw` / `mvnw.cmd`) is bundled.

```powershell
.\scripts\start-infra.ps1
.\scripts\start-services.ps1
```

Endpoints once running:
- **Web Console**: `http://localhost:8080/` (default local admin token: `qf_admin_local_2026`, see [`.env.example`](.env.example))
- **Grafana / Prometheus** (observability overlay): `http://localhost:3000/` (`admin` / `quotaflow_grafana`, anonymous Viewer enabled) · `http://localhost:9090/`
- **Nacos / RabbitMQ**: `http://localhost:8848/nacos` · `http://localhost:15672` (`quotaflow` / `quotaflow_mq_pass`)

### Reproducible verification

```powershell
.\mvnw.cmd verify -Pintegration-tests -B     # Unit + real-middleware ITs + JaCoCo gate
.\scripts\verify-e2e.ps1                     # Or on macOS/Linux: bash ./scripts/verify-e2e.sh
.\scripts\bench-deep-pagination.ps1          # 200K-row MySQL 8.4 OFFSET vs Keyset benchmark
.\scripts\load-test.ps1 -Requests 50 -Concurrency 25
python .\examples\openai_client_demo.py
```

### 2-line OpenAI SDK integration

Built-in demo accounts:
- **Tenant #1** (`60 RPM`, `$10.00` seed): `qf_live_datapilot_demo_key_2026`
- **Tenant #2** (`5 RPM`, `$0.50` seed, for `429` & low-balance testing): `qf_live_demolab_rate_test_2026`

```python
from openai import OpenAI

client = OpenAI(base_url="http://localhost:8080/v1", api_key="qf_live_datapilot_demo_key_2026")
resp = client.chat.completions.create(
    model="gpt-6.1-sol",
    messages=[{"role": "user", "content": "Analyze Q4 revenue anomaly"}],
    max_tokens=256,
)
print(resp.choices[0].message.content)
```

---

## Works with DataPilot

QuotaFlow has been verified end to end with **[DataPilot](https://github.com/Zhe-Fang/DataPilot)** (a local-first data analysis agent) routed through a real **DeepSeek (`deepseek-flash`)** upstream channel — no mock channels, no Pro model.

```text
DataPilot → QuotaFlow Gateway → DeepSeek (deepseek-flash) → DSL / Isolated Python Sandbox → Token Metering & Zero-Drift Ledger
```

![DataPilot × QuotaFlow Joint Demo](docs/assets/datapilot-quotaflow-demo.gif)

| Metric | Verified Joint Eval Result |
|---|---|
| Routing & spend | **16 / 16** requests via `deepseek-live` (`$0.010465` / `10,465 μUSD` settled; cap `$0.15`) |
| Reconciliation | `0` missing / `0` duplicate / **`driftMicroUsd = 0`** (`$0.15 → $0.139535` across Redis, MySQL & Ledger) |
| Standalone SSE & sandbox | 1 `stream=true` call verified (`23` chunks, `15 μUSD`) + **20/20** `agent-sandbox:m1` containers `exit=0`, `cleanup=true` |
| Billing separation | Unrounded table-rate est. `$0.01045020` (15 DataPilot `Decimal` calls `$0.01043640` + 1 standalone SSE `$0.00001380`) vs QuotaFlow integer `ceil` `10,465 μUSD` (`+14.80 μUSD`); provider invoice not fetched (cache discount excluded from table rate) |
| Candid finding (preserved) | Stage 1A Q1 missed `2025Q3` disclosed on `2025-11-02` due to `lt` vs `lte` in LLM tool args (tracked in DataPilot); Stage 2 matched all 3 sales questions (`6` orders, median `300,000`, P90 `450,000`) |

> **Full report & methodology**: See [`docs/datapilot-joint-eval.md`](docs/datapilot-joint-eval.md) for the complete 16-call `X-Request-Id` reconciliation table, historical baseline comparison, and statistical rigor notes (client-vs-server timer difference, cache-hit attribution, and `N=1` sampling caveats).

Example DataPilot `.env` configuration targeting a local QuotaFlow gateway:

```env
AGENT_LLM_ENABLED=true
AGENT_LLM_BASE_URL=http://127.0.0.1:8080/v1
AGENT_LLM_API_KEY=<dedicated-quotaflow-tenant-key>
AGENT_LLM_MODEL=deepseek-flash
AGENT_LLM_TOOL_CALLING=true
AGENT_LLM_DISABLE_THINKING=true
AGENT_LLM_INPUT_PRICE_PER_1M_USD=0.15
AGENT_LLM_OUTPUT_PRICE_PER_1M_USD=0.45
```

> *Integration note*: QuotaFlow ships with built-in `mock://` upstreams by default; disable mock channels and register a live OpenAI-compatible channel for real inference. Explicit `INPUT`/`OUTPUT` prices are required so DataPilot bills loopback `127.0.0.1` calls instead of treating them as free.

---

## Repository layout & documentation

```text
QuotaFlow/
├── quotaflow-common/           # Contracts, MicroUsd integer math, SHA-256 hash, shared Lua scripts
├── quotaflow-gateway/          # Spring Cloud Gateway: ActuatorWebFilter, L1/L2 auth, Lua RPM/TPM limiter
├── quotaflow-tenant-service/   # Tenants, hashed API keys, model pricing, channels & Pub/Sub broadcasts
├── quotaflow-billing-service/  # L1 route cache, 2-phase Lua billing, SSE proxy, breaker, SKIP LOCKED outbox
├── quotaflow-ledger-service/   # Dual-idempotent MQ consumer, 180s TTL+DLX rollback, keyset ledger & DLQ
├── frontend/                   # React 19 + TypeScript + Vite console (ESLint + Vitest + local demo mode)
├── docker/                     # Middleware, full-stack & Prometheus/Grafana observability overlays
├── scripts/                    # Lifecycle, E2E (PowerShell + Bash), load test & 200K pagination scripts
├── examples/                   # OpenAI-compatible Python client demo (JSON + SSE)
├── Dockerfile                  # Multi-target build (backend + gateway)
├── Makefile                    # Cross-platform shortcuts
├── CHANGELOG.md                # Release notes
└── docs/
    ├── architecture.md         # Sequence diagram, service boundaries & DB isolation
    ├── design-decisions.md     # ADRs (incl. ADR-007 consistency window) & bottleneck analysis
    ├── openapi.yaml            # OpenAPI 3.0.3 API specification
    ├── datapilot-joint-eval.md # Real DataPilot × DeepSeek joint evaluation & 16-call reconciliation
    ├── benchmarks/BENCHMARK.md # Load test, route-cache Before/After, 200K SQL & coverage report
    └── assets/                 # Demo GIFs, console previews, joint-eval & Grafana screenshots
```

## License

Released under the [MIT License](LICENSE).
