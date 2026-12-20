<div align="center">

# QuotaFlow

**多租户 AI API 网关 · 实时微美元计量计费微服务底座**

Redis Lua 两阶段预扣/结算 · SSE 断连防白嫖部分结算 · Java 21 虚拟线程 · 多实例 `SKIP LOCKED` Outbox · 三态半开熔断器 · Caffeine+Redis Pub/Sub 多级缓存 · RPM+TPM 双维限流

[![CI](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Zhe-Fang/QuotaFlow/actions/workflows/ci.yml)
[![Java 21 + Spring Boot 3.5](https://img.shields.io/badge/Backend-Java%2021%20%2B%20Spring%20Boot%203.5%20%2B%20Spring%20Cloud%202025-6DB33F?logo=springboot&logoColor=white)](pom.xml)
[![React 19 + TypeScript](https://img.shields.io/badge/Console-React%2019%20%2B%20TypeScript%20%2B%20Vite-61DAFB?logo=react&logoColor=black)](frontend/package.json)
[![Tests](https://img.shields.io/badge/Tests-83%20单测%20%2B%2018%20IT%20%2B%2010%20前端-2EA043)](.github/workflows/ci.yml)
[![JaCoCo Line Coverage](https://img.shields.io/badge/JaCoCo%20行覆盖率-75.55%25%20(网关%2085.00%25%20%C2%B7%20公共%2083.72%25%20%C2%B7%20账本%2083.38%25)-2EA043)](docs/benchmarks/BENCHMARK.md)
[![MySQL 8.4 200K Pagination](https://img.shields.io/badge/20万行深分页-95.2ms%20%E2%86%92%200.05ms-2EA043)](docs/benchmarks/BENCHMARK.md)
[![Docker Compose](https://img.shields.io/badge/Deploy-Docker%20Compose-2496ED?logo=docker&logoColor=white)](docker/docker-compose.full.yml)
[![Live Demo](https://img.shields.io/badge/在线预览-GitHub%20Pages%20(交互式)-2563EB?logo=githubpages&logoColor=white)](https://zhe-fang.github.io/QuotaFlow/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[English](README.md) | **简体中文**

[系统架构](#系统架构) · [为什么这样设计](#为什么这样设计) · [控制台预览](#控制台预览) · [实测基准与 CI 门禁](#实测基准与-ci-门禁) · [快速启动](#快速启动) · [目录与文档](#仓库目录与文档导航)

</div>

---

> **项目概览**：面向多租户大模型调用的 OpenAI 兼容 API 网关与实时计量计费微服务系统。任何兼容 OpenAI 协议的客户端只需修改 `base_url` 与 `api_key`（**2 行代码零侵入接入**），即可获得统一鉴权、滑动窗口限流、零超支微美元原子计费（JSON + SSE `stream=true`）、熔断式多渠道故障切换、Outbox 不可变账本、Keyset 深分页与账实自动校准能力。

---

## 系统架构

整体克制在 **1 个公共契约模块 + 4 个核心微服务**，严格采用 **Database-per-Service** 三库隔离（3 套 Flyway 版本化 MySQL 8.4 Schema）：

```mermaid
flowchart TB
    Client["OpenAI SDK / AI 应用 / Web 控制台"]
    Gateway["quotaflow-gateway (:8080)<br/>Caffeine L1 + Redis L2 Pub/Sub · Lua RPM + TPM · 防伪造头 · Prometheus"]
    Tenant["quotaflow-tenant-service (:8081)<br/>租户 · Key(SHA-256) · Pub/Sub 失效广播 · 定价 · 渠道 · 虚拟线程"]
    Billing["quotaflow-billing-service (:8082)<br/>Lua 预扣/结算 · SSE 断连部分计费 · 三态熔断 · SKIP LOCKED Outbox · 虚拟线程"]
    Ledger["quotaflow-ledger-service (:8083)<br/>双层幂等消费 · Keyset 分页 · DLQ 安全回放 · 延迟回滚 · MDC 链路"]
    Upstream["Upstream LLM Channels<br/>内置 Mock 主备渠道 · 任意 OpenAI 兼容上游"]

    Redis[("Redis 7.4<br/>Lua 原子账本 · ZSET 限流 · 熔断冷却")]
    MQ[["RabbitMQ 3.13<br/>Usage Topic · TTL+DLX 延迟队列 · DLQ"]]
    MySQL[("MySQL 8.4 (3 Schemas)<br/>quotaflow_tenant · quotaflow_billing · quotaflow_ledger")]
    Nacos(("Nacos 2.4<br/>服务注册与发现"))

    Client -->|"POST /v1/chat/completions<br/>GET /v1/models"| Gateway
    Gateway -.->|"Cache Miss / WebClient"| Tenant
    Gateway -->|"lb://quotaflow-billing-service"| Billing
    Billing -->|"OpenFeign 路由/定价"| Tenant
    Billing -->|"OpenFeign 账实对账"| Ledger
    Billing -->|"优先健康渠道 / 故障切换"| Upstream

    Gateway <--> Redis
    Tenant <--> Redis
    Billing <--> Redis
    Ledger <--> Redis

    Billing -->|"Outbox 可靠投递<br/>+ 180s 延迟回滚守卫"| MQ
    MQ -->|"手动 ACK + 死信兜底"| Ledger

    Tenant --> MySQL
    Billing --> MySQL
    Ledger --> MySQL
    Gateway -.-> Nacos
    Tenant -.-> Nacos
    Billing -.-> Nacos
    Ledger -.-> Nacos
```

> 完整服务边界、全链路时序图与表结构设计：[docs/architecture.md](docs/architecture.md) · OpenAPI 3.0 契约：[docs/openapi.yaml](docs/openapi.yaml) · 架构权衡 ADR 与压测瓶颈复盘：[docs/design-decisions.md](docs/design-decisions.md)。

---

## 为什么这样设计？

QuotaFlow 不止步于简单转发代理，而是直面多租户 AI 网关在线上高并发运行时的 **10 类真实生产故障模式**，每项均有可验证源码与真实中间件集成测试兜底：

| 生产故障模式 | 常见 Demo / 朴素代理痛点 | QuotaFlow 落地实现与实测结果 |
| :--- | :--- | :--- |
| **高并发超扣与浮点精度漂移** | 应用内存读改写余额，且用 `double` 计算金额产生精度误差 | 统一使用 `long` 微美元整数（`1 USD = 1,000,000`）+ 三段式原子 Lua 脚本（`reserve` → `settle` → `rollback`）；**50 线程极限并发抢扣**精确 **10 成功 / 40 余额不足 / 余额精确归 0** |
| **SSE 半路断连白嫖资损 & 慢上游拖垮线程池** | 客户端吐出 2K Token 后强断，`IOException` 触发全额回滚且误伤上游熔断；长连接 SSE 很快打满 Tomcat 200 线程 | 精准区分「首包前上游失败（切备/全额回滚）」与「吐出部分 Token 后客户端断开（`ClientDisconnectDuringStreamException` → **`PARTIAL` 按实部分结算**，不误判上游故障）」；全服务启用 **Java 21 虚拟线程** + 共享连接池 `HttpClient` 隔离长连接 |
| **多副本 Outbox 重复抢单 & InnoDB 锁放大** | 多实例同时扫出相同 `PENDING` 行重复投递；`OR` + `ORDER BY id` 触发 `Using filesort` 锁死整表 | 2-Phase Claim（短事务抢占 `PROCESSING` + 30s 租约，网络发送不占 DB 锁），使用 `FORCE INDEX (idx_outbox_status_retry)` 按 `(status, next_retry_at, id)` 索引顺序执行 **`FOR UPDATE SKIP LOCKED`**；实测双并发事务 **3+3 完全互斥零阻塞**，配套 **DLQ 查询与安全回放接口**（修复失败回滚 Redis 去重键漏删隐患） |
| **熔断冷却到期瞬间的恢复惊群雪崩** | 冷却 TTL 到期后所有并发请求瞬间打回刚恢复的上游，二次打挂 | Redis 分布式三态熔断器（`CLOSED → OPEN → HALF_OPEN`），半开态通过 `SET NX EX` **全局仅放行 1 个探测请求**，探测失败则指数退避冷却（`30s → 60s → 120s → 240s → 300s`）；**6 并发半开测试**实测 **1 探测 / 5 快速切备** |
| **大模型超长上下文击穿单维 RPM & 热 Key 打满 Redis** | 单条 80K Token 请求绕过 RPM 限流打爆上游配额；每次鉴权均穿透网络查 Redis | **两阶段 RPM（Lua ZSET 滑窗）+ TPM（Lua O(1) 令牌桶）双维限流**——网关入口基于 `Content-Length` 零拷贝预估准入，结算后回补扣减真实 `completion_tokens`；**Caffeine L1（随机抖动 TTL）+ Redis L2 + Redis Pub/Sub 实时失效广播**（禁用 Key 毫秒级全节点清除 L1） |
| **并发充值“锁先于事务提交释放”** | 方法级 `@Transactional` 包在 Redisson 锁外层，放锁时尚未提交导致重复入账 | 使用 **Redisson `RLock` 严格包裹 `TransactionTemplate`**（先提交 MySQL、再增量更新 Redis、最后释放锁）+ `topup_ref` 唯一约束；通过 **8 线程并发重复充值真实集成测试** |
| **上游调用中途宕机导致冻结额度泄漏** | 预扣后服务崩溃，冻结余额无人释放 | 每次预扣同步投递 `ReserveTimeoutEvent` 至 RabbitMQ **TTL+DLX 延迟队列（180s）**；超时后由 `ReserveTimeoutConsumer` 幂等执行共享 `quota_rollback.lua`（`ROLLED_BACK_TIMEOUT`）自动退还 |
| **海量调用账本深分页卡顿** | `ORDER BY occurred_at DESC LIMIT 20 OFFSET 90000` 大量回表丢弃并额外执行 `COUNT(*)` | Flyway V2 建立联合索引 `(tenant_id, id DESC)`，接口改用 **Keyset 游标分页**（`id < cursorId`，`limit+1` 判定 `hasMore`）；MySQL 8.4 **20 万行** `EXPLAIN ANALYZE` 实测 `OFFSET 90K` 从 **95.20 ms（扫 90,020 行）→ 0.050 ms（扫 40 行），提速 1,904x** |
| **Redis 意外宕机丢 AOF 引发账实偏差** | Redis 热余额与持久账单漂移后难以发现与恢复 | 定时 Checkpoint 将发生变化的 Redis 余额回写 MySQL；提供 `POST /api/billing/wallets/{id}/reconcile?autoRepair=true` 经 OpenFeign 按 `totalTopup - ledgerTotalCost` 核对并锁内一键修平 |
| **跨微服务异步链路排障盲区** | 跨 HTTP / Feign / RabbitMQ 日志无法关联，缺乏业务黄金指标 | 全链路 **SLF4J MDC**（`requestId`、`tenantId`）贯穿 Gateway → OpenFeign → Billing → RabbitMQ Header → Ledger；四服务暴露受保护的 **`/actuator/prometheus`** 黄金指标，并附带开箱即用的 **Prometheus + Grafana** 编排（`docker/docker-compose.observability.yml`） |

---

## 控制台预览与在线演示

> **[打开浏览器交互式预览](https://zhe-fang.github.io/QuotaFlow/)**（免安装纯前端内存模拟模式，支持 SSE 流式输出、主备切换、全挂回滚、充值与对账演示；在仓库 Settings → Pages 中将 Source 设为 *GitHub Actions* 即可自动部署）。

| 全链路交互动图（总览仪表盘 → SSE 流式调用 → 主备切流 → 暗色账本 → 请求明细抽屉） |
| :---: |
| ![QuotaFlow 演示动图](docs/assets/quotaflow-demo.gif) |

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

所有指标均可在本地脚本一键复现，并在 [GitHub Actions CI](.github/workflows/ci.yml) 中拉起真实 `mysql:8.4`、`redis:7.4-alpine` 与 `rabbitmq:3.13-alpine` 容器自动验证。完整压测数据与原始 `EXPLAIN ANALYZE` 见 [docs/benchmarks/BENCHMARK.md](docs/benchmarks/BENCHMARK.md)：

| 验证维度 | 实测基线 |
| :--- | :--- |
| **GitHub Actions 真实容器 CI** | **83 项后端单测 + 18 项真实中间件集成测试（`*IT.java`）+ 10 项前端 Vitest（共 111 项）全绿通过**，含 ESLint 与多目标 Docker 构建验证 |
| **JaCoCo 合并行覆盖率** | 总计 **75.55%**（`1,941 / 2,569`；`gateway` **85.00%** · `common` **83.72%** · `ledger` **83.38%** · `billing` **73.96%** · `tenant` **63.64%**，`jacoco:check` 模块底线 `>= 60%`） |
| **MySQL 8.4 20 万行深分页对比** | `OFFSET 90,000`：**95.20 ms**（扫 90,020 行）→ Keyset 游标：**0.050 ms**（扫 40 行），实测提速 **1,904x** |
| **路由缓存优化前后对比（实测）** | Billing L1 Caffeine + Pub/Sub 失效（**命中率 99.2%**，Feign 调用 `133 → 1`）：**40 并发吞吐 `67.34 → 91.52 req/s`（+35.9%）**，**P95 `246 → 147 ms`（-40.2%）**，资金 **0 误差** |
| **生产级故障注入与并发集成验证** | 全部真实中间件通过：**双并发 `SKIP LOCKED` 3+3 零重叠**、**6 并发半开单探测**、**SSE 断连 `PARTIAL` 部分结算**、**Pub/Sub 毫秒级 L1 驱逐**、**O(1) TPM 令牌桶**、**DLQ 安全回放** |

> *诚实边界说明*：本地压测基于单机 Docker 与内置 Mock 上游验证并发正确性、SQL 执行计划与资金零漂移，不代表跨机房集群极限吞吐或公网真实大模型网络延迟。

---

## 快速启动

### 方式一：全栈 Docker Compose 一键启动（无需本地 JDK）

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml up --build -d

# 可选：同时启动 Prometheus (:9090) + 预置 Grafana (:3000) 监控大盘
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml -f docker/docker-compose.observability.yml up --build -d
```

macOS / Linux 可直接使用根目录 [Makefile](Makefile)（`make up` / `make up-observability` / `make verify` / `make e2e` / `make frontend-check` / `make demo`）。

### 方式二：本地开发启动（JDK 21+ & Docker Desktop）

> MySQL 映射到宿主机 **`3307`** 端口避免与本机 `3306` 冲突；项目内置 Maven Wrapper（`mvnw` / `mvnw.cmd`），无需全局安装 Maven。

```powershell
# 1. 启动 MySQL 8.4 / Redis 7.4 / RabbitMQ 3.13 / Nacos 2.4
.\scripts\start-infra.ps1

# 2. 编译并启动 4 个微服务
.\scripts\start-services.ps1
```

启动完成后访问：
- **运维控制台**：`http://localhost:8080/`（本地默认管理口令 `qf_admin_local_2026`，配置见 [`.env.example`](.env.example)）
- **Grafana / Prometheus**（启用监控编排后）：`http://localhost:3000/`（`admin` / `quotaflow_grafana`，默认开启匿名只读）· `http://localhost:9090/`
- **Nacos 注册中心**：`http://localhost:8848/nacos`
- **RabbitMQ 控制台**：`http://localhost:15672`（账号 `quotaflow` / 密码 `quotaflow_mq_pass`）

### 一键运行验收与压测脚本

```powershell
# 全量单测 + 真实中间件集成测试 + JaCoCo 覆盖率报告
.\mvnw.cmd verify -Pintegration-tests -B

# 全链路 E2E 验收（PowerShell / Bash 双版本）
.\scripts\verify-e2e.ps1
# macOS / Linux: bash ./scripts/verify-e2e.sh

# 20 万行 MySQL 8.4 深分页对比（OFFSET vs Keyset 游标 + EXPLAIN ANALYZE，自动清理测试数据）
.\scripts\bench-deep-pagination.ps1

# 多并发资金一致性压测
.\scripts\load-test.ps1 -Requests 50 -Concurrency 25

# Python OpenAI 协议客户端直连演示（含流式 SSE 与主备切换）
python .\examples\openai_client_demo.py
```

### 2 行代码零侵入接入（OpenAI SDK 兼容）

内置零费用演示账号：
- **演示租户 #1**（`60 RPM`，初始 `$10.00`）：`qf_live_datapilot_demo_key_2026`
- **演示租户 #2**（`5 RPM`，初始 `$0.50`，便于快速验证 `429` 限流与低余额告警）：`qf_live_demolab_rate_test_2026`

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

## 仓库目录与文档导航

```text
QuotaFlow/
├── quotaflow-common/           # 公共契约、MicroUsd 整数金额、SHA-256 工具、OpenAI DTO
├── quotaflow-gateway/          # Spring Cloud Gateway：API Key/管理口令鉴权、Lua ZSET 限流、Web 控制台
├── quotaflow-tenant-service/   # 租户、API Key 哈希、模型定价、上游渠道与 Cache Aside 防穿透缓存
├── quotaflow-billing-service/  # 两阶段 Redis Lua 计费、SSE 代理、渠道熔断、Outbox 补偿、Redisson 对账
├── quotaflow-ledger-service/   # 双层幂等 MQ 消费、TTL+DLX 超时回滚、Keyset 游标深分页账本与告警
├── frontend/                   # React 19 + TypeScript + Vite 控制台（构建产出直出至网关静态目录）
├── docker/                     # 中间件、全栈及 Prometheus/Grafana 监控编排
├── scripts/                    # 启停、E2E（PowerShell + Bash）、压测与 20 万行深分页脚本
├── examples/                   # OpenAI 协议 Python 直连示例（非流式 + SSE）
├── Dockerfile                  # 多目标构建模板（backend 无前端构建开销 + gateway 含控制台）
├── Makefile                    # 跨平台快捷命令
├── CHANGELOG.md                # v1.0.0 版本变更日志
└── docs/
    ├── architecture.md               # 服务边界、全链路时序图与数据库隔离设计
    ├── design-decisions.md           # 架构权衡 ADR 与压测瓶颈复盘
    ├── openapi.yaml                  # OpenAPI 3.0.3 接口契约
    ├── benchmarks/BENCHMARK.md       # 实测压测、20 万行 SQL 调优与覆盖率报告
    └── assets/                       # 控制台亮/暗双主题预览图
```

---

## License

本项目采用 [MIT License](LICENSE) 开源。
