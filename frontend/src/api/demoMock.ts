import {
  AlertRecord,
  ApiKeyEntity,
  BreakdownItem,
  ModelPricingEntity,
  TenantEntity,
  UpstreamChannelEntity,
  UsageRecord,
  WalletSnapshot,
  setAdminToken,
} from './client';

export function isDemoMode(): boolean {
  return import.meta.env.VITE_DEMO_MODE === 'true';
}

interface DemoState {
  nextId: number;
  tenants: TenantEntity[];
  keys: ApiKeyEntity[];
  models: ModelPricingEntity[];
  channels: UpstreamChannelEntity[];
  wallets: WalletSnapshot[];
  usage: UsageRecord[];
  alerts: AlertRecord[];
}

function createInitialState(): DemoState {
  const now = Date.now();
  const ts = (minsAgo: number) => new Date(now - minsAgo * 60_000).toISOString();

  const usage: UsageRecord[] = [
    {
      id: 1006,
      requestId: 'req-demo-a19f02c8',
      tenantId: 1,
      apiKeyId: 1,
      modelName: 'gpt-6.1-sol',
      channelName: 'mock-primary',
      promptTokens: 48,
      completionTokens: 112,
      totalTokens: 160,
      reservedMicroUsd: 1608,
      actualCostMicroUsd: 744,
      balanceAfterMicroUsd: 9_986_240,
      latencyMs: 118,
      status: 'SUCCEEDED',
      occurredAt: ts(2),
    },
    {
      id: 1005,
      requestId: 'req-demo-7c4d19be',
      tenantId: 1,
      apiKeyId: 1,
      modelName: 'claude-sonnet-5-5',
      channelName: 'mock-backup',
      promptTokens: 64,
      completionTokens: 96,
      totalTokens: 160,
      reservedMicroUsd: 2496,
      actualCostMicroUsd: 1632,
      balanceAfterMicroUsd: 9_986_984,
      latencyMs: 242,
      status: 'SUCCEEDED',
      occurredAt: ts(6),
    },
    {
      id: 1004,
      requestId: 'req-demo-5b01e882',
      tenantId: 1,
      apiKeyId: 1,
      modelName: 'deepseek-v4-pro',
      channelName: 'mock-primary',
      promptTokens: 120,
      completionTokens: 210,
      totalTokens: 330,
      reservedMicroUsd: 700,
      actualCostMicroUsd: 375,
      balanceAfterMicroUsd: 9_988_616,
      latencyMs: 135,
      status: 'PARTIAL',
      occurredAt: ts(11),
    },
    {
      id: 1003,
      requestId: 'req-demo-2d9f3a11',
      tenantId: 2,
      apiKeyId: 2,
      modelName: 'gemini-3.8-flash',
      channelName: 'mock-primary',
      promptTokens: 82,
      completionTokens: 140,
      totalTokens: 222,
      reservedMicroUsd: 640,
      actualCostMicroUsd: 375,
      balanceAfterMicroUsd: 498_120,
      latencyMs: 92,
      status: 'SUCCEEDED',
      occurredAt: ts(18),
    },
    {
      id: 1002,
      requestId: 'req-demo-9e1a440f',
      tenantId: 1,
      apiKeyId: 1,
      modelName: 'deepseek-flash',
      channelName: 'mock-primary',
      promptTokens: 210,
      completionTokens: 320,
      totalTokens: 530,
      reservedMicroUsd: 492,
      actualCostMicroUsd: 176,
      balanceAfterMicroUsd: 9_988_991,
      latencyMs: 84,
      status: 'SUCCEEDED',
      occurredAt: ts(27),
    },
    {
      id: 1001,
      requestId: 'req-demo-0f8b671c',
      tenantId: 1,
      apiKeyId: 1,
      modelName: 'gpt-6.1-sol',
      channelName: 'mock-primary',
      promptTokens: 96,
      completionTokens: 180,
      totalTokens: 276,
      reservedMicroUsd: 2100,
      actualCostMicroUsd: 1224,
      balanceAfterMicroUsd: 9_989_167,
      latencyMs: 129,
      status: 'SUCCEEDED',
      occurredAt: ts(41),
    },
  ];

  return {
    nextId: 1007,
    tenants: [
      { id: 1, name: '核心研发组', status: 'ACTIVE', alertThresholdMicroUsd: 1_000_000, createdAt: ts(720) },
      { id: 2, name: '测试沙箱组', status: 'ACTIVE', alertThresholdMicroUsd: 600_000, createdAt: ts(680) },
    ],
    keys: [
      {
        id: 1,
        tenantId: 1,
        keyName: 'DataPilot Prod Key',
        keyPrefix: 'qf_live_...2026',
        rpmLimit: 60,
        tpmLimit: 60000,
        status: 'ACTIVE',
        createdAt: ts(700),
      },
      {
        id: 2,
        tenantId: 2,
        keyName: 'Demo-Lab Rate Key',
        keyPrefix: 'qf_live_...test',
        rpmLimit: 5,
        tpmLimit: 12000,
        status: 'ACTIVE',
        createdAt: ts(640),
      },
    ],
    models: [
      { id: 1, modelName: 'gpt-6.1-sol', inputPricePer1kMicroUsd: 1500, outputPricePer1kMicroUsd: 6000, defaultMaxTokens: 1024, enabled: true },
      { id: 2, modelName: 'claude-sonnet-5-5', inputPricePer1kMicroUsd: 3000, outputPricePer1kMicroUsd: 15000, defaultMaxTokens: 1024, enabled: true },
      { id: 3, modelName: 'gemini-3.8-flash', inputPricePer1kMicroUsd: 300, outputPricePer1kMicroUsd: 2500, defaultMaxTokens: 1024, enabled: true },
      { id: 4, modelName: 'deepseek-v4-pro', inputPricePer1kMicroUsd: 500, outputPricePer1kMicroUsd: 1500, defaultMaxTokens: 1024, enabled: true },
      { id: 5, modelName: 'deepseek-flash', inputPricePer1kMicroUsd: 150, outputPricePer1kMicroUsd: 450, defaultMaxTokens: 1024, enabled: true },
    ],
    channels: [
      { id: 1, name: 'mock-primary', baseUrl: 'mock://primary', priority: 1, timeoutMs: 15000, enabled: true },
      { id: 2, name: 'mock-backup', baseUrl: 'mock://backup', priority: 2, timeoutMs: 15000, enabled: true },
    ],
    wallets: [
      { tenantId: 1, redisBalanceMicroUsd: 9_986_240, mysqlBalanceMicroUsd: 9_986_240, totalTopupMicroUsd: 10_000_000, aligned: true },
      { tenantId: 2, redisBalanceMicroUsd: 498_120, mysqlBalanceMicroUsd: 498_120, totalTopupMicroUsd: 500_000, aligned: true },
    ],
    usage,
    alerts: [
      {
        id: 1,
        tenantId: 2,
        alertType: 'LOW_BALANCE',
        message: '测试沙箱组余额低于告警阈值 ($0.600000)，当前余额 $0.498120',
        balanceMicroUsd: 498_120,
        thresholdMicroUsd: 600_000,
        createdAt: ts(18),
      },
      {
        id: 2,
        tenantId: 1,
        alertType: 'RESERVE_TIMEOUT_ROLLBACK',
        message: 'Auto-refunded orphaned reservation req-demo-timeout01 ($0.000800) after timeout',
        balanceMicroUsd: 9_986_240,
        thresholdMicroUsd: 800,
        createdAt: ts(55),
      },
    ],
  };
}

function jsonResponse(data: unknown, status = 200, extraHeaders: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json', ...extraHeaders },
  });
}

function ok<T>(data: T, requestId = 'req-demo-preview'): Response {
  return jsonResponse({ code: 'OK', message: 'success', data, requestId });
}

function computeCost(model: ModelPricingEntity | undefined, promptTokens: number, completionTokens: number): number {
  const inPrice = model?.inputPricePer1kMicroUsd ?? 1500;
  const outPrice = model?.outputPricePer1kMicroUsd ?? 6000;
  return Math.ceil((promptTokens * inPrice) / 1000) + Math.ceil((completionTokens * outPrice) / 1000);
}

function parseBody(init?: RequestInit): Record<string, unknown> {
  if (!init?.body || typeof init.body !== 'string') return {};
  try {
    return JSON.parse(init.body) as Record<string, unknown>;
  } catch {
    return {};
  }
}

export function createDemoHandler() {
  const state = createInitialState();

  function buildBreakdown() {
    const byModelMap = new Map<string, BreakdownItem>();
    const byChannelMap = new Map<string, BreakdownItem>();
    for (const r of state.usage) {
      const m = byModelMap.get(r.modelName) || { name: r.modelName, requests: 0, totalTokens: 0, totalCostMicroUsd: 0, avgLatencyMs: 0 };
      m.avgLatencyMs = Math.round((m.avgLatencyMs * m.requests + r.latencyMs) / (m.requests + 1));
      m.requests += 1;
      m.totalTokens += r.totalTokens;
      m.totalCostMicroUsd += r.actualCostMicroUsd;
      byModelMap.set(r.modelName, m);

      const c = byChannelMap.get(r.channelName) || { name: r.channelName, requests: 0, totalTokens: 0, totalCostMicroUsd: 0, avgLatencyMs: 0 };
      c.avgLatencyMs = Math.round((c.avgLatencyMs * c.requests + r.latencyMs) / (c.requests + 1));
      c.requests += 1;
      c.totalTokens += r.totalTokens;
      c.totalCostMicroUsd += r.actualCostMicroUsd;
      byChannelMap.set(r.channelName, c);
    }
    return { byModel: Array.from(byModelMap.values()), byChannel: Array.from(byChannelMap.values()) };
  }

  const seenIdempotencyKeys = new Set<string>();
  const rpmHits = new Map<string, number[]>();

  return async function handleDemoFetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response | null> {
    const rawUrl = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
    const url = new URL(rawUrl, 'http://localhost:8080');
    const path = url.pathname;
    const method = (init?.method || 'GET').toUpperCase();

    if (!path.startsWith('/api/') && !path.startsWith('/v1/')) {
      return null;
    }

    if (path === '/api/ledger/summary') {
      const tenantParam = url.searchParams.get('tenantId');
      const rows = tenantParam ? state.usage.filter((r) => String(r.tenantId) === tenantParam) : state.usage;
      const totalRequests = rows.length;
      const totalTokens = rows.reduce((s, r) => s + r.totalTokens, 0);
      const totalCostMicroUsd = rows.reduce((s, r) => s + r.actualCostMicroUsd, 0);
      const avgLatencyMs = totalRequests ? Math.round(rows.reduce((s, r) => s + r.latencyMs, 0) / totalRequests) : 0;
      return ok({ totalRequests, totalTokens, totalCostMicroUsd, avgLatencyMs });
    }

    if (path === '/api/ledger/breakdown') return ok(buildBreakdown());
    if (path === '/api/ledger/alerts') return ok(state.alerts);
    if (path === '/api/ledger/usage') return ok(state.usage);

    if (path === '/api/ledger/usage/page') {
      const limit = Math.min(100, Math.max(1, Number(url.searchParams.get('limit') || 25)));
      const cursorId = url.searchParams.get('cursorId') ? Number(url.searchParams.get('cursorId')) : null;
      const tenantId = url.searchParams.get('tenantId');
      let rows = state.usage;
      if (tenantId) rows = rows.filter((r) => String(r.tenantId) === tenantId);
      if (cursorId !== null) rows = rows.filter((r) => r.id < cursorId);
      const slice = rows.slice(0, limit + 1);
      const hasMore = slice.length > limit;
      const items = hasMore ? slice.slice(0, limit) : slice;
      const nextCursorId = hasMore && items.length > 0 ? items[items.length - 1].id : null;
      return ok({ items, nextCursorId, hasMore, limit });
    }

    if (path === '/api/billing/wallets' && method === 'GET') return ok(state.wallets);
    if (path === '/api/billing/outbox/stats') return ok({ pending: 0, processing: 0, sent: state.usage.length, failed: 0 });

    const topupMatch = path.match(/^\/api\/billing\/wallets\/(\d+)\/topup$/);
    if (topupMatch && method === 'POST') {
      const tenantId = Number(topupMatch[1]);
      const body = parseBody(init);
      const amount = Number(body.amountMicroUsd || 0);
      const wallet = state.wallets.find((w) => w.tenantId === tenantId);
      if (wallet && amount > 0) {
        wallet.redisBalanceMicroUsd += amount;
        wallet.mysqlBalanceMicroUsd += amount;
        wallet.totalTopupMicroUsd += amount;
        wallet.aligned = true;
      }
      return ok(wallet || null);
    }

    const syncMatch = path.match(/^\/api\/billing\/wallets\/(\d+)\/sync$/);
    if (syncMatch && method === 'POST') {
      const tenantId = Number(syncMatch[1]);
      const wallet = state.wallets.find((w) => w.tenantId === tenantId);
      if (wallet) {
        wallet.mysqlBalanceMicroUsd = wallet.redisBalanceMicroUsd;
        wallet.aligned = true;
      }
      return ok(wallet || null);
    }

    const reconcileMatch = path.match(/^\/api\/billing\/wallets\/(\d+)\/reconcile$/);
    if (reconcileMatch) {
      const tenantId = Number(reconcileMatch[1]);
      const wallet = state.wallets.find((w) => w.tenantId === tenantId);
      const rows = state.usage.filter((r) => r.tenantId === tenantId);
      const ledgerTotalCostMicroUsd = rows.reduce((s, r) => s + r.actualCostMicroUsd, 0);
      const totalTopupMicroUsd = wallet?.totalTopupMicroUsd ?? 0;
      const expectedBalanceMicroUsd = totalTopupMicroUsd - ledgerTotalCostMicroUsd;
      const redisBalanceMicroUsd = wallet?.redisBalanceMicroUsd ?? 0;
      const driftMicroUsd = redisBalanceMicroUsd - expectedBalanceMicroUsd;
      const autoRepair = url.searchParams.get('autoRepair') === 'true';
      let repaired = false;
      if (autoRepair && driftMicroUsd !== 0 && wallet) {
        wallet.redisBalanceMicroUsd = expectedBalanceMicroUsd;
        wallet.mysqlBalanceMicroUsd = expectedBalanceMicroUsd;
        wallet.aligned = true;
        repaired = true;
      }
      return ok({
        tenantId,
        totalTopupMicroUsd,
        ledgerTotalRequests: rows.length,
        ledgerTotalCostMicroUsd,
        expectedBalanceMicroUsd,
        redisBalanceMicroUsd: wallet?.redisBalanceMicroUsd ?? redisBalanceMicroUsd,
        mysqlBalanceMicroUsd: wallet?.mysqlBalanceMicroUsd ?? 0,
        driftMicroUsd: repaired ? 0 : driftMicroUsd,
        balanced: repaired || driftMicroUsd === 0,
        repaired,
        checkedAt: new Date().toISOString(),
      });
    }

    if (path === '/api/tenant/tenants' && method === 'GET') return ok(state.tenants);
    if (path === '/api/tenant/tenants' && method === 'POST') {
      const body = parseBody(init);
      const id = state.tenants.length + 1;
      const tenant: TenantEntity = {
        id,
        name: String(body.name || `Team-${id}`),
        status: 'ACTIVE',
        alertThresholdMicroUsd: Number(body.alertThresholdMicroUsd ?? 1_000_000),
        createdAt: new Date().toISOString(),
      };
      state.tenants.push(tenant);
      state.wallets.push({ tenantId: id, redisBalanceMicroUsd: 0, mysqlBalanceMicroUsd: 0, totalTopupMicroUsd: 0, aligned: true });
      return ok(tenant);
    }

    if (path === '/api/tenant/keys' && method === 'GET') return ok(state.keys);
    if (path === '/api/tenant/keys' && method === 'POST') {
      const body = parseBody(init);
      const keyId = state.keys.length + 1;
      const suffix = Math.random().toString(16).slice(2, 6);
      const created: ApiKeyEntity = {
        id: keyId,
        tenantId: Number(body.tenantId || 1),
        keyName: String(body.keyName || `Key-${keyId}`),
        keyPrefix: `qf_live_...${suffix}`,
        rpmLimit: Number(body.rpmLimit || 60),
        tpmLimit: Number(body.tpmLimit || 60000),
        status: 'ACTIVE',
        createdAt: new Date().toISOString(),
      };
      state.keys.push(created);
      return ok({
        keyId,
        tenantId: created.tenantId,
        keyName: created.keyName,
        keyPrefix: created.keyPrefix,
        rawApiKey: `qf_live_demo_${suffix}_${Date.now().toString(36)}`,
        rpmLimit: created.rpmLimit,
        tpmLimit: created.tpmLimit,
        status: 'ACTIVE',
      });
    }

    const disableKeyMatch = path.match(/^\/api\/tenant\/keys\/(\d+)\/disable$/);
    if (disableKeyMatch && method === 'POST') {
      const key = state.keys.find((k) => k.id === Number(disableKeyMatch[1]));
      if (key) key.status = 'DISABLED';
      return ok(key || null);
    }

    if (path === '/api/tenant/models' && method === 'GET') return ok(state.models);
    if (path === '/api/tenant/models' && method === 'POST') {
      const body = parseBody(init);
      const modelName = String(body.modelName || 'custom-model');
      let model = state.models.find((m) => m.modelName === modelName);
      if (model) {
        model.inputPricePer1kMicroUsd = Number(body.inputPricePer1kMicroUsd ?? model.inputPricePer1kMicroUsd);
        model.outputPricePer1kMicroUsd = Number(body.outputPricePer1kMicroUsd ?? model.outputPricePer1kMicroUsd);
      } else {
        model = {
          id: state.models.length + 1,
          modelName,
          inputPricePer1kMicroUsd: Number(body.inputPricePer1kMicroUsd ?? 1000),
          outputPricePer1kMicroUsd: Number(body.outputPricePer1kMicroUsd ?? 3000),
          defaultMaxTokens: Number(body.defaultMaxTokens ?? 1024),
          enabled: true,
        };
        state.models.push(model);
      }
      return ok(model);
    }

    if (path === '/api/tenant/channels' && method === 'GET') return ok(state.channels);
    if (path === '/api/tenant/channels' && method === 'POST') {
      const body = parseBody(init);
      const ch: UpstreamChannelEntity = {
        id: state.channels.length + 1,
        name: String(body.name || 'custom-channel'),
        baseUrl: String(body.baseUrl || 'mock://custom'),
        priority: Number(body.priority ?? 10),
        timeoutMs: Number(body.timeoutMs ?? 15000),
        enabled: true,
      };
      state.channels.push(ch);
      return ok(ch);
    }

    const toggleChMatch = path.match(/^\/api\/tenant\/channels\/(\d+)\/toggle$/);
    if (toggleChMatch && method === 'POST') {
      const ch = state.channels.find((c) => c.id === Number(toggleChMatch[1]));
      if (ch) {
        const explicit = url.searchParams.get('enabled');
        ch.enabled = explicit === 'true' ? true : explicit === 'false' ? false : !ch.enabled;
      }
      return ok(ch || null);
    }

    if (path === '/v1/models') {
      return jsonResponse({
        object: 'list',
        data: state.models.filter((m) => m.enabled).map((m) => ({ id: m.modelName, object: 'model', owned_by: 'quotaflow-demo' })),
      });
    }

    if (path === '/v1/chat/completions' && method === 'POST') {
      const body = parseBody(init);
      const reqHeaders = new Headers(init?.headers);
      const authHeader = reqHeaders.get('Authorization') || '';
      const rawKey = authHeader.startsWith('Bearer ') ? authHeader.slice(7).trim() : '';
      const isSandboxKey = rawKey === 'qf_live_demolab_rate_test_2026';
      const idemKey = (reqHeaders.get('Idempotency-Key') || '').trim();
      const modelName = String(body.model || 'gpt-6.1-sol');
      const messages = Array.isArray(body.messages) ? body.messages : [];
      const prompt = String((messages[messages.length - 1] as { content?: unknown } | undefined)?.content || '');
      const stream = Boolean(body.stream);
      const reqId = `req-demo-${Math.random().toString(16).slice(2, 10)}`;

      if (idemKey) {
        const scopedIdem = `${isSandboxKey ? 2 : 1}:${idemKey}`;
        if (seenIdempotencyKeys.has(scopedIdem)) {
          return jsonResponse(
            { code: 'QF_409_DUPLICATE_REQUEST', message: `Duplicate request detected for Idempotency-Key: ${idemKey}`, requestId: reqId },
            409,
            { 'X-Request-Id': reqId },
          );
        }
        seenIdempotencyKeys.add(scopedIdem);
      }

      if (isSandboxKey) {
        const nowMs = Date.now();
        const bucket = (rpmHits.get(rawKey) || []).filter((ts) => nowMs - ts < 60_000);
        if (bucket.length >= 5) {
          return jsonResponse(
            { code: 'QF_429_RATE_LIMIT_EXCEEDED', message: 'API key exceeded RPM limit (5/min)', requestId: reqId },
            429,
            { 'X-Request-Id': reqId, 'Retry-After': '60' },
          );
        }
        bucket.push(nowMs);
        rpmHits.set(rawKey, bucket);
      }

      if (prompt.includes('[SIMULATE_ALL_FAIL]')) {
        return jsonResponse(
          { code: 'UPSTREAM_UNAVAILABLE', message: 'All upstream channels failed (demo: reserved quota rolled back).', requestId: reqId },
          502,
          { 'X-Request-Id': reqId },
        );
      }

      const channelName = prompt.includes('[SIMULATE_PRIMARY_FAIL]') ? 'mock-backup' : 'mock-primary';
      const promptTokens = Math.max(12, Math.ceil(prompt.length / 2));
      const completionTokens = stream ? 44 : 38;
      const totalTokens = promptTokens + completionTokens;
      const modelEntity = state.models.find((m) => m.modelName === modelName);
      const cost = computeCost(modelEntity, promptTokens, completionTokens);
      const tenantId = isSandboxKey ? 2 : 1;
      const wallet = state.wallets.find((w) => w.tenantId === tenantId) || state.wallets[0];
      wallet.redisBalanceMicroUsd = Math.max(0, wallet.redisBalanceMicroUsd - cost);
      wallet.mysqlBalanceMicroUsd = wallet.redisBalanceMicroUsd;

      state.usage.unshift({
        id: state.nextId++,
        requestId: reqId,
        tenantId: wallet.tenantId,
        apiKeyId: isSandboxKey ? 2 : 1,
        modelName,
        channelName,
        promptTokens,
        completionTokens,
        totalTokens,
        reservedMicroUsd: cost + 320,
        actualCostMicroUsd: cost,
        balanceAfterMicroUsd: wallet.redisBalanceMicroUsd,
        latencyMs: channelName === 'mock-backup' ? 196 : 108,
        status: 'SUCCEEDED',
        occurredAt: new Date().toISOString(),
      });

      const replyText = `[QuotaFlow Interactive Demo · ${channelName}] Processed prompt (${prompt.length} chars) for model=${modelName} [requestId=${reqId}]`;
      const headers = {
        'X-Request-Id': reqId,
        'X-QuotaFlow-Channel': channelName,
        'X-QuotaFlow-Cost-MicroUsd': String(cost),
        'X-QuotaFlow-Balance-MicroUsd': String(wallet.redisBalanceMicroUsd),
      };

      if (stream) {
        const encoder = new TextEncoder();
        const words = replyText.split(' ');
        const sseStream = new ReadableStream({
          start(controller) {
            for (const word of words) {
              const frame = {
                id: reqId,
                object: 'chat.completion.chunk',
                model: modelName,
                choices: [{ index: 0, delta: { content: `${word} ` } }],
              };
              controller.enqueue(encoder.encode(`data: ${JSON.stringify(frame)}\n\n`));
            }
            const usageFrame = {
              id: reqId,
              object: 'chat.completion.chunk',
              model: modelName,
              choices: [],
              usage: { prompt_tokens: promptTokens, completion_tokens: completionTokens, total_tokens: totalTokens },
            };
            controller.enqueue(encoder.encode(`data: ${JSON.stringify(usageFrame)}\n\n`));
            controller.enqueue(encoder.encode('data: [DONE]\n\n'));
            controller.close();
          },
        });
        return new Response(sseStream, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream; charset=UTF-8', ...headers },
        });
      }

      return jsonResponse(
        {
          id: reqId,
          object: 'chat.completion',
          model: modelName,
          choices: [{ index: 0, message: { role: 'assistant', content: replyText }, finish_reason: 'stop' }],
          usage: { prompt_tokens: promptTokens, completion_tokens: completionTokens, total_tokens: totalTokens },
        },
        200,
        headers,
      );
    }

    return ok(null);
  };
}

export function installDemoFetchInterceptor(): void {
  setAdminToken('qf_admin_demo_preview');
  const handler = createDemoHandler();
  const originalFetch = window.fetch.bind(window);
  window.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const mocked = await handler(input, init);
    if (mocked) return mocked;
    return originalFetch(input, init);
  };
}
