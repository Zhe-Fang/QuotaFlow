import { useState } from 'react';
import {
  ModelPricingEntity,
  UpstreamChannelEntity,
  apiJson,
  formatChannelName,
  formatNum,
  formatPerMillionUsd,
} from '../api/client';

interface ChannelsModelsPageProps {
  channels: UpstreamChannelEntity[];
  models: ModelPricingEntity[];
  onRefresh: () => void;
  onNotify: (msg: string, isError?: boolean) => void;
}

export function ChannelsModelsPage({ channels, models, onRefresh, onNotify }: ChannelsModelsPageProps) {
  const [chName, setChName] = useState('');
  const [chUrl, setChUrl] = useState('');
  const [chKey, setChKey] = useState('');
  const [chPriority, setChPriority] = useState(0);

  const [mdName, setMdName] = useState('');
  const [mdInUsdPerM, setMdInUsdPerM] = useState('0.50');
  const [mdOutUsdPerM, setMdOutUsdPerM] = useState('1.50');
  const [mdMax, setMdMax] = useState(1024);
  const [submitting, setSubmitting] = useState(false);

  function fillDeepSeekPreset() {
    setChName('deepseek-live');
    setChUrl('https://api.deepseek.com/v1');
    setChPriority(0);
    onNotify('已填入 DeepSeek 配置，请粘贴你的 API Key 后点击添加渠道');
  }

  async function handleAddChannel() {
    if (submitting) return;
    if (!chName.trim() || !chUrl.trim()) return onNotify('请填写渠道名称与接口地址', true);
    setSubmitting(true);
    try {
      await apiJson('/api/tenant/channels', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: chName.trim(),
          baseUrl: chUrl.trim(),
          apiKey: chKey.trim() || 'sk-placeholder',
          priority: chPriority,
          timeoutMs: 8000,
        }),
      });
      setChName('');
      setChUrl('');
      setChKey('');
      onNotify('上游渠道已添加');
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '添加渠道失败', true);
    } finally {
      setSubmitting(false);
    }
  }

  async function handleToggleChannel(ch: UpstreamChannelEntity) {
    if (submitting) return;
    setSubmitting(true);
    try {
      await apiJson(`/api/tenant/channels/${ch.id}/toggle?enabled=${!ch.enabled}`, { method: 'POST' });
      onNotify(`${ch.name} 已${!ch.enabled ? '启用' : '停用'}`);
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '更新渠道状态失败', true);
    } finally {
      setSubmitting(false);
    }
  }

  async function handleSaveModel() {
    if (submitting) return;
    if (!mdName.trim()) return onNotify('请填写模型名称', true);
    const inputPricePer1kMicroUsd = Math.max(0, Math.round((Number(mdInUsdPerM) || 0) * 1000));
    const outputPricePer1kMicroUsd = Math.max(0, Math.round((Number(mdOutUsdPerM) || 0) * 1000));
    setSubmitting(true);
    try {
      await apiJson('/api/tenant/models', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          modelName: mdName.trim(),
          inputPricePer1kMicroUsd,
          outputPricePer1kMicroUsd,
          defaultMaxTokens: mdMax,
        }),
      });
      setMdName('');
      onNotify('模型定价已保存');
      onRefresh();
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '保存模型失败', true);
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div className="page-container">
      <div className="page-header">
        <h1 className="page-title">模型与渠道</h1>
      </div>

      {/* Upstream Channels */}
      <div className="panel">
        <div className="panel-header">
          <h2 className="panel-title">上游渠道</h2>
          <span className="panel-meta">优先级数字越小越先路由</span>
        </div>
        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>渠道名称</th>
                <th>接口地址</th>
                <th>优先级</th>
                <th>超时</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {channels.map((ch) => (
                <tr key={ch.id}>
                  <td>
                    <strong>{formatChannelName(ch.name)}</strong>
                    {ch.name.startsWith('mock-') && (
                      <span className="tenant-id-tag mono">({ch.name})</span>
                    )}
                  </td>
                  <td className="mono">{ch.baseUrl}</td>
                  <td className="mono">{ch.priority}</td>
                  <td className="mono">{ch.timeoutMs} ms</td>
                  <td>
                    <span className="status-cell">
                      <span className={`dot ${ch.enabled ? 'ok' : 'err'}`} />
                      <span>{ch.enabled ? '启用中' : '已停用'}</span>
                    </span>
                  </td>
                  <td>
                    <button type="button" className="text-action" onClick={() => handleToggleChannel(ch)}>
                      {ch.enabled ? '停用' : '启用'}
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>

      {/* Model Pricing */}
      <div className="panel">
        <div className="panel-header">
          <h2 className="panel-title">模型定价</h2>
          <span className="panel-meta">计价单位：美元 / 百万 Token</span>
        </div>
        <div className="table-scroll">
          <table className="data-table">
            <thead>
              <tr>
                <th>模型名称</th>
                <th>输入单价 ($ / 百万 Token)</th>
                <th>输出单价 ($ / 百万 Token)</th>
                <th>单次最大回复长度</th>
                <th>状态</th>
              </tr>
            </thead>
            <tbody>
              {models.map((m) => (
                <tr key={m.id}>
                  <td className="mono" style={{ fontWeight: 600 }}>
                    {m.modelName}
                  </td>
                  <td className="mono">{formatPerMillionUsd(m.inputPricePer1kMicroUsd)}</td>
                  <td className="mono">{formatPerMillionUsd(m.outputPricePer1kMicroUsd)}</td>
                  <td className="mono">{formatNum(m.defaultMaxTokens)}</td>
                  <td>
                    <span className="status-cell">
                      <span className={`dot ${m.enabled ? 'ok' : 'err'}`} />
                      <span>{m.enabled ? '启用中' : '已停用'}</span>
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>

      {/* Add Channel & Upsert Model Forms */}
      <div className="two-col">
        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">新增上游渠道</h2>
            <button type="button" className="chip" onClick={fillDeepSeekPreset}>
              一键填入 DeepSeek
            </button>
          </div>
          <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: 12, paddingTop: 4 }}>
            <div className="field-grid">
              <div className="field">
                <label htmlFor="ch-name">渠道名称</label>
                <input
                  id="ch-name"
                  className="input"
                  value={chName}
                  placeholder="例如：deepseek-live"
                  onChange={(e) => setChName(e.target.value)}
                />
              </div>
              <div className="field">
                <label htmlFor="ch-prio">优先级（填 0 优先走真实渠道）</label>
                <input
                  id="ch-prio"
                  className="input mono"
                  type="number"
                  value={chPriority}
                  onChange={(e) => setChPriority(Number(e.target.value) || 0)}
                />
              </div>
            </div>
            <div className="field">
              <label htmlFor="ch-url">接口地址 (Base URL)</label>
              <input
                id="ch-url"
                className="input mono"
                value={chUrl}
                placeholder="https://api.deepseek.com/v1"
                onChange={(e) => setChUrl(e.target.value)}
              />
            </div>
            <div className="field">
              <label htmlFor="ch-key">上游 API Key（仅保存在本地数据库）</label>
              <input
                id="ch-key"
                className="input mono"
                type="password"
                value={chKey}
                placeholder="粘贴你的 sk-... 密钥"
                onChange={(e) => setChKey(e.target.value)}
              />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <button type="button" className="btn btn-primary btn-sm" onClick={handleAddChannel}>
                添加渠道
              </button>
            </div>
          </div>
        </div>

        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">保存模型定价</h2>
          </div>
          <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: 12, paddingTop: 4 }}>
            <div className="field">
              <label htmlFor="md-name">模型名称（需与上游接口一致）</label>
              <input
                id="md-name"
                className="input mono"
                value={mdName}
                placeholder="例如：deepseek-flash 或 deepseek-chat"
                onChange={(e) => setMdName(e.target.value)}
              />
            </div>
            <div className="field-grid">
              <div className="field">
                <label htmlFor="md-in">输入单价（美元 / 百万 Token）</label>
                <input
                  id="md-in"
                  className="input mono"
                  type="number"
                  step="0.05"
                  min="0"
                  value={mdInUsdPerM}
                  onChange={(e) => setMdInUsdPerM(e.target.value)}
                />
              </div>
              <div className="field">
                <label htmlFor="md-out">输出单价（美元 / 百万 Token）</label>
                <input
                  id="md-out"
                  className="input mono"
                  type="number"
                  step="0.05"
                  min="0"
                  value={mdOutUsdPerM}
                  onChange={(e) => setMdOutUsdPerM(e.target.value)}
                />
              </div>
            </div>
            <div className="field">
              <label htmlFor="md-max">单次最大回复长度 (Tokens)</label>
              <input
                id="md-max"
                className="input mono"
                type="number"
                value={mdMax}
                onChange={(e) => setMdMax(Number(e.target.value) || 1024)}
              />
            </div>
            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <button type="button" className="btn btn-primary btn-sm" onClick={handleSaveModel} disabled={submitting}>
                保存定价
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}
