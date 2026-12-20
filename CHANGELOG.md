# Changelog

All notable changes to **QuotaFlow** are documented in this file.

## [1.1.0] - 2026-12-20

### Added
- **Billing L1 Caffeine Model Route Cache + Redis Pub/Sub Invalidation**: Added `ModelRouteCacheService` (30s TTL, toggleable via `QF_ROUTE_CACHE_ENABLED`) and `RouteCachePubSubConfig` subscribing to `qf:pubsub:model-route:invalidate`; `tenant-service` publishes targeted or wildcard invalidations after pricing/channel commits. Real before/after benchmarks show **99.2% L1 hit rate** (`133 -> 1` Feign calls), raising 40c throughput from `67.34 -> 91.52 req/s` (**+35.9%**) and lowering P95 latency from `246 -> 147 ms` (**-40.2%**) with zero micro-USD drift.
- **Interactive Static Preview Mode & GitHub Pages Workflow**: Added `frontend/src/api/demoMock.ts` (in-memory mock supporting SSE streaming, failover, rollback, top-up, reconciliation, and CRUD), `npm run build:demo`, and `.github/workflows/pages.yml` (`https://zhe-fang.github.io/QuotaFlow/`).
- **Visual Portfolio Assets**: Captured live 5-frame interactive walkthrough GIF (`docs/assets/quotaflow-demo.gif`) and real Prometheus + Grafana observability dashboard screenshot (`docs/assets/grafana-observability.png`, 10/11 panels populated with live scraped metrics).

### Fixed
- **Grafana Read-Only Mount Path**: Changed dashboard mount in `docker/docker-compose.observability.yml` and `dashboards.yml` from `/etc/grafana/provisioning/dashboards/json` (nested inside `:ro` parent) to `/etc/grafana/dashboards` so Grafana starts cleanly on Docker Desktop/Linux.

## [1.0.0] - 2026-12-20

### Added
- **Observability Stack** (`docker/docker-compose.observability.yml`): Pre-provisioned Prometheus v3.2.1 + Grafana 11.5.2 dashboard (`quotaflow-overview`) covering request QPS by status/channel, P50/P95 upstream latency, token throughput, L1/L2/L3 API key cache hits, RPM/TPM 429 rejections, circuit breaker state transitions, transactional outbox backlog, and JVM heap usage.
- **Cross-Platform Developer Experience**: Added root `Makefile` and `scripts/verify-e2e.sh` (Bash + `curl` mirror of `scripts/verify-e2e.ps1`) with LF line endings enforced via `.gitattributes`.
- **OpenAPI 3.0.3 Specification** (`docs/openapi.yaml`): Full contract covering `/v1/**` OpenAI proxy endpoints, `/api/tenant/**`, `/api/billing/**`, `/api/ledger/**`, auth schemes, and metering/rate-limit headers.
- **Architecture Decision Records & Bottleneck Analysis** (`docs/design-decisions.md`): Trade-offs covering Redis Lua vs. distributed locks, integer micro-USD vs. `BigDecimal`, `SKIP LOCKED` outbox vs. 2PC/XA, SSE `PARTIAL` billing, two-tier caching with Pub/Sub invalidation, and single-host load-test bottleneck analysis.
- **Frontend Engineering Gates**: Added ESLint flat config (`frontend/eslint.config.js`) and Vitest unit tests (`frontend/src/api/client.test.ts`, 8 tests).
- **CI Gates**: Added frontend lint/test, multi-target Docker build verification (`backend` & `gateway`), and enforced JaCoCo per-module line-coverage regression check (`>= 60%`) in `integration-tests` profile.

### Changed
- **Shared Lua Scripts Single Source of Truth**: Consolidated duplicated `quota_rollback.lua` (parameterized `targetStatus` via `ARGV[2]`) and `tpm_token_bucket.lua` into `quotaflow-common/src/main/resources/lua/`.
- **Multi-Target Dockerfile & Compose Healthchecks**: Split `Dockerfile` into `backend` and `gateway` targets (avoiding frontend builds for backend services) and added `/actuator/health` healthchecks with `condition: service_healthy` dependencies in `docker/docker-compose.full.yml`.
- **Documentation Sync**: Updated `README.md`, `README.zh-CN.md`, `docs/architecture.md` Mermaid sequence diagram, `docs/benchmarks/BENCHMARK.md`, and `.env.example` to reflect the **180s** reserve timeout delay queue, dual RPM+TPM limiting, 3-state `HALF_OPEN` circuit breaker, SSE `PARTIAL` billing, and exact latest test/coverage metrics.
- **Release Versioning**: Promoted Maven project artifacts from `1.0.0-SNAPSHOT` to `1.0.0`.

### Security
- **Hardened Gateway `/actuator/**` Endpoints**: Implemented `ActuatorSecurityWebFilter` (WebFlux `WebFilter`, since Spring Cloud Gateway `GlobalFilter` only intercepts proxied routes) to keep `/actuator/health` public for container probes while protecting all other `/actuator/**` endpoints (including `/actuator/prometheus` and `/actuator/metrics`) with constant-time `X-Admin-Token` or `Authorization: Bearer <adminToken>` validation.
