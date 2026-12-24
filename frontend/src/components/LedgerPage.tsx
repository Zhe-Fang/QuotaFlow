import { useMemo, useState } from 'react';
import { TenantEntity, UsageRecord, formatChannelName, formatTime, formatUsd } from '../api/client';

interface LedgerPageProps {
  records: UsageRecord[];
  tenants: TenantEntity[];
  tenantFilter: string;
  onTenantFilterChange: (tenantId: string) => void;
  hasMore: boolean;
  loadingMore: boolean;
  onLoadMore: () => void;
  onInspect: (record: UsageRecord) => void;
}

export function LedgerPage({
  records,
  tenants,
  tenantFilter,
  onTenantFilterChange,
  hasMore,
  loadingMore,
  onLoadMore,
  onInspect,
}: LedgerPageProps) {
  const [query, setQuery] = useState('');

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    return records.filter((u) => {
      if (tenantFilter && String(u.tenantId) !== tenantFilter) return false;
      if (!q) return true;
      return [u.requestId, u.modelName, u.channelName, u.status].some((v) =>
        String(v || '').toLowerCase().includes(q),
      );
    });
  }, [records, tenantFilter, query]);

  return (
    <div className="page-container">
      <div className="page-header">
        <h1 className="page-title">调用账本</h1>
      </div>

      <div className="panel">
        <div className="panel-header">
          <h2 className="panel-title">请求流水</h2>
          <div className="filter-bar">
            <select
              className="select"
              style={{ width: 170 }}
              value={tenantFilter}
              onChange={(e) => onTenantFilterChange(e.target.value)}
              aria-label="按租户筛选"
            >
              <option value="">全部租户</option>
              {tenants.map((t) => (
                <option key={t.id} value={String(t.id)}>
                  {t.name} (#{t.id})
                </option>
              ))}
            </select>
            <input
              className="input"
              style={{ width: 230 }}
              value={query}
              placeholder="搜索请求 ID、模型或渠道..."
              onChange={(e) => setQuery(e.target.value)}
            />
          </div>
        </div>

        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>请求 ID</th>
                <th>租户</th>
                <th>模型</th>
                <th>渠道</th>
                <th>Tokens (入/出)</th>
                <th>预扣 → 实扣</th>
                <th>扣费后余额</th>
                <th>耗时</th>
                <th>时间</th>
              </tr>
            </thead>
            <tbody>
              {filtered.length === 0 ? (
                <tr>
                  <td colSpan={9} className="empty-cell">
                    暂无匹配的账本记录
                  </td>
                </tr>
              ) : (
                filtered.map((u) => {
                  const isBackup = String(u.channelName).toLowerCase().includes('backup');
                  return (
                    <tr
                      key={u.id}
                      className="clickable"
                      tabIndex={0}
                      onClick={() => onInspect(u)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          onInspect(u);
                        }
                      }}
                    >
                      <td className="mono" style={{ fontWeight: 500 }}>
                        {u.requestId.slice(0, 18)}
                      </td>
                      <td className="mono">#{u.tenantId}</td>
                      <td className="mono">{u.modelName}</td>
                      <td>
                        <span className="status-cell">
                          <span className={`dot ${isBackup ? 'warn' : 'ok'}`} />
                          <span>{formatChannelName(u.channelName)}</span>
                        </span>
                      </td>
                      <td className="mono">
                        {u.promptTokens} / {u.completionTokens}
                      </td>
                      <td className="mono">
                        {formatUsd(u.reservedMicroUsd)} → <strong>{formatUsd(u.actualCostMicroUsd)}</strong>
                      </td>
                      <td className="mono">{formatUsd(u.balanceAfterMicroUsd)}</td>
                      <td className="mono">{u.latencyMs} ms</td>
                      <td className="mono" style={{ color: 'var(--text-muted)' }}>
                        {formatTime(u.occurredAt)}
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        <div className="table-footer">
          <span>
            当前展示 {filtered.length} / 已加载 {records.length} 条{hasMore ? ' · 可继续翻页' : ' · 已加载全部'}
          </span>
          {hasMore && (
            <button type="button" className="btn btn-sm" onClick={onLoadMore} disabled={loadingMore}>
              {loadingMore ? '加载中...' : '加载更早记录'}
            </button>
          )}
        </div>
      </div>
    </div>
  );
}
