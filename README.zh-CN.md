<div align="center">

# QuotaFlow

**多租户 AI API 网关 · 实时微美元计量计费微服务底座**

Redis Lua 两阶段预扣/结算 · SSE 流式计费 · Redisson 锁与账实对账 · 20 万行 MySQL 游标深分页调优 · Outbox 与延迟队列兜底

[![CI](https://github.com/lifuxiaojiedegou/QuotaFlow/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/lifuxiaojiedegou/QuotaFlow/actions/workflows/ci.yml)
[![Java 21 + Spring Boot 3.5](https://img.shields.io/badge/Backend-Java%2021%20%2B%20Spring%20Boot%203.5%20%2B%20Spring%20Cloud%202025-6DB33F?logo=springboot&logoColor=white)](pom.xml)
[![React 19 + TypeScript](https://img.shields.io/badge/Console-React%2019%20%2B%20TypeScript%20%2B%20Vite-61DAFB?logo=react&logoColor=black)](frontend/package.json)
[![Tests](https://img.shields.io/badge/Tests-36%20单测%20%2B%2012%20真实中间件集成-2EA043)](.github/workflows/ci.yml)
[![JaCoCo Line Coverage](https://img.shields.io/badge/JaCoCo%20行覆盖率-69.29%25%20(计费%2077.84%25)-2EA043)](docs/benchmarks/BENCHMARK.md)
[![MySQL 8.4 200K Pagination](https://img.shields.io/badge/20万行深分页-95.2ms%20%E2%86%92%200.05ms-2EA043)](docs/benchmarks/BENCHMARK.md)
[![Docker Compose](https://img.shields.io/badge/Deploy-Docker%20Compose-2496ED?logo=docker&logoColor=white)](docker/docker-compose.full.yml)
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
    Gateway["quotaflow-gateway (:8080)<br/>API Key 鉴权 · X-Admin-Token · Lua 滑动窗口限流 · 防伪造头"]
    Tenant["quotaflow-tenant-service (:8081)<br/>租户 · Key(SHA-256) · 模型定价 · 上游渠道 · Cache Aside"]
    Billing["quotaflow-billing-service (:8082)<br/>Lua 两阶段计费 · SSE 流式透传 · 渠道熔断 · Outbox · Redisson 对账"]
    Ledger["quotaflow-ledger-service (:8083)<br/>双层幂等消费 · Keyset 游标分页 · 告警冷却 · 超时回滚 · DLQ"]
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

    Billing -->|"Outbox 可靠投递<br/>+ 60s 延迟回滚守卫"| MQ
    MQ -->|"手动 ACK + 死信兜底"| Ledger

    Tenant --> MySQL
    Billing --> MySQL
    Ledger --> MySQL
    Gateway -.-> Nacos
    Tenant -.-> Nacos
    Billing -.-> Nacos
    Ledger -.-> Nacos
```

> 完整服务边界、全链路时序图与表结构设计：[docs/architecture.md](docs/architecture.md)。

---

## 为什么这样设计？

QuotaFlow 不止步于简单转发代理，而是针对多租户 AI 计费中 6 类真实生产故障模式给出可验证的工程实现：

| 生产故障模式 | 常见 Demo / 单机方案痛点 | QuotaFlow 落地实现与实测结果 |
| :--- | :--- | :--- |
| **高并发超扣与浮点精度漂移** | 应用内存读改写余额，且用 `double` 计算金额产生精度误差 | 统一使用 `long` 微美元整数（`1 USD = 1,000,000`）+ 三段式原子 Lua 脚本（`reserve` → `settle` → `rollback`）；**50 线程极限并发抢扣**精确 **10 成功 / 40 余额不足 / 余额精确归 0** |
| **并发充值“锁先于事务提交释放”** | 方法级 `@Transactional` 包在 Redisson 锁外层，放锁时尚未提交导致重复入账 | 使用 **Redisson `RLock` 严格包裹 `TransactionTemplate`**（先提交 MySQL、再增量更新 Redis、最后释放锁）+ `topup_ref` 唯一约束；通过 **8 线程并发重复充值真实集成测试** |
| **上游调用中途宕机导致冻结额度泄漏** | 预扣后服务崩溃，冻结余额无人释放 | 每次预扣同步投递 `ReserveTimeoutEvent` 至 RabbitMQ **TTL+DLX 延迟队列（60s）**；超时后由 `ReserveTimeoutConsumer` 幂等执行 `quota_rollback.lua` 自动退还 |
| **MQ 瞬断丢账单或重试重复入账** | 结算后直接发 MQ 遇抖动丢消息；重复投递导致账本多记 | 引入本地消息表 `billing_outbox` + `@Scheduled` 指数退避补发；消费端采用 **Redis `SET NX` + MySQL `uk_request_id` 双层幂等**、手动 ACK 与死信队列 DLQ |
| **海量调用账本深分页卡顿** | `ORDER BY occurred_at DESC LIMIT 20 OFFSET 90000` 大量回表丢弃并额外执行 `COUNT(*)` | Flyway V2 建立联合索引 `(tenant_id, id DESC)`，接口改用 **Keyset 游标分页**（`id < cursorId`，`limit+1` 判定 `hasMore`）；MySQL 8.4 **20 万行** `EXPLAIN ANALYZE` 实测 `OFFSET 90K` 从 **95.20 ms（扫 90,020 行）→ 0.050 ms（扫 40 行），提速 1,904x** |
| **Redis 意外宕机丢 AOF 引发账实偏差** | Redis 热余额与持久账单漂移后难以发现与恢复 | 定时 Checkpoint 将发生变化的 Redis 余额回写 MySQL；提供 `POST /api/billing/wallets/{id}/reconcile?autoRepair=true` 经 OpenFeign 按 `totalTopup - ledgerTotalCost` 核对并锁内一键修平 |

---

## 控制台预览

截取自干净的本地 Docker 全栈演示环境（0 控制台报错，支持瑞士浅色 / 锌灰深色双主题）：

| 总览仪表盘 · 浅色模式（核心 KPI、主备延迟 P50/P95 分布、模型占比、租户余额校准） |
| :---: |
| ![QuotaFlow 总览浅色](docs/assets/console-overview-light.png) |

| 调用账本与请求明细抽屉 · 深色模式（游标分页 + 预扣 → 实扣 → 退还全链路对账） |
| :---: |
| ![QuotaFlow 账本深色](docs/assets/console-ledger-dark.png) |

---

## 实测基准与 CI 门禁

所有指标均可在本地脚本一键复现，并在 [GitHub Actions CI](.github/workflows/ci.yml) 中拉起真实 `mysql:8.4`、`redis:7.4-alpine` 与 `rabbitmq:3.13-alpine` 容器自动验证。完整压测数据与原始 `EXPLAIN ANALYZE` 见 [docs/benchmarks/BENCHMARK.md](docs/benchmarks/BENCHMARK.md)：

| 验证维度 | 实测基线 |
| :--- | :--- |
| **GitHub Actions 真实容器 CI** | **36 项单元测试 + 12 项真实中间件集成测试（`*IT.java`）全绿通过** |
| **JaCoCo 合并行覆盖率** | 总计 **69.29%**（`billing` **77.84%** · `gateway` **72.18%** · `ledger` **69.62%** · `tenant` **57.42%**） |
| **MySQL 8.4 20 万行深分页对比** | `OFFSET 90,000`：**95.20 ms**（扫 90,020 行）→ Keyset 游标：**0.050 ms**（扫 40 行），实测提速 **1,904x** |
| **多梯度并发压测（10 / 25 / 40 并发）** | 单机 Docker + Mock 上游最高 **79.78 req/s**（P95 `171 ms`），每轮实扣合计 == Redis 余额差（**0 误差**） |
| **流式 SSE 与渠道熔断切换** | `stream=true` 自动透传 `stream_options.include_usage=true`（老上游 400 自动降级）；连续失败 3 次触发 30s 冷却自动切备渠道 |

> *诚实边界说明*：本地压测基于单机 Docker 与内置 Mock 上游验证并发正确性、SQL 执行计划与资金零漂移，不代表跨机房集群极限吞吐或公网真实大模型网络延迟。

---

## 快速启动

### 方式一：全栈 Docker Compose 一键启动（无需本地 JDK）

```bash
docker compose -f docker/docker-compose.yml -f docker/docker-compose.full.yml up --build -d
```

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
- **Nacos 注册中心**：`http://localhost:8848/nacos`
- **RabbitMQ 控制台**：`http://localhost:15672`（账号 `quotaflow` / 密码 `quotaflow_mq_pass`）

### 一键运行验收与压测脚本

```powershell
# 全量单测 + 真实中间件集成测试 + JaCoCo 覆盖率报告
.\mvnw.cmd verify -Pintegration-tests -B

# 全链路 E2E 验收（管理鉴权 / 模型发现 / SSE 流式 / 409 幂等 / 故障切换 / 全挂回滚 / 429 限流 / 异步账本）
.\scripts\verify-e2e.ps1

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
├── docker/                     # docker-compose.yml（中间件）& docker-compose.full.yml（全栈容器化）
├── scripts/                    # 启停、E2E 验收、并发资金压测、20 万行 MySQL 深分页对比脚本
├── examples/                   # OpenAI 协议 Python 直连示例（非流式 + SSE）
├── Dockerfile                  # 参数化多阶段构建模板（构建全部 4 个微服务镜像）
└── docs/
    ├── architecture.md               # 服务边界、全链路时序图与数据库隔离设计
    ├── benchmarks/BENCHMARK.md       # 实测压测、20 万行 SQL 调优与覆盖率报告
    └── assets/                       # 控制台亮/暗双主题预览图
```

---

## License

本项目采用 [MIT License](LICENSE) 开源。
