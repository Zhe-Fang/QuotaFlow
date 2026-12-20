# QuotaFlow 全栈基准压测、深分页调优与验收报告

本报告记录 QuotaFlow 在**单机本地 Docker 全栈环境**（4 个 Spring Boot 微服务 + MySQL 8.4.11 + Redis 7.4 + RabbitMQ 3.13 + Nacos 2.4.3-slim + 内置 Mock 上游）下可复现的实测数据。所有数据均来自真实脚本执行输出，**不夸大吞吐，不混同公网真实大模型网络延迟**。

## 1. 测试环境与复现脚本
- **运行时**：Windows + JDK 25.0.4 LTS（目标字节码 Java 21）+ Spring Boot 3.5.16 / Spring Cloud 2025.0.0
- **容器基础设施**：Docker Desktop（`mysql:8.4.11` 端口 `3307`、`redis:7.4-alpine` 端口 `6379`、`rabbitmq:3.13-management-alpine` 端口 `5672`、`nacos/nacos-server:v2.4.3-slim` 端口 `8848`）
- **复现命令**：
  - 全量单测 + 真实中间件集成测试：`.\mvnw.cmd verify -Pintegration-tests -B`
  - 全链路 E2E 验收：`.\scripts\verify-e2e.ps1` + `python .\examples\openai_client_demo.py`
  - 多梯度并发资金一致性压测：`.\scripts\load-test.ps1 -Requests 50 -Concurrency 25`
  - 20 万行 MySQL 8.4 深分页调优对比：`.\scripts\bench-deep-pagination.ps1`

---

## 2. 自动化测试与覆盖率基线（`./mvnw verify -Pintegration-tests`）

| 类别 | 执行范围 | 结果 |
| :--- | :--- | :--- |
| 单元测试（Surefire） | 5 个模块共 **83 项**后端单元测试（含微美元计费、OpenAI Tool Calling/多模态/Cache 序列化、SHA-256、Cache Aside 与 Pub/Sub 失效、Billing L1 路由缓存与失效广播、管理员与 `ActuatorSecurityWebFilter` 鉴权、TPM 零拷贝估算与 429 拦截、三态半开熔断、SSE 断连部分结算、MQ Broker NACK Confirm、在途 Outbox 对账拦截、Outbox 补偿、消费幂等与 DLQ 回放、MDC 清理） | **83 / 83 通过**（0 失败） |
| 真实中间件集成测试（Failsafe `*IT`） | 4 个服务共 **18 项**真实 MySQL / Redis / Redisson / RabbitMQ 集成测试（含 50 线程并发 Lua 零超扣、8 线程并发 Redisson 充值幂等、双并发 `FOR UPDATE SKIP LOCKED` Outbox 3+3 零重叠、6 线程半开单探测、二阶段 TPM 回补、账实对账漂移检测与锁内自动修复、MySQL 游标分页零重复 + `EXPLAIN` 零 `filesort`、RabbitMQ 重复投递去重 + 告警冷却 + 孤儿预扣超时回滚 + DLQ 回放、Reactive Redis 滑窗 RPM + O(1) 令牌桶 TPM + Pub/Sub 毫秒级 L1 Caffeine 失效） | **18 / 18 通过**（0 失败） |
| 前端单元测试与检查（ESLint + Vitest） | `frontend/src/api/client.test.ts` + `demoMock.test.ts` 共 **10 项**工具、鉴权拦截与静态预览模拟器单元测试 + ESLint + TypeScript 构建校验 | **10 / 10 通过**（0 失败） |
| JaCoCo 0.8.16 行覆盖率（合并单元 + 集成） | `gateway` **85.00%** (`289/340`) · `common` **83.72%** (`108/129`) · `ledger` **83.38%** (`301/361`) · `billing` **73.96%** (`977/1,321`) · `tenant` **63.64%** (`266/418`) · **总计 75.55%** (`1,941 / 2,569`) | `jacoco:check >= 60%` + CI 自动归档 |

---

## 3. MySQL 8.4 深分页调优对比（20 万行多租户交替数据，`scripts/bench-deep-pagination.ps1`）

在 `quotaflow_ledger.usage_ledger` 写入 **200,000 行**（2 个租户各 100,000 行交替插入模拟真实多租户账本），使用 MySQL 8.4 原生 `EXPLAIN ANALYZE` 测量纯服务端 InnoDB 执行耗时（排除客户端/容器连接开销，每深度取 3 次均值）：

| 翻页深度 (`OFFSET`) | 传统 `ORDER BY occurred_at DESC LIMIT 20 OFFSET N` | 优化后 Keyset 游标 (`WHERE tenant_id=? AND id < cursorId ORDER BY id DESC LIMIT 20`) | 实际扫描行数对比 | 实测提速倍数 |
| :---: | :---: | :---: | :---: | :---: |
| `10,000` | `9.45 ms` | **`0.050 ms`** | `10,020` vs `40` | **188.9x** |
| `30,000` | `29.80 ms` | **`0.050 ms`** | `30,020` vs `40` | **596.0x** |
| `50,000` | `49.07 ms` | **`0.048 ms`** | `50,020` vs `40` | **1,022.2x** |
| `70,000` | `78.70 ms` | **`0.052 ms`** | `70,020` vs `40` | **1,513.5x** |
| `90,000` | **`95.20 ms`** | **`0.050 ms`** | **`90,020` vs `40`** | **1,904.0x** |

**关键 `EXPLAIN ANALYZE` 实测节选（深度 `90,000`）**：
- **优化前（`OFFSET 90000`）**：`Index lookup on usage_ledger using idx_usage_ledger_tenant_time (tenant_id=999001) (actual time=0.155..95 rows=90020)` → 线性退化 $O(N)$，大量无效回表丢弃。
- **优化后（Keyset 游标）**：`Limit: 20 row(s) (actual time=0.047..0.0522 rows=20)` → 恒定 $O(\log N)$ 定位，零 `Using filesort`，并通过 `limit + 1` 判定 `hasMore` 彻底免除 `COUNT(*)` 扫表。

---

## 4. 多梯度并发压测与资金一致性核验（`scripts/load-test.ps1`）

每轮压测前清空 Tenant 1 的 RPM 窗口，通过 Gateway (`:8080`) 发起并发 `POST /v1/chat/completions` 请求，校验 `所有成功请求实扣之和 == Redis 实时余额前后差值`：

| 并发梯度 | 总请求数 | 200 OK | 总耗时 | 吞吐 (req/s) | Avg (ms) | P50 (ms) | P95 (ms) | Max (ms) | 计费合计 vs Redis 余额差 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **10 并发** | 30 | 30 / 30 | 477 ms | **62.80** | 108.30 | 97 | 169 | 199 | `1,050 == 1,050`（**零误差**） |
| **25 并发** | 50 | 50 / 50 | 626 ms | **79.78** | 129.58 | 127 | 171 | 177 | `1,750 == 1,750`（**零误差**） |
| **40 并发** | 50 | 50 / 50 | 692 ms | **72.18** | 163.52 | 180 | 244 | 266 | `1,750 == 1,750`（**零误差**） |

- **50 线程极限零余额竞争压测**（`BillingRedisLuaAndOutboxIT`）：种子余额 `10,000 microUSD`，50 个线程同时各预扣 `1,000 microUSD` → 精确 **10 线程成功、40 线程返回余额不足（`-1`）、最终余额精确为 `0`**（零负数超扣）。
- **8 线程并发重复充值幂等压测**（`BillingRedisLuaAndOutboxIT`）：8 个线程并发携带相同 `topupRef` 充值 `500,000 microUSD` → 严格由 Redisson `RLock` 包裹 `TransactionTemplate` 先提交 MySQL 再增 Redis，最终余额精确为 `500,000`（无重复入账、无锁内事务逃逸）。

### 4.1 性能优化实测：Billing L1 Caffeine 路由缓存 + Pub/Sub 失效（Before → After）

在相同本机环境（Docker 中间件 + 本地 4 个 `1.0.0` 微服务 + 每轮清空 `qf:rpm:1` / `qf:tpm:1` + 3 次预热）下，仅切换 `QF_ROUTE_CACHE_ENABLED=false`（优化前，每次请求同步 OpenFeign 调 `tenant-service`）vs `true`（优化后，Caffeine 30s 短 TTL + Redis Pub/Sub `qf:pubsub:model-route:invalidate` 实时失效）：

| 并发梯度 | 优化前吞吐 | 优化后吞吐 | 吞吐变化 | 优化前 Avg / P95 | 优化后 Avg / P95 | P95 变化 | 资金核对 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **10 并发 (30 req)** | `60.69 req/s` | `56.11 req/s` | `-7.5%` (短样本抖动) | `116.87 / 145 ms` | `129.70 / 168 ms` | `+15.9%` | `9,990 == 9,990` |
| **25 并发 (50 req)** | `69.35 req/s` | **`84.70 req/s`** | **`+22.1%`** | `174.22 / 227 ms` | **`138.28 / 187 ms`** | **`-17.6%`** | `16,650 == 16,650` |
| **40 并发 (50 req)** | `67.34 req/s` | **`91.52 req/s`** | **`+35.9%`** | `182.44 / 246 ms` | **`121.08 / 147 ms`** | **`-40.2%`** | `16,650 == 16,650` |

**Prometheus 实测缓存指标（133 次请求，含 3 次预热）**：
- 优化前：`quotaflow_billing_route_cache_total{tier="feign_miss"} = 133.0`（0% 命中）
- 优化后：`feign_miss = 1.0` · `l1_hit = 132.0`（**99.2% L1 命中率**，彻底消除高并发下每次计费对 `tenant-service` 的同步 RPC 放大）。

---

## 5. 全链路功能与对账闭环验收结果

1. **管理接口鉴权**：无 `X-Admin-Token` 返回 `401`，常量时间比对通过返回 `200`。
2. **OpenAI 模型发现与流式 SSE**：`GET /v1/models` 返回标准模型清单；`POST /v1/chat/completions (stream=true)` 透传 `stream_options.include_usage=true` 并输出标准 `text/event-stream` 分片与精确结算。
3. **幂等防重**：同 `Idempotency-Key` 首次 `200`，重复提交 `409 Conflict`。
4. **渠道熔断与全挂回滚**：`[SIMULATE_PRIMARY_FAIL]` 自动切 `mock-backup`（连续失败 3 次进 30s 冷却）；`[SIMULATE_ALL_FAIL]` 返回 `502` 且冻结额度立即回滚零误差。
5. **滑动窗口限流**：Demo-Lab（`RPM=5`）连发 6 次返回 `200, 200, 200, 200, 200, 429`。
6. **定时 Checkpoint 与账实对账修复**：`WalletReconciliationService` 定期同步 Redis 余额至 MySQL；调用 `POST /api/billing/wallets/1/reconcile?autoRepair=true` 经由 OpenFeign 汇总持久化账本，自动发现并修平了 `42 microUSD` 历史偏差（`drift: 42 → 0`, `balanced: true`, `repaired: true`）。
