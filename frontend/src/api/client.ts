export interface ApiResponse<T> {
  code: string;
  message: string;
  data: T;
  requestId?: string;
}

export interface UsageSummary {
  totalRequests: number;
  totalTokens: number;
  totalCostMicroUsd: number;
  avgLatencyMs: number;
}

export interface BreakdownItem {
  name: string;
  requests: number;
  totalTokens: number;
  totalCostMicroUsd: number;
  avgLatencyMs: number;
}

export interface UsageBreakdown {
  byModel: BreakdownItem[];
  byChannel: BreakdownItem[];
}

export interface WalletSnapshot {
  tenantId: number;
  redisBalanceMicroUsd: number;
  mysqlBalanceMicroUsd: number;
  totalTopupMicroUsd: number;
  aligned: boolean;
}

export interface ReconciliationReport {
  tenantId: number;
  totalTopupMicroUsd: number;
  ledgerTotalRequests: number;
  ledgerTotalCostMicroUsd: number;
  expectedBalanceMicroUsd: number;
  redisBalanceMicroUsd: number;
  mysqlBalanceMicroUsd: number;
  driftMicroUsd: number;
  balanced: boolean;
  repaired: boolean;
  checkedAt: string;
}

export interface UsageRecord {
  id: number;
  requestId: string;
  tenantId: number;
  apiKeyId: number;
  modelName: string;
  channelName: string;
  promptTokens: number;
  completionTokens: number;
  totalTokens: number;
  reservedMicroUsd: number;
  actualCostMicroUsd: number;
  balanceAfterMicroUsd: number;
  latencyMs: number;
  status: string;
  occurredAt: string;
}

export interface CursorPage<T> {
  items: T[];
  nextCursorId: number | null;
  hasMore: boolean;
  limit: number;
}

export interface AlertRecord {
  id: number;
  tenantId: number;
  alertType: string;
  message: string;
  balanceMicroUsd: number;
  thresholdMicroUsd: number;
  createdAt: string;
}

export interface TenantEntity {
  id: number;
  name: string;
  status: string;
  alertThresholdMicroUsd: number;
  createdAt?: string;
}

export interface ApiKeyEntity {
  id: number;
  tenantId: number;
  keyName: string;
  keyPrefix: string;
  rpmLimit: number;
  tpmLimit?: number;
  status: string;
  createdAt?: string;
}

export interface IssuedApiKey {
  keyId: number;
  tenantId: number;
  keyName: string;
  keyPrefix: string;
  rawApiKey: string;
  rpmLimit: number;
  tpmLimit?: number;
  status: string;
}

export function isApiKeyActive(key: Pick<ApiKeyEntity, 'status'>): boolean {
  return String(key.status || '').toUpperCase() === 'ACTIVE';
}

export async function copyToClipboard(text: string): Promise<boolean> {
  if (typeof navigator !== 'undefined' && navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      // fall through to textarea copy fallback
    }
  }
  try {
    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.style.position = 'fixed';
    textarea.style.opacity = '0';
    document.body.appendChild(textarea);
    textarea.focus();
    textarea.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(textarea);
    return ok;
  } catch {
    return false;
  }
}

export interface ModelPricingEntity {
  id: number;
  modelName: string;
  inputPricePer1kMicroUsd: number;
  outputPricePer1kMicroUsd: number;
  defaultMaxTokens: number;
  enabled: boolean;
}

export interface UpstreamChannelEntity {
  id: number;
  name: string;
  baseUrl: string;
  priority: number;
  timeoutMs: number;
  enabled: boolean;
}

const TOKEN_STORAGE_KEY = 'qf-admin-token';

export function getAdminToken(): string {
  return sessionStorage.getItem(TOKEN_STORAGE_KEY) || '';
}

export function setAdminToken(token: string): void {
  if (token) {
    sessionStorage.setItem(TOKEN_STORAGE_KEY, token);
  } else {
    sessionStorage.removeItem(TOKEN_STORAGE_KEY);
  }
}

export class UnauthorizedError extends Error {
  constructor() {
    super('Admin token required');
  }
}

let unauthorizedHandler: (() => void) | null = null;

export function registerUnauthorizedHandler(handler: (() => void) | null): void {
  unauthorizedHandler = handler;
}

export function buildTenantNameMap(tenants: TenantEntity[]): Map<number, string> {
  const map = new Map<number, string>();
  for (const t of tenants) {
    map.set(Number(t.id), t.name);
  }
  return map;
}

export async function apiJson<T>(url: string, init: RequestInit = {}): Promise<ApiResponse<T>> {
  const headers = new Headers(init.headers);
  if (url.startsWith('/api/')) {
    const token = getAdminToken();
    if (token) {
      headers.set('X-Admin-Token', token);
    }
  }
  const res = await fetch(url, { ...init, headers });
  if (res.status === 401 && url.startsWith('/api/')) {
    unauthorizedHandler?.();
    throw new UnauthorizedError();
  }
  const payload = (await res.json().catch(() => ({}))) as Partial<ApiResponse<T>>;
  if (!res.ok) {
    throw new Error(payload.message || `HTTP ${res.status}`);
  }
  return payload as ApiResponse<T>;
}

export function formatUsd(micro: number, decimals = 6): string {
  const num = (Number(micro) || 0) / 1_000_000;
  const sign = num < 0 ? '-' : '';
  return sign + '$' + Math.abs(num).toFixed(decimals);
}

export function formatShortUsd(micro: number): string {
  const num = (Number(micro) || 0) / 1_000_000;
  const sign = num < 0 ? '-' : '';
  const abs = Math.abs(num);
  if (abs === 0) return '$0.00';
  if (abs >= 1) return sign + '$' + abs.toFixed(2);
  if (abs >= 0.001) return sign + '$' + abs.toFixed(4);
  return sign + '$' + abs.toFixed(6);
}

export function formatNum(n: number): string {
  return (Number(n) || 0).toLocaleString('en-US');
}

export function formatTime(iso?: string): string {
  if (!iso) return '-';
  return iso.replace('T', ' ').replace('Z', '').slice(0, 19);
}

/** Converts microUSD / 1K tokens into human-readable USD / 1M tokens (e.g. 1500 -> "$1.50"). */
export function formatPerMillionUsd(microPer1k: number): string {
  const usdPerMillion = (Number(microPer1k) || 0) / 1000;
  return '$' + usdPerMillion.toFixed(2);
}

export function formatChannelName(name?: string): string {
  if (!name) return '-';
  if (name === 'mock-primary') return '模拟主渠道';
  if (name === 'mock-backup') return '模拟备用渠道';
  return name;
}

export function formatStatusLabel(status?: string): string {
  if (!status) return '-';
  if (status === 'SUCCEEDED') return '成功';
  if (status === 'PARTIAL') return '中途断连·按实结算';
  if (status === 'FAILED') return '失败';
  return status;
}

export function formatAlertType(alertType?: string): string {
  if (alertType === 'LOW_BALANCE') return '余额不足提醒';
  if (alertType === 'RESERVE_TIMEOUT_ROLLBACK') return '超时自动退费';
  return alertType || '-';
}
