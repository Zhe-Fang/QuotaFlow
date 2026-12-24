import { useCallback, useEffect, useRef, useState } from 'react';
import {
  AlertRecord,
  ApiKeyEntity,
  CursorPage,
  ModelPricingEntity,
  ReconciliationReport,
  TenantEntity,
  UnauthorizedError,
  UpstreamChannelEntity,
  UsageBreakdown,
  UsageRecord,
  UsageSummary,
  WalletSnapshot,
  apiJson,
  formatUsd,
  getAdminToken,
  registerUnauthorizedHandler,
  setAdminToken,
} from './api/client';
import { isDemoMode } from './api/env';
import { AdminModal } from './components/AdminModal';
import { AlertsPage } from './components/AlertsPage';
import { ChannelsModelsPage } from './components/ChannelsModelsPage';
import { LedgerPage } from './components/LedgerPage';
import { OverviewPage } from './components/OverviewPage';
import { PlaygroundPage } from './components/PlaygroundPage';
import { Sidebar, ViewId } from './components/Sidebar';
import { TenantsKeysPage } from './components/TenantsKeysPage';
import { TraceDrawer } from './components/TraceDrawer';

interface ToastItem {
  id: number;
  message: string;
  isError: boolean;
}

export function App() {
  const [view, setView] = useState<ViewId>('overview');
  const [theme, setTheme] = useState<'light' | 'dark'>(() => {
    const saved = localStorage.getItem('qf-theme');
    return saved === 'dark' ? 'dark' : 'light';
  });

  const [unlocked, setUnlocked] = useState<boolean>(() => Boolean(getAdminToken()));
  const [adminModalOpen, setAdminModalOpen] = useState<boolean>(() => !getAdminToken());
  const [adminError, setAdminError] = useState('');

  const [loading, setLoading] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [summary, setSummary] = useState<UsageSummary | null>(null);
  const [breakdown, setBreakdown] = useState<UsageBreakdown>({ byModel: [], byChannel: [] });
  const [wallets, setWallets] = useState<WalletSnapshot[]>([]);
  const [usage, setUsage] = useState<UsageRecord[]>([]);
  const [ledgerTenantFilter, setLedgerTenantFilter] = useState('');
  const [nextCursor, setNextCursor] = useState<number | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const ledgerEpochRef = useRef(0);
  const ledgerTenantFilterRef = useRef('');
  const toastTimersRef = useRef<number[]>([]);
  const [alerts, setAlerts] = useState<AlertRecord[]>([]);
  const [tenants, setTenants] = useState<TenantEntity[]>([]);
  const [keys, setKeys] = useState<ApiKeyEntity[]>([]);
  const [models, setModels] = useState<ModelPricingEntity[]>([]);
  const [channels, setChannels] = useState<UpstreamChannelEntity[]>([]);
  const [selectedTrace, setSelectedTrace] = useState<UsageRecord | null>(null);
  const [toasts, setToasts] = useState<ToastItem[]>([]);

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', theme);
    localStorage.setItem('qf-theme', theme);
  }, [theme]);

  useEffect(() => {
    ledgerTenantFilterRef.current = ledgerTenantFilter;
  }, [ledgerTenantFilter]);

  useEffect(() => {
    const timers = toastTimersRef.current;
    return () => {
      for (const timer of timers) {
        window.clearTimeout(timer);
      }
      timers.length = 0;
    };
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setSelectedTrace(null);
        setAdminModalOpen(false);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  const notify = useCallback((message: string, isError = false) => {
    const id = Date.now() + Math.floor(Math.random() * 1000);
    setToasts((prev) => [...prev, { id, message, isError }]);
    const timer = window.setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
      toastTimersRef.current = toastTimersRef.current.filter((t) => t !== timer);
    }, 3000);
    toastTimersRef.current.push(timer);
  }, []);

  const handleAuthError = useCallback((err: unknown, fallback: string) => {
    if (err instanceof UnauthorizedError) {
      setAdminToken('');
      setUnlocked(false);
      setAdminError('管理口令无效或已过期，请重新输入。');
      setAdminModalOpen(true);
    } else {
      notify(err instanceof Error ? err.message : fallback, true);
    }
  }, [notify]);

  useEffect(() => {
    registerUnauthorizedHandler(() => {
      setAdminToken('');
      setUnlocked(false);
      setAdminError('管理口令无效或已过期，请重新输入。');
      setAdminModalOpen(true);
    });
    return () => registerUnauthorizedHandler(null);
  }, []);

  const refreshAll = useCallback(async () => {
    if (!getAdminToken()) {
      setUnlocked(false);
      setAdminModalOpen(true);
      return;
    }
    const activeTenant = ledgerTenantFilterRef.current;
    const epoch = ++ledgerEpochRef.current;
    const pageUrl = activeTenant
      ? `/api/ledger/usage/page?limit=25&tenantId=${encodeURIComponent(activeTenant)}`
      : '/api/ledger/usage/page?limit=25';

    setLoading(true);
    try {
      const [sumRes, brkRes, walRes, pageRes, altRes, tenRes, keyRes, modRes, chRes] =
        await Promise.all([
          apiJson<UsageSummary>('/api/ledger/summary'),
          apiJson<UsageBreakdown>('/api/ledger/breakdown'),
          apiJson<WalletSnapshot[]>('/api/billing/wallets'),
          apiJson<CursorPage<UsageRecord>>(pageUrl),
          apiJson<AlertRecord[]>('/api/ledger/alerts'),
          apiJson<TenantEntity[]>('/api/tenant/tenants'),
          apiJson<ApiKeyEntity[]>('/api/tenant/keys'),
          apiJson<ModelPricingEntity[]>('/api/tenant/models'),
          apiJson<UpstreamChannelEntity[]>('/api/tenant/channels'),
        ]);

      if (epoch !== ledgerEpochRef.current) return;
      setSummary(sumRes.data);
      setBreakdown(brkRes.data || { byModel: [], byChannel: [] });
      setWallets(walRes.data || []);
      setUsage(pageRes.data?.items || []);
      setNextCursor(pageRes.data?.nextCursorId ?? null);
      setHasMore(Boolean(pageRes.data?.hasMore));
      setAlerts(altRes.data || []);
      setTenants(tenRes.data || []);
      setKeys(keyRes.data || []);
      setModels(modRes.data || []);
      setChannels(chRes.data || []);
      setUnlocked(true);
    } catch (err) {
      if (epoch !== ledgerEpochRef.current) return;
      handleAuthError(err, '数据加载失败');
    } finally {
      if (epoch === ledgerEpochRef.current) {
        setLoading(false);
      }
    }
  }, [handleAuthError]);

  useEffect(() => {
    if (getAdminToken()) {
      refreshAll();
    }
  }, [refreshAll]);

  async function handleUnlock(token: string) {
    if (!token) {
      setAdminError('请输入管理口令。');
      return;
    }
    setAdminToken(token);
    setAdminError('');
    try {
      await apiJson<TenantEntity[]>('/api/tenant/tenants');
      setUnlocked(true);
      setAdminModalOpen(false);
      notify('管理权限验证通过');
      refreshAll();
    } catch (err) {
      if (err instanceof UnauthorizedError) {
        setAdminToken('');
        setUnlocked(false);
        setAdminError('管理口令错误，请检查后重试。');
      } else {
        setAdminError(err instanceof Error ? `后端暂不可用：${err.message}` : '服务连接失败，请稍后重试。');
      }
    }
  }

  async function handleTopUp(tenantId: number, amountMicroUsd: number) {
    try {
      const ref = `ui-topup-${tenantId}-${Date.now()}`;
      await apiJson(`/api/billing/wallets/${tenantId}/topup`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ amountMicroUsd, topupRef: ref, remark: '控制台充值' }),
      });
      notify(`已为租户 #${tenantId} 充值 ${formatUsd(amountMicroUsd, 2)}`);
      refreshAll();
    } catch (err) {
      handleAuthError(err, '充值失败');
    }
  }

  async function handleSyncWallet(tenantId: number) {
    try {
      await apiJson(`/api/billing/wallets/${tenantId}/sync`, { method: 'POST' });
      notify(`租户 #${tenantId} 余额已同步`);
      refreshAll();
    } catch (err) {
      handleAuthError(err, '同步失败');
    }
  }

  async function handleReconcileWallet(tenantId: number) {
    try {
      const res = await apiJson<ReconciliationReport>(
        `/api/billing/wallets/${tenantId}/reconcile?autoRepair=true`,
        { method: 'POST' },
      );
      const rep = res.data;
      if (rep.repaired) {
        notify(`已校准租户 #${tenantId} 余额至 ${formatUsd(rep.expectedBalanceMicroUsd)}`);
      } else {
        notify(`租户 #${tenantId} 账实一致（${formatUsd(rep.expectedBalanceMicroUsd)}）`);
      }
      refreshAll();
    } catch (err) {
      handleAuthError(err, '对账失败');
    }
  }

  async function handleLedgerTenantFilterChange(tenantId: string) {
    setLedgerTenantFilter(tenantId);
    ledgerTenantFilterRef.current = tenantId;
    if (!getAdminToken()) return;
    const epoch = ++ledgerEpochRef.current;
    const pageUrl = tenantId
      ? `/api/ledger/usage/page?limit=25&tenantId=${encodeURIComponent(tenantId)}`
      : '/api/ledger/usage/page?limit=25';
    setLoading(true);
    try {
      const pageRes = await apiJson<CursorPage<UsageRecord>>(pageUrl);
      if (epoch !== ledgerEpochRef.current) return;
      setUsage(pageRes.data?.items || []);
      setNextCursor(pageRes.data?.nextCursorId ?? null);
      setHasMore(Boolean(pageRes.data?.hasMore));
    } catch (err) {
      if (epoch !== ledgerEpochRef.current) return;
      handleAuthError(err, '加载账本筛选失败');
    } finally {
      if (epoch === ledgerEpochRef.current) {
        setLoading(false);
      }
    }
  }

  async function handleLoadMoreLedger() {
    if (!hasMore || nextCursor === null || loadingMore) return;
    const epoch = ledgerEpochRef.current;
    const tenantParam = ledgerTenantFilter ? `&tenantId=${encodeURIComponent(ledgerTenantFilter)}` : '';
    setLoadingMore(true);
    try {
      const res = await apiJson<CursorPage<UsageRecord>>(
        `/api/ledger/usage/page?limit=25&cursorId=${nextCursor}${tenantParam}`,
      );
      if (epoch !== ledgerEpochRef.current) return;
      const page = res.data;
      setUsage((prev) => {
        const seen = new Set(prev.map((item) => item.id));
        const merged = [...prev];
        for (const row of page.items || []) {
          if (!seen.has(row.id)) merged.push(row);
        }
        return merged;
      });
      setNextCursor(page.nextCursorId ?? null);
      setHasMore(Boolean(page.hasMore));
    } catch (err) {
      handleAuthError(err, '加载更早记录失败');
    } finally {
      setLoadingMore(false);
    }
  }

  return (
    <div className="app-shell">
      <Sidebar
        activeView={view}
        onSelect={setView}
        theme={theme}
        onToggleTheme={() => setTheme((prev) => (prev === 'light' ? 'dark' : 'light'))}
        unlocked={unlocked}
        onOpenAdmin={() => {
          setAdminError('');
          setAdminModalOpen(true);
        }}
      />

      <main className="main-area">
        {isDemoMode() && (
          <div
            style={{
              marginBottom: '12px',
              padding: '8px 14px',
              borderRadius: '8px',
              fontSize: '12px',
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              gap: '12px',
              background: 'var(--bg-subtle, rgba(59, 130, 246, 0.08))',
              border: '1px solid var(--border, rgba(148, 163, 184, 0.25))',
              color: 'var(--text-secondary, inherit)',
            }}
          >
            <span>交互式静态预览模式（浏览器内存模拟数据，支持流式 SSE、切流与实时扣费演示）</span>
            <a
              href="https://github.com/Zhe-Fang/QuotaFlow"
              target="_blank"
              rel="noreferrer"
              style={{ color: 'var(--bar-primary, #2563eb)', fontWeight: 600, whiteSpace: 'nowrap' }}
            >
              GitHub 完整 Docker 部署 →
            </a>
          </div>
        )}
        {view === 'overview' && (
          <OverviewPage
            summary={summary}
            breakdown={breakdown}
            usage={usage}
            wallets={wallets}
            tenants={tenants}
            loading={loading}
            onRefresh={() => {
              refreshAll();
              notify('数据已刷新');
            }}
            onOpenPlayground={() => setView('playground')}
            onTopUp={handleTopUp}
            onSyncWallet={handleSyncWallet}
            onReconcileWallet={handleReconcileWallet}
            onInspectTrace={setSelectedTrace}
          />
        )}
        {view === 'playground' && (
          <PlaygroundPage models={models} onNotify={notify} onCompleted={refreshAll} />
        )}
        {view === 'keys' && (
          <TenantsKeysPage tenants={tenants} keys={keys} onRefresh={refreshAll} onNotify={notify} />
        )}
        {view === 'channels' && (
          <ChannelsModelsPage
            channels={channels}
            models={models}
            onRefresh={refreshAll}
            onNotify={notify}
          />
        )}
        {view === 'ledger' && (
          <LedgerPage
            records={usage}
            tenants={tenants}
            tenantFilter={ledgerTenantFilter}
            onTenantFilterChange={handleLedgerTenantFilterChange}
            hasMore={hasMore}
            loadingMore={loadingMore}
            onLoadMore={handleLoadMoreLedger}
            onInspect={setSelectedTrace}
          />
        )}
        {view === 'alerts' && <AlertsPage alerts={alerts} tenants={tenants} />}
      </main>

      <TraceDrawer record={selectedTrace} tenants={tenants} onClose={() => setSelectedTrace(null)} />

      <AdminModal
        open={adminModalOpen}
        initialToken={getAdminToken()}
        errorMessage={adminError}
        onSubmit={handleUnlock}
        onClose={() => setAdminModalOpen(false)}
      />

      {toasts.length > 0 && (
        <div className="toast-stack" aria-live="polite">
          {toasts.map((t) => (
            <div key={t.id} className={`toast${t.isError ? ' err' : ''}`}>
              {t.message}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
