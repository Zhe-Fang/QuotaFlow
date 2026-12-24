import { useMemo } from 'react';
import { AlertRecord, TenantEntity, buildTenantNameMap, formatAlertType, formatTime, formatUsd } from '../api/client';

interface AlertsPageProps {
  alerts: AlertRecord[];
  tenants: TenantEntity[];
}

export function AlertsPage({ alerts, tenants }: AlertsPageProps) {
  const tenantNames = useMemo(() => buildTenantNameMap(tenants), [tenants]);
  const tenantName = (id: number) => {
    const name = tenantNames.get(Number(id));
    return name ? `${name} (#${id})` : `Tenant #${id}`;
  };

  return (
    <div className="page-container">
      <div className="page-header">
        <h1 className="page-title">告警记录</h1>
      </div>

      <div className="panel">
        <div className="panel-header">
          <h2 className="panel-title">余额提醒与超时退费记录</h2>
          <span className="panel-meta">近期 {alerts.length} 条</span>
        </div>
        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>ID</th>
                <th>租户</th>
                <th>事件类型</th>
                <th>详情说明</th>
                <th>当时余额</th>
                <th>阈值 / 退还额</th>
                <th>时间</th>
              </tr>
            </thead>
            <tbody>
              {alerts.length === 0 ? (
                <tr>
                  <td colSpan={7} className="empty-cell">
                    暂无告警或超时回滚记录
                  </td>
                </tr>
              ) : (
                alerts.map((a) => (
                  <tr key={a.id}>
                    <td className="mono">#{a.id}</td>
                    <td>{tenantName(a.tenantId)}</td>
                    <td>
                      <span className="status-cell">
                        <span className={`dot ${a.alertType === 'LOW_BALANCE' ? 'warn' : 'err'}`} />
                        <span>{formatAlertType(a.alertType)}</span>
                      </span>
                    </td>
                    <td style={{ whiteSpace: 'normal', minWidth: 260 }}>{a.message}</td>
                    <td className="mono">{formatUsd(a.balanceMicroUsd)}</td>
                    <td className="mono">{formatUsd(a.thresholdMicroUsd)}</td>
                    <td className="mono" style={{ color: 'var(--text-muted)' }}>
                      {formatTime(a.createdAt)}
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
