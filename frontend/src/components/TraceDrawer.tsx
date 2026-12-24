import { useMemo } from 'react';
import { X } from 'lucide-react';
import {
  TenantEntity,
  UsageRecord,
  buildTenantNameMap,
  formatChannelName,
  formatStatusLabel,
  formatTime,
  formatUsd,
} from '../api/client';

interface TraceDrawerProps {
  record: UsageRecord | null;
  tenants: TenantEntity[];
  onClose: () => void;
}

export function TraceDrawer({ record, tenants, onClose }: TraceDrawerProps) {
  const tenantNames = useMemo(() => buildTenantNameMap(tenants), [tenants]);
  if (!record) return null;
  const tenantName = tenantNames.get(Number(record.tenantId));
  const refundMicro = Math.max(0, record.reservedMicroUsd - record.actualCostMicroUsd);

  return (
    <div className="drawer-backdrop" onClick={onClose} role="dialog" aria-modal="true" aria-label="请求计费明细">
      <div className="drawer" onClick={(e) => e.stopPropagation()}>
        <div className="drawer-header">
          <div>
            <h2 className="panel-title">请求明细</h2>
            <div className="mono" style={{ fontSize: 12, color: 'var(--text-muted)', marginTop: 3 }}>
              {record.requestId}
            </div>
          </div>
          <button type="button" className="icon-btn" onClick={onClose} aria-label="关闭抽屉">
            <X />
          </button>
        </div>

        <div className="drawer-body">
          <div className="kv-list">
            <div className="kv-row">
              <span className="kv-key">状态</span>
              <span className="status-cell">
                <span
                  className={`dot ${record.status === 'SUCCEEDED' ? 'ok' : record.status === 'PARTIAL' ? 'warn' : 'err'}`}
                />
                <span>{formatStatusLabel(record.status)}</span>
              </span>
            </div>
            <div className="kv-row">
              <span className="kv-key">所属租户</span>
              <span className="kv-val">
                {tenantName || `租户 #${record.tenantId}`}{' '}
                <span className="mono" style={{ color: 'var(--text-muted)' }}>
                  (#{record.tenantId} · 密钥 #{record.apiKeyId})
                </span>
              </span>
            </div>
            <div className="kv-row">
              <span className="kv-key">模型</span>
              <span className="kv-val mono">{record.modelName}</span>
            </div>
            <div className="kv-row">
              <span className="kv-key">上游渠道</span>
              <span className="kv-val">{formatChannelName(record.channelName)}</span>
            </div>
            <div className="kv-row">
              <span className="kv-key">耗时</span>
              <span className="kv-val mono">{record.latencyMs} ms</span>
            </div>
            <div className="kv-row">
              <span className="kv-key">时间</span>
              <span className="kv-val mono">{formatTime(record.occurredAt)}</span>
            </div>
          </div>

          <div>
            <div style={{ fontSize: 12.5, fontWeight: 600, color: 'var(--text-muted)', marginBottom: 8 }}>
              TOKEN 用量
            </div>
            <div className="kv-list">
              <div className="kv-row">
                <span className="kv-key">输入 Tokens</span>
                <span className="kv-val mono">{record.promptTokens}</span>
              </div>
              <div className="kv-row">
                <span className="kv-key">输出 Tokens</span>
                <span className="kv-val mono">{record.completionTokens}</span>
              </div>
              <div className="kv-row">
                <span className="kv-key">总计 Tokens</span>
                <span className="kv-val mono">{record.totalTokens}</span>
              </div>
            </div>
          </div>

          <div>
            <div style={{ fontSize: 12.5, fontWeight: 600, color: 'var(--text-muted)', marginBottom: 8 }}>
              计费结算
            </div>
            <div className="kv-list">
              <div className="kv-row">
                <span className="kv-key">预扣金额</span>
                <span className="kv-val mono">{formatUsd(record.reservedMicroUsd)}</span>
              </div>
              <div className="kv-row">
                <span className="kv-key">实际扣费</span>
                <span className="kv-val mono">{formatUsd(record.actualCostMicroUsd)}</span>
              </div>
              <div className="kv-row">
                <span className="kv-key">退还差额</span>
                <span className="kv-val mono">+{formatUsd(refundMicro)}</span>
              </div>
              <div className="kv-row">
                <span className="kv-key">扣费后余额</span>
                <span className="kv-val mono" style={{ fontWeight: 700 }}>
                  {formatUsd(record.balanceAfterMicroUsd)}
                </span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}
