import { useMemo, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import {
  BreakdownItem,
  TenantEntity,
  UsageBreakdown,
  UsageRecord,
  UsageSummary,
  WalletSnapshot,
  buildTenantNameMap,
  formatChannelName,
  formatNum,
  formatShortUsd,
  formatUsd,
} from '../api/client';
import { LatencyBarChart } from './overview/LatencyBarChart';
import { WalletTable } from './overview/WalletTable';

interface OverviewPageProps {
  summary: UsageSummary | null;
  breakdown: UsageBreakdown;
  usage: UsageRecord[];
  wallets: WalletSnapshot[];
  tenants: TenantEntity[];
  loading: boolean;
  onRefresh: () => void;
  onOpenPlayground: () => void;
  onTopUp: (tenantId: number, microUsd: number) => Promise<void> | void;
  onSyncWallet: (tenantId: number) => Promise<void> | void;
  onReconcileWallet: (tenantId: number) => Promise<void> | void;
  onInspectTrace: (record: UsageRecord) => void;
}

export function OverviewPage({
  summary,
  breakdown,
  usage,
  wallets,
  tenants,
  loading,
  onRefresh,
  onOpenPlayground,
  onTopUp,
  onSyncWallet,
  onReconcileWallet,
  onInspectTrace,
}: OverviewPageProps) {
  const [breakdownMode, setBreakdownMode] = useState<'model' | 'channel'>('model');

  const tenantNames = useMemo(() => buildTenantNameMap(tenants), [tenants]);
  const breakdownItems: BreakdownItem[] =
    breakdownMode === 'model' ? breakdown.byModel : breakdown.byChannel;

  const totalBreakdownReqs = useMemo(
    () => breakdownItems.reduce((acc, it) => acc + (Number(it.requests) || 0), 0),
    [breakdownItems],
  );

  return (
    <div className="page-container">
      <div className="page-header">
        <h1 className="page-title">总览</h1>
        <div className="header-actions">
          <button type="button" className="btn" onClick={onRefresh} disabled={loading}>
            <RefreshCw />
            <span>刷新</span>
          </button>
          <button type="button" className="btn btn-primary" onClick={onOpenPlayground}>
            打开演练场
          </button>
        </div>
      </div>

      {/* Unified 4-column KPI Strip */}
      <section className="kpi-strip" aria-label="核心指标">
        <div className="kpi-cell">
          <span className="kpi-label">累计请求</span>
          <span className="kpi-value">{formatNum(summary?.totalRequests ?? 0)}</span>
        </div>
        <div className="kpi-cell">
          <span className="kpi-label">累计字数 (Tokens)</span>
          <span className="kpi-value">{formatNum(summary?.totalTokens ?? 0)}</span>
        </div>
        <div className="kpi-cell">
          <span className="kpi-label">累计费用</span>
          <span className="kpi-value">{formatUsd(summary?.totalCostMicroUsd ?? 0)}</span>
        </div>
        <div className="kpi-cell">
          <span className="kpi-label">平均延迟</span>
          <span className="kpi-value">{Math.round(summary?.avgLatencyMs ?? 0)} ms</span>
        </div>
      </section>

      {/* Asymmetric 2-column Analytics Grid */}
      <section className="analytics-grid">
        <LatencyBarChart usage={usage} onInspectTrace={onInspectTrace} />

        {/* Right: Usage Breakdown */}
        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">用量占比</h2>
            <div className="segmented" role="tablist" aria-label="维度切换">
              <button
                type="button"
                role="tab"
                aria-selected={breakdownMode === 'model'}
                className={breakdownMode === 'model' ? 'active' : ''}
                onClick={() => setBreakdownMode('model')}
              >
                按模型
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={breakdownMode === 'channel'}
                className={breakdownMode === 'channel' ? 'active' : ''}
                onClick={() => setBreakdownMode('channel')}
              >
                按渠道
              </button>
            </div>
          </div>

          <div className="breakdown-list">
            {breakdownItems.length === 0 && (
              <div style={{ color: 'var(--text-muted)', fontSize: 13 }}>暂无调用数据</div>
            )}
            {breakdownItems.slice(0, 5).map((item) => {
              const rawPct = totalBreakdownReqs > 0 ? (item.requests / totalBreakdownReqs) * 100 : 0;
              const pctLabel = rawPct > 0 && rawPct < 1 ? '<1%' : `${Math.round(rawPct)}%`;
              const barPct = Math.max(rawPct > 0 ? 1.5 : 0, Math.min(100, rawPct));
              return (
                <div className="breakdown-row" key={item.name}>
                  <div className="breakdown-head">
                    <span className="breakdown-name">
                      {breakdownMode === 'channel' ? formatChannelName(item.name) : item.name}
                    </span>
                    <span className="breakdown-stats">
                      {pctLabel} · {formatNum(item.requests)} 次 · {formatShortUsd(item.totalCostMicroUsd)}
                    </span>
                  </div>
                  <div className="track">
                    <div className="track-fill" style={{ width: `${barPct}%` }} />
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      </section>

      <WalletTable
        wallets={wallets}
        tenantNames={tenantNames}
        onTopUp={onTopUp}
        onSyncWallet={onSyncWallet}
        onReconcileWallet={onReconcileWallet}
      />
    </div>
  );
}
