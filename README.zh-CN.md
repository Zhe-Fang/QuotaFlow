<div align="center">

# QuotaFlow

**多租户 OpenAI 兼容 AI API 网关与实时微美元计量计费平台**

Redis Lua 两阶段计费 · SSE 断连按实结算 · Outbox 可靠账本 · Keyset 深分页

[![CI](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml)
[![Java 21](https://img.shields.io/badge/Java-21-5382A1)](pom.xml)
[![React 19](https://img.shields.io/badge/React-19-087EA4?logo=react&logoColor=white)](frontend/package.json)
[![Docker Compose](https://img.shields.io/badge/Docker-Compose-1868DB?logo=docker&logoColor=white)](docker/docker-compose.full.yml)
[![Tests](https://img.shields.io/badge/测试-111%20通过-526780)](docs/benchmarks/BENCHMARK.md)
[![License: MIT](https://img.shields.io/badge/License-MIT-326A5A)](LICENSE)

[English](README.md) | **简体中文**

[端到端演示](#端到端演示) · [一次请求怎么流转](#一次请求怎么流转) · [控制台与监控](#控制台与可观测性) · [实测基准](#实测基准与-ci-门禁) · [与 DataPilot 联动](#与-datapilot-联动接入) · [快速启动](#快速启动)

</div>

---

![QuotaFlow 全链路演示：总览仪表盘、SSE 流式调用、主备切流、暗色账本与请求明细抽屉](docs/assets/quotaflow-demo.gif)

**只需修改 2 行代码**，任何兼容 OpenAI 协议的客户端即可接入 QuotaFlow，获得统一 API Key 鉴权、RPM+TPM 双维限流、并发预扣零超扣与按实结算的微美元计费（JSON + SSE `stream=true`）、三态熔断故障切换与不可变账本（**4 个 Spring Boot 微服务 + 1 个 React 19 控制台**）。

## 端到端演示

上方动图截取自本地真实全栈环境（`quotaflow-gateway` + 3 个后端微服务 + MySQL 8.4 + Redis 7.4 + RabbitMQ 3.13 + Nacos 2.4，内置 Mock 上游）。

| 步骤 | 画面 | 重点观察 |
| :--- | :--- | :--- |
| 1 | 总览仪表盘（浅色） | 实时 KPI、主备 P50/P95 延迟分布、模型占比与 Redis/MySQL 钱包快照 |
| 2 | Playground（`stream=true`） | 流式 SSE 输出（含 `stream_options.include_usage`）与实时微美元扣费回执 |
| 3 | 主备故障切换 | `[SIMULATE_PRIMARY_FAIL]` 自动切至 `mock-backup`，调用方无感返回 HTTP `200` |
| 4 | 调用账本（深色） | Keyset 游标分页（`id < cursorId`），避免深 `OFFSET` 回表与 `COUNT(*)` |
| 5 | 请求明细抽屉 | 完整展示「预扣 → 实扣 → 退还」（`$0.000795 → $0.000339`，退还 `+$0.000456`） |

---

## 一次请求怎么流转

整体克制在 **1 个公共契约模块 + 4 个核心微服务**，严格采用 **Database-per-Service** 三库隔离（3 套 Flyway 版本化 MySQL 8.4 Schema）：

```mermaid
flowchart TB
    Client["OpenAI SDK / AI 应用 / Web 控制台"]
    Gateway["quotaflow-gateway (:8080)<br/>L1 Caffeine + L2 Redis Pub/Sub · RPM + TPM · Actuator WebFilter"]
    Tenant["quotaflow-tenant-service (:8081)<br/>租户 · SHA-256 Key · 模型定价 · 上游渠道"]
    Billing["quotaflow-billing-service (:8082)<br/>Lua 预扣/结算 · SSE 按实结算 · 三态熔断 · SKIP LOCKED Outbox"]
    Ledger["quotaflow-ledger-service (:8083)<br/>双层幂等消费 · Keyset 分页 · DLQ 回放 · 延迟回滚"]
    Upstream["上游大模型渠道<br/>内置 Mock 主备 · 任意 OpenAI 兼容端点"]

    Redis[("Redis 7.4")]
    MQ[["RabbitMQ 3.13"]]
    MySQL[("MySQL 8.4 (3 Schemas)")]
    Nacos(("Nacos 2.4"))

    Client -->|"POST /v1/chat/completions<br/>GET /v1/models"| Gateway
    Gateway -.->|"Cache Miss / Pub/Sub"| Tenant
    Gateway -->|"lb://quotaflow-billing-service"| Billing
    Billing -->|"L1 路由缓存 / OpenFeign"| Tenant
    Billing -->|"OpenFeign 账实对账"| Ledger
    Billing -->|"优先健康渠道 / 切备"| Upstream

    Gateway <--> Redis
    Tenant <--> Redis
    Billing <--> Redis
    Ledger <--> Redis
    Billing -->|"Outbox + 180s 延迟守卫"| MQ
    MQ -->|"手动 ACK + DLQ"| Ledger
    Tenant & Billing & Ledger --> MySQL
    Gateway & Tenant & Billing & Ledger -.-> Nacos
```

沿着一条 `POST /v1/chat/completions` 请求走完全链路：

1. **边缘鉴权与双维限流（`gateway`）**：通过 **Caffeine L1 → Redis L2 → Tenant L3** 校验 API Key（禁用 Key 时经 Redis Pub/Sub 毫秒级驱逐全节点 L1），剥离可伪造内部头，并执行原子 Lua **RPM**（ZSET 滑窗）+ **TPM**（O(1) 令牌桶）双维限流。`/actuator/health` 保持公开用于探活，`/actuator/prometheus` 等管理端点由独立的 `ActuatorSecurityWebFilter` 保护。
2. **路由缓存与两阶段预扣（`billing`）**：通过 **30s L1 Caffeine 路由缓存**（定价/渠道变更经 Pub/Sub 实时失效）读取单价与渠道；`quota_reserve.lua` 以整数 `long` 微美元原子预扣（冷启动在 Redisson `RLock` 下扣除在途预扣后回源水合），并投递 **180s RabbitMQ TTL+DLX** 延迟回滚守卫。
3. **三态熔断与 SSE 断连按实结算（`billing`）**：Redis 三态熔断器（`CLOSED → OPEN → HALF_OPEN`，`SET NX EX` 单探测防惊群）在首包前失败时自动切备或全额回滚；若客户端在流式吐出部分 Token 后强断，则按已交付 Token 以 `PARTIAL` 状态结算且不误伤上游健康度。
4. **原子结算与 Outbox 可靠投递（`billing` → `MQ`）**：`quota_settle.lua` 按真实用量多退少补（当实耗大于预扣或超时退还后慢请求迟到触发 `SETTLED_LATE` 时，允许短暂结算后欠费以避免白嫖资损，同时阻断后续新请求直至充值）。两阶段 `FOR UPDATE SKIP LOCKED` Outbox Relay 抢占 `PROCESSING` 租约后带 Broker Confirm 投递 RabbitMQ。
5. **双层幂等账本与校准（`ledger`）**：手动 ACK 消费端通过 Redis `SET NX`（DB 瞬时异常时自动清理键以保 DLQ 回放不丢单）+ MySQL `uk_request_id` 双层去重，提供 O(log N) **Keyset 游标分页**、**DLQ 安全回放** 与确定性 OpenFeign 账实对账。

> **已知工程边界（详见 [docs/design-decisions.md](docs/design-decisions.md)）**：
> - 并发**预扣准入阶段**保证零超扣（余额不足返回 `402`）；**结算阶段**在实耗超预扣或 `SETTLED_LATE` 补偿两种边界场景下允许短暂负余额（见 ADR-001）。
> - 当前执行顺序为 `Redis 结算 → MySQL 写 billing_outbox → RabbitMQ`：Outbox 保障落库 MySQL 后到 MQ 的可靠投递，Redis 与 MySQL 之间仍存在窄宕机窗口，由后续对账策略兜底（见 ADR-007）。
> - 完整时序图、表结构与 API 契约：[docs/architecture.md](docs/architecture.md) · [docs/openapi.yaml](docs/openapi.yaml)。

---

## 控制台与可观测性

| 总览仪表盘 · 浅色模式（核心 KPI、主备延迟 P50/P95 分布、模型占比、租户余额校准） |
| :---: |
| ![QuotaFlow 总览浅色](docs/assets/console-overview-light.png) |

| 调用账本与请求明细抽屉 · 深色模式（游标分页 + 预扣 → 实扣 → 退还全链路对账） |
| :---: |
| ![QuotaFlow 账本深色](docs/assets/console-ledger-dark.png) |

| Prometheus + Grafana 实时监控大盘（`docker/docker-compose.observability.yml` · 实测抓取曲线） |
| :---: |
| ![QuotaFlow Grafana 监控大盘](docs/assets/grafana-observability.png) |

---

## 实测基准与 CI 门禁

所有指标均可通过本地脚本复现，并在 [GitHub Actions CI](.github/workflows/ci.yml) 中拉起真实 `mysql:8.4`、`redis:7.4-alpine` 与 `rabbitmq:3.13-alpine` 容器验证。完整表格与原始 `EXPLAIN ANALYZE` 见 [docs/benchmarks/BENCHMARK.md](docs/benchmarks/BENCHMARK.md)。

| 验证维度 | 实测基线 |
| :--- | :--- |
| **GitHub Actions 真实容器 CI** | **83 项后端单测 + 18 项真实中间件集成测试（`*IT.java`）+ 10 项前端 Vitest（共 111 项）全绿通过**，含 ESLint 与多目标 Docker 构建验证 |
| **JaCoCo 合并行覆盖率** | 总计 **75.55%**（`1,941 / 2,569`；`gateway` **85.00%** · `common` **83.72%** · `ledger` **83.38%** · `billing` **73.96%** · `tenant` **63.64%**，`jacoco:check` 模块底线 `>= 60%`） |
| **MySQL 8.4 20 万行深分页对比** | `OFFSET 90,000`：**95.20 ms**（扫 90,020 行）→ Keyset 游标：**0.050 ms**（扫 40 行），实测提速 **1,904x** |
| **路由缓存优化前后对比（实测）** | Billing L1 Caffeine + Pub/Sub 失效（**命中率 99.2%**，Feign 调用 `133 → 1`）：**40 并发吞吐 `67.34 → 91.52 req/s`（+35.9%）**，**P95 `246 → 147 ms`（-40.2%）**，资金 **0 漂移** |
| **故障注入与并发集成验证** | **50 线程 Lua 预扣**（`10 成功 / 40 不足 / 余额归 0`）、**8 线程 Redisson 充值幂等**、**双并发 `SKIP LOCKED` 3+3 互斥**、**6 并发半开单探测**、**SSE `PARTIAL` 部分结算**、**Pub/Sub L1 失效**、**O(1) TPM 令牌桶**、**DLQ 安全回放** |

> *范围说明*：压测基于单机 Docker 与内置 Mock 上游验证并发正确性、SQL 执行计划与账实零漂移，不代表跨机房集群吞吐或公网大模型网络延迟。

---

## 快速启动

### 方式一：全栈 Docker Compose

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml up --build -d

# 可选：同时启动 Prometheus (:9090) + 预置 Grafana (:3000) 监控大盘
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml -f docker/docker-compose.observability.yml up --build -d
```

macOS / Linux 可直接使用根目录 [Makefile](Makefile)（`make up` / `make up-observability` / `make verify` / `make e2e` / `make frontend-check` / `make demo`）。

### 方式二：本地开发启动（JDK 21+ & Docker Desktop）

> MySQL 映射到宿主机 **`3307`** 端口避免与本机 `3306` 冲突；项目内置 Maven Wrapper（`mvnw` / `mvnw.cmd`）。

```powershell
.\scripts\start-infra.ps1
.\scripts\start-services.ps1
```

启动完成后访问：
- **运维控制台**：`http://localhost:8080/`（本地默认管理口令 `qf_admin_local_2026`，配置见 [`.env.example`](.env.example)）
- **Grafana / Prometheus**（启用监控编排后）：`http://localhost:3000/`（`admin` / `quotaflow_grafana`，默认开启匿名只读）· `http://localhost:9090/`
- **Nacos / RabbitMQ**：`http://localhost:8848/nacos` · `http://localhost:15672`（`quotaflow` / `quotaflow_mq_pass`）

### 一键验收与压测

```powershell
.\mvnw.cmd verify -Pintegration-tests -B     # 单测 + 真实中间件 IT + JaCoCo 门禁
.\scripts\verify-e2e.ps1                     # macOS/Linux: bash ./scripts/verify-e2e.sh
.\scripts\bench-deep-pagination.ps1          # 20 万行 MySQL 8.4 深分页对比
.\scripts\load-test.ps1 -Requests 50 -Concurrency 25
python .\examples\openai_client_demo.py
```

### 2 行代码接入 OpenAI SDK

内置演示账号：
- **演示租户 #1**（`60 RPM`，初始 `$10.00`）：`qf_live_datapilot_demo_key_2026`
- **演示租户 #2**（`5 RPM`，初始 `$0.50`，便于测试 `429` 与低余额告警）：`qf_live_demolab_rate_test_2026`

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

## 与 DataPilot 联动接入

QuotaFlow 已与配套数据分析 Agent 项目 **[DataPilot](https://github.com/Zhe-Fang/DataPilot)** 完成面向真实 **DeepSeek（`deepseek-flash`）** 上游的端到端联合验收（禁用 Mock 渠道、不使用 Pro 模型）。

```text
DataPilot 智能分析 → QuotaFlow 网关 → DeepSeek 真实推理 → DSL / 断网 Python 沙箱 → Token 计量与零漂移账本
```

![DataPilot × QuotaFlow 联合演示](docs/assets/datapilot-quotaflow-demo.gif)

| 验收维度 | 真实联调实测结果 |
|---|---|
| 路由与实际消耗 | **16 / 16** 请求命中 `deepseek-live`，实扣 **`10,465 μUSD`（`$0.010465` / 上限 `$0.15`）** |
| 账实一致性 | `0` 缺失 / `0` 重复 / **`driftMicroUsd = 0`**（`$0.15 → $0.139535`，Redis / MySQL / 账本一致） |
| 独立 SSE 与沙箱 | 单独验证 1 笔 `stream=true`（`23` 个分片，`15 μUSD`）；**20/20** `agent-sandbox:m1` 容器 `exit=0`、`cleanup=true` |
| 三方费用区分 | 未取整表价估算 `$0.01045020`（15 次 DataPilot `Decimal` 估算 `$0.01043640` + 1 次独立 SSE `$0.00001380`）vs QuotaFlow 整数 `ceil` `10,465 μUSD`（`+14.80 μUSD`）；未拉取厂商账单（表价未含缓存折扣） |
| 如实保留的问题 | 财报 Q1 因模型使用 `lt` 而非 `lte` 漏计 `2025-11-02` 当日 `2025Q3`（由 DataPilot 独立跟进修复与复测）；销售 3 题数值全部匹配（`6` 单、中位 `300,000`、P90 `450,000`） |

> **完整公开报告**：见 [`docs/datapilot-joint-eval.md`](docs/datapilot-joint-eval.md)（两个仓库共同引用的单一事实源），含全量 16 笔 `X-Request-Id` 对账表、与历史直连基线的对比以及统计口径说明（客户端与服务端计时差、缓存命中率归因边界与 `N=1` 采样随机性说明）。

DataPilot 接入本地 QuotaFlow 网关的 `.env` 参考配置：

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

> *对接说明*：QuotaFlow 默认配置内置 `mock://` 上游，跑真实推理需禁用 Mock 并注册真实 OpenAI 兼容渠道；经本机 `127.0.0.1` 网关访问付费模型时，须显式配置输入/输出单价，DataPilot 才会启用本地预算估算。

---

## 仓库目录与文档导航

```text
QuotaFlow/
├── quotaflow-common/           # 公共契约、MicroUsd 整数金额、SHA-256 工具、共享 Lua 脚本
├── quotaflow-gateway/          # Spring Cloud Gateway：ActuatorWebFilter、L1/L2 鉴权、Lua RPM/TPM 限流
├── quotaflow-tenant-service/   # 租户、API Key 哈希、模型定价、上游渠道与 Pub/Sub 失效广播
├── quotaflow-billing-service/  # L1 路由缓存、两阶段 Lua 计费、SSE 代理、三态熔断、SKIP LOCKED Outbox
├── quotaflow-ledger-service/   # 双层幂等 MQ 消费、180s TTL+DLX 超时回滚、Keyset 游标账本与 DLQ
├── frontend/                   # React 19 + TypeScript + Vite 控制台（含 ESLint / Vitest / 本地演示模式）
├── docker/                     # 中间件、全栈及 Prometheus/Grafana 监控编排
├── scripts/                    # 启停、E2E（PowerShell + Bash）、压测与 20 万行深分页脚本
├── examples/                   # OpenAI 协议 Python 直连示例（非流式 + SSE）
├── Dockerfile                  # 多目标构建模板（backend + gateway）
├── Makefile                    # 跨平台快捷命令
├── CHANGELOG.md                # 版本变更日志
└── docs/
    ├── architecture.md         # 全链路时序图、服务边界与三库隔离
    ├── design-decisions.md     # 架构权衡 ADR（含 ADR-007 跨存储一致性窗口）与瓶颈复盘
    ├── openapi.yaml            # OpenAPI 3.0.3 接口契约
    ├── datapilot-joint-eval.md # DataPilot × DeepSeek 真实联调报告与 16 笔全量对账
    ├── benchmarks/BENCHMARK.md # 压测、路由缓存优化对比、20 万行 SQL 与覆盖率报告
    └── assets/                 # 演示动图、控制台截图、联调素材与 Grafana 实时大盘
```

## License

本项目采用 [MIT License](LICENSE) 开源。
