# DataPilot × QuotaFlow Real Joint Evaluation Report

> Canonical, sanitized public report shared by **[QuotaFlow](https://github.com/Zhe-Fang/QuotaFlow)** and **[DataPilot](https://github.com/Zhe-Fang/DataPilot)**.
> All API keys, tenant keys, admin tokens, channel configuration screens, and raw prompt logs are excluded.

This report documents the end-to-end integration evaluation routing **[DataPilot](https://github.com/Zhe-Fang/DataPilot)** (local-first data analysis agent) through **[QuotaFlow](https://github.com/Zhe-Fang/QuotaFlow)** `v1.1.0` to real **DeepSeek (`deepseek-flash`)** inference — no Pro model, no mock upstreams.

```text
DataPilot 智能分析
        ↓
QuotaFlow 模型网关 (Auth · Rate Limit · Pre-Reserve · Failover)
        ↓
DeepSeek 真实推理 (deepseek-flash via deepseek-live)
        ↓
工具执行与结果核验 (DSL · Isolated Docker Python Sandbox · Review)
        ↓
Token 计量与账单结算 (Redis Lua Settle · Outbox · RabbitMQ · MySQL Ledger)
        ↓
实验评测与工程复盘 (Ground Truth · 3-Way Billing · Zero-Drift Reconciliation)
```

![DataPilot × QuotaFlow Joint Demo](assets/datapilot-quotaflow-demo.gif)

---

## 1. Scope, Isolation & Authorization Summary

| Dimension | Measured Result | Bound / Policy | Status |
|---|---|---|---|
| Upstream model & route | `deepseek-flash` / `16/16` routed to `deepseek-live` | Mock channels disabled; no Pro model | Passed |
| Total requests | **16 calls** (6 financial + 1 SSE + 9 sales) | ≤ 48 calls | Passed |
| Gateway settled spend | **10,465 μUSD** (`$0.010465`) | ≤ `$0.15` (`6.98%` used) | Passed |
| Live route table rate | Input `150 μUSD/1K`, Output `450 μUSD/1K` | Equivalent to `$0.15 / $0.45` per 1M tokens | Verified |
| Isolated test tenant | `DataPilot-Joint-Eval` (`tenantId=21`, `apiKeyId=24`) | Seeded `$0.15` (`150,000 μUSD`), ending `$0.139535` (`139,535 μUSD`) | Verified |
| Ledger & wallet reconciliation | `16/16` aligned, **`driftMicroUsd = 0`** | 0 missing / 0 duplicate / 0 amount mismatch | Passed |
| Async Outbox & DLQ | `pending = 0`, `failed = 0`, `deadLetterCount = 0` | Full asynchronous ingestion | Passed |
| Docker sandbox executions | **20/20** `exit=0`, `cleanup=true` | `agent-sandbox:m1`, `network_mode=none`; `python_run` allowed ONLY on Stage 2 Q3 | Passed |
| Post-run cleanup | `deepseek-live` hard-deleted from DB; mocks restored | Zero persisted upstream keys; zero leftover containers | Passed |

### DataPilot Gateway Env Configuration Used

```env
AGENT_LLM_ENABLED=true
AGENT_LLM_BASE_URL=http://127.0.0.1:8080/v1
AGENT_LLM_API_KEY=<dedicated-quotaflow-tenant-key>
AGENT_LLM_MODEL=deepseek-flash
AGENT_LLM_CODEGEN_MODEL=deepseek-flash
AGENT_LLM_TOOL_CALLING=true
AGENT_LLM_DISABLE_THINKING=true
AGENT_LLM_NARRATE=false
AGENT_LLM_FALLBACK_DEMO=false
AGENT_LLM_TEMPERATURE=0
AGENT_LLM_MAX_OUTPUT_TOKENS=3200
AGENT_LLM_INPUT_PRICE_PER_1M_USD=0.15
AGENT_LLM_OUTPUT_PRICE_PER_1M_USD=0.45
```

> Local loopback endpoints default to unbilled in DataPilot unless `AGENT_LLM_INPUT_PRICE_PER_1M_USD` and `AGENT_LLM_OUTPUT_PRICE_PER_1M_USD` are explicitly set. `AGENT_LLM_DISABLE_THINKING=true` is also explicit because DeepSeek cannot be auto-detected from a `127.0.0.1` hostname.

---

## 2. Stage 1 — Financial Disclosures (`corp_financials.csv`) & Standalone SSE

### 2.1 Stage 1A: Multi-Turn Financial Disclosure Filtering (6 calls, 5,196 μUSD)

Dataset: synthetic `corp_financials.csv` (80 rows). Both turns ran with `agent_loop=true`, `rag_enabled=false`, `deep_review=false`, `authorize_python=false`.

| Turn | Question Summary | Actual Tool Predicate | Model Answer | Independent Ground Truth | Verdict |
|---|---|---|---|---|---|
| Q0 | As of `2025-11-01`, list C01's disclosed 2025 quarters (`published_at`) and sum revenue & net income | `published_at >= 2025-01-01` AND **`lt 2025-11-01`** | `2025Q1`, `2025Q2` (excluding `2024Q4`); revenue `2,728,097,617`; net income `277,507,173` | `2025Q1`, `2025Q2`; revenue `2,728,097,617`; net income `277,507,173` | **Numbers matched; boundary operator risky** |
| Q1 | Move cutoff to the next day (`2025-11-02`); identify newly added quarter and recompute totals | `published_at >= 2025-01-01` AND **`lt 2025-11-02`** (plus exact check `= 2025-11-01`) | Reported no new quarter; kept `2,728,097,617` / `277,507,173` | Adds `2025Q3` (disclosed ON `2025-11-02`); revenue `4,293,049,712`; net income `449,025,922` | **Failed (missed boundary day)** |

> **Root-cause note (tracked in DataPilot, baseline preserved)**: DataPilot's DSL validator natively supports `lte` (`<=`). Subsequent code review in DataPilot located an ambiguous tool-description hint in `src/agent_app/v2/query.py` (`"日期范围用 gte 和 lt 两条条件。"`). The model used exclusive `lt` on Q0 (coincidentally matching because no row was disclosed on `2025-11-01`) and inherited `lt` on Q1, missing `2025Q3` disclosed on `2025-11-02`. This historical baseline is intentionally preserved rather than overwritten; DataPilot tracks the prompt/tool-description fix and a paired date-semantics evaluation separately.

![Stage 1A Q1 boundary miss](assets/joint-eval/stage1-fin-q1.png)

### 2.2 Stage 1B: Standalone SSE Streaming & Metering (1 call, 15 μUSD)

DataPilot's workbench SSE channel pushes **task progress** while its model requests currently use non-streaming JSON. To verify QuotaFlow's real SSE metering independently, one standalone `stream=true` + `stream_options.include_usage=true` request was sent through QuotaFlow to `deepseek-flash`:

| Field | Measured Value |
|---|---|
| `X-Request-Id` | `req-eec35547f6304b83` |
| `Content-Type` / chunks | `text/event-stream;charset=UTF-8` / **23 `data:` chunks**, `[DONE]` received, `finish_reason=stop` |
| Channel & status | `deepseek-live` / `SUCCEEDED` |
| Streamed usage | `prompt_tokens=29`, `completion_tokens=21`, `total_tokens=50`, `prompt_cache_hit_tokens=0` |
| Billing settlement | Reserved `62 μUSD` → Settled **`15 μUSD`** (`ceil(29×150/1000)=5` + `ceil(21×450/1000)=10`) → Balance `149,985 μUSD` |
| Timing | Gateway `771 ms` (client wall time `1,812 ms`, includes initial TLS setup) |
| Ledger match | Exact match on tokens, cost, channel, and status |

---

## 3. Stage 2 — Historical Sales Baseline (`channel-sales.csv`, 3 Turns + Python Sandbox)

Dataset: synthetic `channel-sales.csv` (54 rows, 18 refunded), run in a fresh session separate from Stage 1.

| Turn | Flags Enabled | Measured Output | Independent Ground Truth | Verification |
|---|---|---|---|---|
| Q0 | Business dictionary | 2025-10 to 2026-03: `1,450,000` / `1,690,000` / `2,230,000` / `1,835,000` / `2,380,000` / `1,890,000` (sum `11,475,000`, peak **`2026-02`**) | `145` / `169` / `223` / `183.5` / `238` / `189` (10k CNY), peak `2026-02` | **Exact match** (1 DSL container, `0.502 s`) |
| Q1 | Dictionary + deep review | Total `-490,000`; Direct `-540,000`, Distributor `-30,000`, Online `+80,000` | Direct `-540k`, Online `+80k`, Distributor `-30k`, total `-490k` | **Numbers exact; wording slip reproduced** (`review_status=passed`) |
| Q2 | Dictionary + deep review + Python | **`6` orders**, median **`300,000`**, P90 (linear interpolation) **`450,000`** | `6` orders, median `300,000`, P90 `450,000` | **Exact match** (`python_run`, `exit=0`, `cleanup=true`, `0.559 s`) |

### Comparison vs. Historical Direct-DeepSeek Baseline

| Metric | Historical Direct DeepSeek | This Run via QuotaFlow |
|---|---:|---:|
| Model calls | 10 | **9** |
| Prompt / Completion tokens | 30,591 / 3,595 | **25,174 / 3,269** |
| Prompt cache hit tokens (single-counted) | 20,736 | **18,301** |
| Cache hit rate | 67.78% | **72.70%** |
| Simulated `300/1200` (gateway `ceil`) | 13,498 μUSD | 11,484 μUSD |
| Live `150/450` (gateway `ceil`) | 6,214 μUSD *(simulated on historical usage)* | **5,254 μUSD** *(actual settled)* |
| Avg. gateway / client timer (Stage 2) | — | `2,052.7 ms` / `2,119.3 ms` *(diff: `66.6 ms`)* |

| Stage 2 Q0: Monthly sales trend & chart | Stage 2 Q2: Isolated Docker Python sandbox |
|---|---|
| ![Stage 2 Q0 monthly sales chart](assets/joint-eval/stage2-sales-q0-chart.png) | ![Stage 2 Q2 isolated Docker Python sandbox](assets/joint-eval/stage2-sales-q2.png) |

---

## 4. Statistical Rigor & Attribution Caveats

To avoid over-claiming from a single real-model evaluation run, four caveats must be read alongside the numbers above:

1. **Client-vs-server timer difference (`66.6 ms` / `65.6 ms`)**: In Stage 2, mean client-measured duration minus mean gateway-logged duration is `2,119.3 − 2,052.7 = 66.6 ms` (Stage 1A: `1,626.8 − 1,561.2 = 65.6 ms`). This figure is strictly a **client-vs-server timer difference** spanning loopback HTTP/TCP, JSON serialization, gateway auth/Lua/settlement outside the upstream timer, and clock boundaries. It is **not** a controlled A/B latency comparison against direct DeepSeek.
2. **Cache hit rate cannot be attributed to the gateway**: The `72.70%` vs `67.78%` cache hit rate difference depends on upstream KV-cache state, call ordering, and prompt trajectory length. What this run actually verifies is that QuotaFlow **transparently passes through** `prompt_cache_hit_tokens` and `prompt_tokens_details.cached_tokens` (always **single-counted**, never summed).
3. **Three-way billing must remain separated**:
   - **Unrounded Table-Rate Estimate (exact `Decimal`)**: `$0.01045020` total across all 16 calls at `$0.15 / $0.45` per 1M tokens — comprising **15 DataPilot Agent calls (`$0.01043640`)** plus **1 standalone SSE call (`$0.00001380`)**, with no per-call rounding.
   - **QuotaFlow tenant ledger settlement** (`10,465 μUSD` = `$0.010465`) applies integer `ceil(prompt × inPrice / 1000) + ceil(completion × outPrice / 1000)` per call, adding **`+14.80 μUSD` (`+0.14%`)** over the unrounded table-rate estimate. QuotaFlow currently bills at the **configured table rate without applying upstream cache discounts**.
   - **DeepSeek upstream provider invoice** was not fetched programmatically via a provider billing API in this test; actual vendor charges are typically lower than table-rate tenant charges because of upstream prompt-cache discounts.
4. **Stage 2 Q1 attribution slip (`N=1` caution)**: Both the historical direct run and this gateway-routed run (`review_status=passed`) produced the exact numeric breakdown while wording the decline as "整体下滑全部来自直营门店……经销渠道小幅下降". That reproduction **supports model/reviewer behavior as a plausible driver rather than gateway payload mutation**, though a single run (`N=1`) with LLM sampling variance cannot by itself exclude every other factor.

---

## 5. Three-Way Billing Summary & Full 16-Call Ledger Reconciliation

| Group | Calls | Prompt / Completion | Cache Hits (Rate) | Unrounded Table-Rate Estimate | QuotaFlow `ceil` Settled | Ceil Delta |
|---|---:|---:|---:|---:|---:|---:|
| Stage 1A (`corp_financials.csv`) | 6 | 25,196 / 3,133 | 16,256 (`64.52%`) | `$0.00518925` | `5,196 μUSD` | `+6.75 μUSD` |
| Stage 1B (Standalone SSE) | 1 | 29 / 21 | 0 (`0.00%`) | `$0.00001380` | `15 μUSD` | `+1.20 μUSD` |
| Stage 2 (`channel-sales.csv`) | 9 | 25,174 / 3,269 | 18,301 (`72.70%`) | `$0.00524715` | `5,254 μUSD` | `+6.85 μUSD` |
| **Total (15 Agent + 1 SSE)** | **16** | **50,399 / 6,423** | **34,557 (`68.57%`)** | **`$0.01045020`** | **`10,465 μUSD`** | **`+14.80 μUSD`** |

*(Breakdown: 15 DataPilot Agent `Decimal` calls = `$0.00518925 + $0.00524715 = $0.01043640`; 1 standalone SSE call = `$0.00001380`; combined 16-call total = `$0.01045020`.)*

**Wallet invariant check** (`GET /api/billing/wallets/21/reconcile`):
- `totalTopupMicroUsd`: `150,000`
- `ledgerTotalCostMicroUsd`: `10,465` (`16` rows, `0` missing, `0` duplicate, `0` extra)
- `expectedBalanceMicroUsd` = `redisBalanceMicroUsd` = `mysqlBalanceMicroUsd` = **`139,535`**
- `driftMicroUsd` = **`0`**, `balanced = true`, `outbox.pending = 0`, `outbox.failed = 0`, `dlq.deadLetterCount = 0`

| Group | Turn | # | `X-Request-Id` | Tokens (in/out) | Cache Hit | Reserve → Actual (μUSD) | Balance After | GW / Client Timer | Tools / Role |
|---|---:|---:|---|---:|---:|---:|---:|---:|---|
| Stage 1A | Q0 | 1 | `req-8c600e8bce1a4de7` | 2,662 / 523 | 2,048 | 1,722 → 636 | 149,349 | 1,801 / 1,888 ms | `summarize_data` ×3 |
| Stage 1A | Q0 | 2 | `req-55535ece86e54dab` | 3,936 / 615 | 2,560 | 1,871 → 868 | 148,481 | 2,119 / 2,177 ms | `conclude_investigation` |
| Stage 1A | Q1 | 3 | `req-c43bc5a512fc419a` | 2,950 / 505 | 2,048 | 1,748 → 671 | 147,810 | 1,190 / 1,271 ms | `summarize_data` ×3 |
| Stage 1A | Q1 | 4 | `req-6cefa57e53524502` | 4,169 / 545 | 2,688 | 1,890 → 872 | 146,938 | 1,483 / 1,535 ms | `summarize_data` ×3 |
| Stage 1A | Q1 | 5 | `req-dd16cee316c9435f` | 5,212 / 502 | 3,712 | 2,018 → 1,008 | 145,930 | 1,170 / 1,228 ms | `summarize_data` ×3 |
| Stage 1A | Q1 | 6 | `req-1a624be8e18d4e0f` | 6,267 / 443 | 3,200 | 2,138 → 1,141 | 144,789 | 1,604 / 1,662 ms | `conclude_investigation` |
| Stage 1B | SSE | 1 | `req-eec35547f6304b83` | 29 / 21 | 0 | 62 → 15 | 149,985 | 771 / 1,812 ms | Standalone SSE |
| Stage 2 | Q0 | 1 | `req-aac1d7ea9df147a3` | 2,691 / 168 | 2,557 | 1,717 → 480 | 144,309 | 734 / 801 ms | `summarize_data` |
| Stage 2 | Q0 | 2 | `req-fc98e16d208c4a71` | 3,211 / 529 | 2,688 | 1,772 → 721 | 143,588 | 2,655 / 2,747 ms | `conclude_investigation` |
| Stage 2 | Q1 | 3 | `req-1e4c87c86ff04457` | 3,004 / 420 | 2,048 | 1,749 → 640 | 142,948 | 1,065 / 1,144 ms | `summarize_data` ×2 |
| Stage 2 | Q1 | 4 | `req-b5968fa7bdda4adf` | 4,078 / 515 | 2,944 | 1,865 → 844 | 142,104 | 1,590 / 1,639 ms | `conclude_investigation` |
| Stage 2 | Q1 | 5 | `req-28a548cb68bf41de` | 1,540 / 46 | 896 | 456 → 252 | 141,852 | 400 / 454 ms | Deep review |
| Stage 2 | Q2 | 6 | `req-7053d59e33d44a80` | 3,771 / 376 | 2,560 | 1,826 → 736 | 141,116 | 3,104 / 3,169 ms | `run_python_step` |
| Stage 2 | Q2 | 7 | `req-461197a468e84bb4` | 1,622 / 931 | 640 | 1,712 → 663 | 140,453 | 3,548 / 3,601 ms | Python codegen |
| Stage 2 | Q2 | 8 | `req-ec84115b43ab4d8b` | 4,325 / 232 | 3,712 | 1,890 → 754 | 139,699 | 2,952 / 3,037 ms | `conclude_investigation` |
| Stage 2 | Q2 | 9 | `req-20c3a8a1654f4cb6` | 932 / 52 | 256 | 392 → 164 | 139,535 | 2,426 / 2,482 ms | Deep review |

*(All `cache_hit_tokens` values originate from `usage.prompt_cache_hit_tokens`, single-counted. Note `req-eec35547f6304b83` ran before Stage 1A chronologically, which explains its balance `149,985`.)*

| Usage Ledger (`DataPilot-Joint-Eval`) | Request Trace Drawer (`reserve → settle → refund`) |
|---|---|
| ![QuotaFlow Usage Ledger filtered to DataPilot-Joint-Eval](assets/joint-eval/qf-ledger.png) | ![QuotaFlow Request Trace Drawer showing pre-reserve, settle, refund, and post-balance](assets/joint-eval/qf-trace-drawer.png) |

---

## 6. Post-Evaluation Cleanup & Sanitization

- Re-enabled `mock-primary` and `mock-backup` in QuotaFlow; disabled and hard-deleted the temporary `deepseek-live` row from `quotaflow_tenant.upstream_channels` so no upstream API key remains inside Docker volumes.
- Deleted temporary local tenant key file and verified zero running Java processes, zero running Docker middleware containers, and zero leftover `agent-sandbox` containers.
- Excluded all channel configuration screens, API keys pages, raw prompts, and raw trace logs from this repository.
