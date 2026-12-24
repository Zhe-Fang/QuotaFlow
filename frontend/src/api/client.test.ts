import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  UnauthorizedError,
  apiJson,
  buildTenantNameMap,
  formatAlertType,
  formatChannelName,
  formatNum,
  formatPerMillionUsd,
  formatShortUsd,
  formatStatusLabel,
  formatTime,
  formatUsd,
  getAdminToken,
  isApiKeyActive,
  registerUnauthorizedHandler,
  setAdminToken,
} from './client';

function createMemoryStorage(): Storage {
  const store = new Map<string, string>();
  return {
    get length() {
      return store.size;
    },
    clear() {
      store.clear();
    },
    getItem(key: string) {
      return store.has(key) ? store.get(key)! : null;
    },
    key(index: number) {
      return Array.from(store.keys())[index] ?? null;
    },
    removeItem(key: string) {
      store.delete(key);
    },
    setItem(key: string, value: string) {
      store.set(key, String(value));
    },
  };
}

describe('formatting utilities', () => {
  it('formats microUSD values accurately', () => {
    expect(formatUsd(1_250_000)).toBe('$1.250000');
    expect(formatUsd(-500_000, 2)).toBe('-$0.50');
    expect(formatUsd(0, 4)).toBe('$0.0000');
  });

  it('formats short USD across magnitude bands', () => {
    expect(formatShortUsd(0)).toBe('$0.00');
    expect(formatShortUsd(2_500_000)).toBe('$2.50');
    expect(formatShortUsd(12_340)).toBe('$0.0123');
    expect(formatShortUsd(42)).toBe('$0.000042');
    expect(formatShortUsd(-1_500_000)).toBe('-$1.50');
  });

  it('converts per-1k microUSD pricing to per-1M USD display', () => {
    expect(formatPerMillionUsd(1500)).toBe('$1.50');
    expect(formatPerMillionUsd(300)).toBe('$0.30');
    expect(formatPerMillionUsd(0)).toBe('$0.00');
  });

  it('formats numbers, timestamps, channels, statuses, and alerts', () => {
    expect(formatNum(1234567)).toBe('1,234,567');
    expect(formatTime('2026-12-20T12:34:56.789Z')).toBe('2026-12-20 12:34:56');
    expect(formatTime()).toBe('-');
    expect(formatChannelName('mock-primary')).toBe('模拟主渠道');
    expect(formatChannelName('mock-backup')).toBe('模拟备用渠道');
    expect(formatChannelName('openai-prod')).toBe('openai-prod');
    expect(formatStatusLabel('SUCCEEDED')).toBe('成功');
    expect(formatStatusLabel('PARTIAL')).toBe('中途断连·按实结算');
    expect(formatStatusLabel('FAILED')).toBe('失败');
    expect(formatAlertType('LOW_BALANCE')).toBe('余额不足提醒');
    expect(formatAlertType('RESERVE_TIMEOUT_ROLLBACK')).toBe('超时自动退费');
  });

  it('checks API key active state case-insensitively', () => {
    expect(isApiKeyActive({ status: 'ACTIVE' })).toBe(true);
    expect(isApiKeyActive({ status: 'active' })).toBe(true);
    expect(isApiKeyActive({ status: 'DISABLED' })).toBe(false);
  });
});

describe('admin token storage & apiJson', () => {
  beforeEach(() => {
    vi.stubGlobal('sessionStorage', createMemoryStorage());
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('persists and clears admin tokens in sessionStorage', () => {
    expect(getAdminToken()).toBe('');
    setAdminToken('qf_secret');
    expect(getAdminToken()).toBe('qf_secret');
    setAdminToken('');
    expect(getAdminToken()).toBe('');
  });

  it('attaches X-Admin-Token on /api/** requests only', async () => {
    setAdminToken('qf_admin_test');
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ code: 'OK', message: 'ok', data: { ok: true } }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);

    await apiJson('/api/billing/wallets');
    const apiHeaders = new Headers(fetchMock.mock.calls[0][1].headers);
    expect(apiHeaders.get('X-Admin-Token')).toBe('qf_admin_test');

    await apiJson('/v1/models');
    const v1Headers = new Headers(fetchMock.mock.calls[1][1].headers);
    expect(v1Headers.get('X-Admin-Token')).toBeNull();
  });

  it('throws UnauthorizedError on 401 for /api/**, notifies handler, and surfaces message on errors', async () => {
    const onUnauthorized = vi.fn();
    registerUnauthorizedHandler(onUnauthorized);
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ message: 'unauthorized' }), { status: 401 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ message: 'Quota exceeded' }), { status: 429 }));
    vi.stubGlobal('fetch', fetchMock);

    await expect(apiJson('/api/ledger/summary')).rejects.toBeInstanceOf(UnauthorizedError);
    expect(onUnauthorized).toHaveBeenCalledTimes(1);
    await expect(apiJson('/v1/chat/completions', { method: 'POST' })).rejects.toThrow('Quota exceeded');
    registerUnauthorizedHandler(null);

    const map = buildTenantNameMap([{ id: 1, name: 'Core', status: 'ACTIVE', alertThresholdMicroUsd: 0 }]);
    expect(map.get(1)).toBe('Core');
  });
});
