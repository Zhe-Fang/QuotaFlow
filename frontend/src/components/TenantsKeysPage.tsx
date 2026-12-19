import { useState } from 'react';
import { Copy } from 'lucide-react';
import { ApiKeyEntity, IssuedApiKey, TenantEntity, apiJson, formatShortUsd } from '../api/client';

interface TenantsKeysPageProps {
  tenants: TenantEntity[];
  keys: ApiKeyEntity[];
  onRefresh: () => void;
  onNotify: (msg: string, isError?: boolean) => void;
}

export function TenantsKeysPage({ tenants, keys, onRefresh, onNotify }: TenantsKeysPageProps) {
  const [tenantName, setTenantName] = useState('');
  const [thresholdUsd, setThresholdUsd] = useState('1.00');
  const [keyTenantId, setKeyTenantId] = useState<number>(tenants[0]?.id || 1);
  const [keyName, setKeyName] = useState('业务接入密钥');
  const [rpmLimit, setRpmLimit] = useState(60);
  const [issuedKey, setIssuedKey] = useState<IssuedApiKey | null>(null);

  const nameOfTenant = (id: number) => tenants.find((t) => t.id === id)?.name || `租户 #${id}`;

  async function handleCreateTenant() {
    if (!tenantName.trim()) return onNotify('请填写租户名称', true);
    const alertThresholdMicroUsd = Math.max(0, Math.round((Number(thresholdUsd) || 0) * 1_000_000));
    try {
      await apiJson('/api/tenant/tenants', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: tenantName.trim(), alertThresholdMicroUsd }),
      });
      setTenantName('');
      onNotify('租户已创建');
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '创建租户失败', true);
    }
  }

  async function handleIssueKey() {
    if (!keyName.trim()) return onNotify('请填写密钥名称', true);
    try {
      const res = await apiJson<IssuedApiKey>('/api/tenant/keys', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          tenantId: keyTenantId || tenants[0]?.id || 1,
          name: keyName.trim(),
          rpmLimit,
        }),
      });
      setIssuedKey(res.data);
      onNotify('已签发新的 API Key');
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '签发密钥失败', true);
    }
  }

  async function handleDisableKey(id: number) {
    try {
      await apiJson(`/api/tenant/keys/${id}/disable`, { method: 'POST' });
      onNotify(`密钥 #${id} 已吊销`);
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '吊销密钥失败', true);
    }
  }

  return (
    <div className="page-container">
      <div className="page-header">
        <h1 className="page-title">租户与密钥</h1>
      </div>

      {issuedKey && (
        <div className="secret-banner">
          <div>
            <div style={{ fontSize: 12.5, color: 'var(--text-muted)' }}>
              新 API Key 仅展示这一次，请立即妥善保存：
            </div>
            <div className="mono" style={{ fontWeight: 600, marginTop: 4 }}>
              {issuedKey.rawApiKey}
            </div>
          </div>
          <button
            type="button"
            className="btn btn-sm"
            onClick={() => {
              navigator.clipboard?.writeText(issuedKey.rawApiKey);
              onNotify('已复制 API Key');
            }}
          >
            <Copy />
            <span>复制密钥</span>
          </button>
        </div>
      )}

      <div className="two-col">
        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">新建租户</h2>
          </div>
          <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: 12, paddingTop: 4 }}>
            <div className="field-grid">
              <div className="field">
                <label htmlFor="t-name">租户名称</label>
                <input
                  id="t-name"
                  className="input"
                  value={tenantName}
                  placeholder="例如：数据分析团队"
                  onChange={(e) => setTenantName(e.target.value)}
                />
              </div>
              <div className="field">
                <label htmlFor="t-thresh">低余额提醒线（美元）</label>
                <input
                  id="t-thresh"
                  className="input mono"
                  type="number"
                  step="0.5"
                  min="0"
                  value={thresholdUsd}
                  onChange={(e) => setThresholdUsd(e.target.value)}
                />
              </div>
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <button type="button" className="btn btn-primary btn-sm" onClick={handleCreateTenant}>
                创建租户
              </button>
            </div>
          </div>
        </div>

        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">签发 API Key</h2>
          </div>
          <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: 12, paddingTop: 4 }}>
            <div className="field-grid">
              <div className="field">
                <label htmlFor="k-tenant">所属租户</label>
                <select
                  id="k-tenant"
                  className="select"
                  value={keyTenantId}
                  onChange={(e) => setKeyTenantId(Number(e.target.value))}
                >
                  {tenants.map((t) => (
                    <option key={t.id} value={t.id}>
                      {t.name} (#{t.id})
                    </option>
                  ))}
                </select>
              </div>
              <div className="field">
                <label htmlFor="k-rpm">每分钟限额 (RPM)</label>
                <input
                  id="k-rpm"
                  className="input mono"
                  type="number"
                  min={1}
                  value={rpmLimit}
                  onChange={(e) => setRpmLimit(Number(e.target.value) || 60)}
                />
              </div>
            </div>
            <div className="field">
              <label htmlFor="k-name">密钥备注名</label>
              <input
                id="k-name"
                className="input"
                value={keyName}
                onChange={(e) => setKeyName(e.target.value)}
              />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <button type="button" className="btn btn-primary btn-sm" onClick={handleIssueKey}>
                生成密钥
              </button>
            </div>
          </div>
        </div>
      </div>

      <div className="panel">
        <div className="panel-header">
          <h2 className="panel-title">API Key 列表</h2>
          <span className="panel-meta">共 {keys.length} 个</span>
        </div>
        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>密钥名称</th>
                <th>所属租户</th>
                <th>前缀</th>
                <th>速率限制</th>
                <th>告警阈值</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {keys.length === 0 ? (
                <tr>
                  <td colSpan={7} className="empty-cell">
                    暂无 API Key
                  </td>
                </tr>
              ) : (
                keys.map((k) => {
                  const tenant = tenants.find((t) => t.id === k.tenantId);
                  return (
                    <tr key={k.id}>
                      <td>
                        <strong>{k.name}</strong>
                      </td>
                      <td>
                        {nameOfTenant(k.tenantId)}
                        <span className="tenant-id-tag mono">(#{k.tenantId})</span>
                      </td>
                      <td className="mono">{k.keyPrefix}</td>
                      <td className="mono">{k.rpmLimit} 次/分</td>
                      <td className="mono">{formatShortUsd(tenant?.alertThresholdMicroUsd ?? 0)}</td>
                      <td>
                        <span className="status-cell">
                          <span className={`dot ${k.enabled ? 'ok' : 'err'}`} />
                          <span>{k.enabled ? '启用中' : '已吊销'}</span>
                        </span>
                      </td>
                      <td>
                        {k.enabled ? (
                          <button
                            type="button"
                            className="text-action danger"
                            onClick={() => handleDisableKey(k.id)}
                          >
                            吊销
                          </button>
                        ) : (
                          <span style={{ color: 'var(--text-muted)', fontSize: 12.5 }}>已停用</span>
                        )}
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
