import { useMemo, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import {
  BreakdownItem,
  TenantEntity,
  UsageBreakdown,
  UsageRecord,
  UsageSummary,
  WalletSnapshot,
  formatChannelName,
  formatNum,
  formatShortUsd,
  formatUsd,
} from '../api/client';

interface OverviewPageProps {
  summary: UsageSummary | null;
  breakdown: UsageBreakdown;
  usage: UsageRecord[];
  wallets: WalletSnapshot[];
  tenants: TenantEntity[];
  loading: boolean;
  onRefresh: () => void;
  onOpenPlayground: () => void;
  onTopUp: (tenantId: number, microUsd: number) => void;
  onSyncWallet: (tenantId: number) => void;
  onReconcileWallet: (tenantId: number) => void;
  onInspectTrace: (record: UsageRecord) => void;
}

function percentile(sorted: number[], p: number): number {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1));
  return sorted[idx];
}

function niceMaxTick(maxVal: number): number {
  if (maxVal <= 40) return 40;
  if (maxVal <= 100) return Math.ceil(maxVal / 20) * 20;
  if (maxVal <= 200) return 200;
  return Math.ceil(maxVal / 50) * 50;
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
  const [hoveredIdx, setHoveredIdx] = useState<number | null>(null);

  const recent20 = useMemo(() => [...usage.slice(0, 20)].reverse(), [usage]);

  const latencyStats = useMemo(() => {
    const vals = recent20.map((u) => Number(u.latencyMs) || 0).sort((a, b) => a - b);
    const p50 = percentile(vals, 0.5);
    const p95 = percentile(vals, 0.95);
    const max = vals.length ? vals[vals.length - 1] : 0;
    return { p50, p95, max, yMax: niceMaxTick(max) };
  }, [recent20]);

  const breakdownItems: BreakdownItem[] =
    breakdownMode === 'model' ? breakdown.byModel : breakdown.byChannel;

  const totalBreakdownReqs = useMemo(
    () => breakdownItems.reduce((acc, it) => acc + (Number(it.requests) || 0), 0),
    [breakdownItems],
  );

  const tenantName = (tenantId: number) => {
    const t = tenants.find((item) => Number(item.id) === Number(tenantId));
    return t ? t.name : `Tenant #${tenantId}`;
  };

  // SVG chart geometry
  const svgW = 580;
  const svgH = 224;
  const padL = 52;
  const padR = 14;
  const padT = 14;
  const padB = 28;
  const plotW = svgW - padL - padR;
  const plotH = svgH - padT - padB;
  const yTicks = [0, 0.25, 0.5, 0.75, 1].map((f) => Math.round(latencyStats.yMax * f));
  const barCount = Math.max(recent20.length, 20);
  const slotW = plotW / barCount;
  const barW = Math.max(10, Math.min(18, slotW * 0.68));
  const hoveredRecord = hoveredIdx !== null ? recent20[hoveredIdx] : null;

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
        {/* Left: Request Latency */}
        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">请求延迟分布</h2>
            <span className="panel-meta mono">
              中位 {latencyStats.p50}ms · 95分位 {latencyStats.p95}ms · 峰值 {latencyStats.max}ms
            </span>
          </div>
          <div className="chart-wrap">
            {hoveredRecord && (
              <div className="chart-tooltip mono">
                {hoveredRecord.requestId.slice(0, 14)} · {formatChannelName(hoveredRecord.channelName)} · {hoveredRecord.latencyMs}ms
              </div>
            )}
            <svg viewBox={`0 0 ${svgW} ${svgH}`} width="100%" height="224" role="img" aria-label="Request latency bar chart">
              {yTicks.map((tick) => {
                const y = padT + plotH - (tick / latencyStats.yMax) * plotH;
                return (
                  <g key={tick}>
                    <line
                      x1={padL}
                      y1={y}
                      x2={svgW - padR}
                      y2={y}
                      stroke="var(--border)"
                      strokeDasharray={tick === 0 ? undefined : '3 3'}
                      strokeWidth="1"
                    />
                    <text
                      x={padL - 10}
                      y={y + 4}
                      textAnchor="end"
                      fill="var(--text-muted)"
                      fontSize="11.5"
                      fontFamily="var(--font-mono)"
                    >
                      {tick} ms
                    </text>
                  </g>
                );
              })}

              {recent20.map((rec, idx) => {
                const ms = Math.max(0, Number(rec.latencyMs) || 0);
                const h = Math.max(3, (ms / latencyStats.yMax) * plotH);
                const x = padL + idx * slotW + (slotW - barW) / 2;
                const y = padT + plotH - h;
                const isBackup = String(rec.channelName || '').toLowerCase().includes('backup');
                const isHighlight = isBackup || (ms >= 100 && ms >= latencyStats.p95);
                const labelIndex = idx + 1;
                const showTick = labelIndex === 1 || labelIndex === 5 || labelIndex === 10 || labelIndex === 15 || labelIndex === recent20.length;
                return (
                  <g
                    key={rec.requestId + idx}
                    style={{ cursor: 'pointer' }}
                    onMouseEnter={() => setHoveredIdx(idx)}
                    onMouseLeave={() => setHoveredIdx(null)}
                    onClick={() => onInspectTrace(rec)}
                  >
                    <rect
                      x={x}
                      y={y}
                      width={barW}
                      height={h}
                      rx="3"
                      fill={isHighlight ? 'var(--bar-failover)' : 'var(--bar-primary)'}
                      opacity={hoveredIdx === null || hoveredIdx === idx ? 1 : 0.45}
                    />
                    {showTick && (
                      <text
                        x={x + barW / 2}
                        y={svgH - 8}
                        textAnchor="middle"
                        fill="var(--text-muted)"
                        fontSize="11.5"
                        fontFamily="var(--font-mono)"
                      >
                        {labelIndex}
                      </text>
                    )}
                  </g>
                );
              })}

              {recent20.length === 0 && (
                <text
                  x={padL + plotW / 2}
                  y={padT + plotH / 2}
                  textAnchor="middle"
                  fill="var(--text-muted)"
                  fontSize="13"
                >
                  暂无延迟采样数据
                </text>
              )}
            </svg>
          </div>
        </div>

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

      {/* Bottom: Stripe-Style Tenant Wallets Table */}
      <section className="panel">
        <div className="panel-header">
          <h2 className="panel-title">租户钱包</h2>
        </div>
        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>租户</th>
                <th>实时余额</th>
                <th>累计充值</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {wallets.length === 0 ? (
                <tr>
                  <td colSpan={5} className="empty-cell">
                    暂无租户钱包数据
                  </td>
                </tr>
              ) : (
                wallets.map((w) => (
                  <tr key={w.tenantId}>
                    <td>
                      <strong>{tenantName(w.tenantId)}</strong>
                      <span className="tenant-id-tag mono">(#{w.tenantId})</span>
                    </td>
                    <td className="mono">{formatUsd(w.redisBalanceMicroUsd)}</td>
                    <td className="mono">{formatShortUsd(w.totalTopupMicroUsd)}</td>
                    <td>
                      <span className="status-cell">
                        <span className={`dot ${w.aligned ? 'ok' : 'warn'}`} />
                        <span>{w.aligned ? '已同步' : '待同步'}</span>
                      </span>
                    </td>
                    <td>
                      <div className="actions-row">
                        <button
                          type="button"
                          className="text-action"
                          title="为该租户增加 $5.00 可用额度"
                          onClick={() => onTopUp(w.tenantId, 5_000_000)}
                        >
                          +$5 充值
                        </button>
                        <button
                          type="button"
                          className="text-action"
                          title="将当前实时余额保存至持久账面"
                          onClick={() => onSyncWallet(w.tenantId)}
                        >
                          保存账面
                        </button>
                        <button
                          type="button"
                          className="text-action"
                          title="按充值总额减历史消费流水自动核对并校准余额"
                          onClick={() => onReconcileWallet(w.tenantId)}
                        >
                          一键对账
                        </button>
                      </div>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
