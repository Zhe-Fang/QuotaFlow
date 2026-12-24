import { useEffect, useMemo, useState } from 'react';
import { Copy } from 'lucide-react';
import {
  ApiKeyEntity,
  IssuedApiKey,
  TenantEntity,
  apiJson,
  buildTenantNameMap,
  copyToClipboard,
  formatNum,
  formatShortUsd,
  isApiKeyActive,
} from '../api/client';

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
  const [rpmLimit, setRpmLimit] = useState('60');
  const [tpmLimit, setTpmLimit] = useState('60000');
  const [issuedKey, setIssuedKey] = useState<IssuedApiKey | null>(null);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (tenants.length > 0 && !tenants.some((t) => t.id === keyTenantId)) {
      setKeyTenantId(tenants[0].id);
    }
  }, [tenants, keyTenantId]);

  const tenantNames = useMemo(() => buildTenantNameMap(tenants), [tenants]);
  const nameOfTenant = (id: number) => tenantNames.get(Number(id)) || `租户 #${id}`;

  async function handleCreateTenant() {
    if (submitting) return;
    if (!tenantName.trim()) return onNotify('请填写租户名称', true);
    const alertThresholdMicroUsd = Math.max(0, Math.round((Number(thresholdUsd) || 0) * 1_000_000));
    setSubmitting(true);
    try {
      const created = await apiJson<TenantEntity>('/api/tenant/tenants', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: tenantName.trim(), alertThresholdMicroUsd }),
      });
      // Lazily initialize billing wallet so the newly created tenant appears immediately in Overview wallets
      if (created.data?.id) {
        await apiJson(`/api/billing/wallets/${created.data.id}`).catch(() => undefined);
      }
      setTenantName('');
      onNotify('租户已创建并初始化钱包');
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '创建租户失败', true);
    } finally {
      setSubmitting(false);
    }
  }

  async function handleIssueKey() {
    if (submitting) return;
    if (!keyName.trim()) return onNotify('请填写密钥名称', true);
    const parsedRpm = Math.max(1, Math.floor(Number(rpmLimit) || 60));
    const parsedTpm = Math.max(100, Math.floor(Number(tpmLimit) || 60000));
    setSubmitting(true);
    try {
      const res = await apiJson<IssuedApiKey>('/api/tenant/keys', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          tenantId: keyTenantId || tenants[0]?.id || 1,
          keyName: keyName.trim(),
          rpmLimit: parsedRpm,
          tpmLimit: parsedTpm,
        }),
      });
      setIssuedKey(res.data);
      onNotify('已签发新的 API Key');
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '签发密钥失败', true);
    } finally {
      setSubmitting(false);
    }
  }

  async function handleDisableKey(id: number) {
    if (submitting) return;
    setSubmitting(true);
    try {
      await apiJson(`/api/tenant/keys/${id}/disable`, { method: 'POST' });
      onNotify(`密钥 #${id} 已吊销`);
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '吊销密钥失败', true);
    } finally {
      setSubmitting(false);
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
            onClick={async () => {
              const copied = await copyToClipboard(issuedKey.rawApiKey);
              onNotify(copied ? '已复制 API Key' : '浏览器禁止自动复制，请手动选中上方密钥复制', !copied);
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
                  onChange={(e) => setRpmLimit(e.target.value)}
                />
              </div>
            </div>
            <div className="field-grid">
              <div className="field">
                <label htmlFor="k-name">密钥备注名</label>
                <input
                  id="k-name"
                  className="input"
                  value={keyName}
                  onChange={(e) => setKeyName(e.target.value)}
                />
              </div>
              <div className="field">
                <label htmlFor="k-tpm">每分钟 Token 限额 (TPM)</label>
                <input
                  id="k-tpm"
                  className="input mono"
                  type="number"
                  min={100}
                  value={tpmLimit}
                  onChange={(e) => setTpmLimit(e.target.value)}
                />
              </div>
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
                  const active = isApiKeyActive(k);
                  return (
                    <tr key={k.id}>
                      <td>
                        <strong>{k.keyName}</strong>
                      </td>
                      <td>
                        {nameOfTenant(k.tenantId)}
                        <span className="tenant-id-tag mono">(#{k.tenantId})</span>
                      </td>
                      <td className="mono">{k.keyPrefix}</td>
                      <td className="mono">
                        {formatNum(k.rpmLimit)} RPM / {formatNum(k.tpmLimit ?? 60000)} TPM
                      </td>
                      <td className="mono">{formatShortUsd(tenant?.alertThresholdMicroUsd ?? 0)}</td>
                      <td>
                        <span className="status-cell">
                          <span className={`dot ${active ? 'ok' : 'err'}`} />
                          <span>{active ? '启用中' : '已吊销'}</span>
                        </span>
                      </td>
                      <td>
                        {active ? (
                          <button
                            type="button"
                            className="text-action danger"
                            disabled={submitting}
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
