import { useEffect, useRef, useState } from 'react';
import { Copy, Play } from 'lucide-react';
import { ModelPricingEntity, formatChannelName, formatUsd } from '../api/client';

interface PlaygroundPageProps {
  models: ModelPricingEntity[];
  onNotify: (msg: string, isError?: boolean) => void;
  onCompleted: () => void;
}

interface ReceiptState {
  status: string;
  channel: string;
  tokens: string;
  cost: string;
  balance: string;
}

const PRESET_KEYS = [
  { value: 'qf_live_datapilot_demo_key_2026', label: '核心研发组（60 次/分）' },
  { value: 'qf_live_demolab_rate_test_2026', label: '测试沙箱组（5 次/分，适合测限流）' },
];

export function PlaygroundPage({ models, onNotify, onCompleted }: PlaygroundPageProps) {
  const activeModels = models.filter((m) => m.enabled);
  const [apiKey, setApiKey] = useState(PRESET_KEYS[0].value);
  const [model, setModel] = useState(activeModels[0]?.modelName || 'gpt-6.1-sol');

  useEffect(() => {
    if (activeModels.length > 0 && !activeModels.some((m) => m.modelName === model)) {
      setModel(activeModels[0].modelName);
    }
  }, [activeModels, model]);
  const [maxTokens, setMaxTokens] = useState(128);
  const [idempotencyKey, setIdempotencyKey] = useState('');
  const [streamMode, setStreamMode] = useState(false);
  const [prompt, setPrompt] = useState('总结第四季度业务核心指标，并指出异常波动项。');
  const [snippetTab, setSnippetTab] = useState<'python' | 'curl'>('python');
  const [running, setRunning] = useState(false);
  const abortControllerRef = useRef<AbortController | null>(null);

  useEffect(() => {
    return () => {
      // Abort any in-flight SSE stream when leaving Playground to avoid silent background billing
      abortControllerRef.current?.abort();
    };
  }, []);
  const [output, setOutput] = useState('点击发送请求，实时查看 OpenAI 兼容返回内容与计费回执。');
  const [receipt, setReceipt] = useState<ReceiptState>({
    status: '-',
    channel: '-',
    tokens: '-',
    cost: '-',
    balance: '-',
  });

  async function runSingleCall(overridePrompt?: string, overrideKey?: string, overrideIdem?: string, forceStream?: boolean) {
    const resolvedPrompt = overridePrompt ?? prompt;
    const resolvedKey = overrideKey ?? apiKey;
    const resolvedIdem = overrideIdem ?? idempotencyKey.trim();
    const useStream = forceStream ?? streamMode;

    setRunning(true);
    setOutput(useStream ? '' : 'Sending request...');

    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${resolvedKey}`,
    };
    if (resolvedIdem) {
      headers['Idempotency-Key'] = resolvedIdem;
    }

    abortControllerRef.current?.abort();
    const controller = new AbortController();
    abortControllerRef.current = controller;

    try {
      const res = await fetch('/v1/chat/completions', {
        method: 'POST',
        headers,
        signal: controller.signal,
        body: JSON.stringify({
          model,
          messages: [{ role: 'user', content: resolvedPrompt }],
          max_tokens: maxTokens,
          temperature: 0.2,
          stream: useStream,
        }),
      });

      if (useStream && res.ok && res.body) {
        const reader = res.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';
        let assembled = '';
        let usageSummary = '-';
        let streamErrorMsg: string | null = null;

        const processSseLine = (rawLine: string) => {
          const line = rawLine.trim();
          if (!line.startsWith('data:')) return;
          const payload = line.slice(5).trim();
          if (!payload || payload === '[DONE]') return;
          try {
            const frame = JSON.parse(payload);
            if (frame.error) {
              streamErrorMsg = typeof frame.error === 'string' ? frame.error : frame.error.message || JSON.stringify(frame.error);
              return;
            }
            const delta = frame.choices?.[0]?.delta?.content;
            if (delta) {
              assembled += delta;
              setOutput(assembled);
            }
            if (frame.usage) {
              usageSummary = `${frame.usage.prompt_tokens}/${frame.usage.completion_tokens} (${frame.usage.total_tokens})`;
            }
          } catch {
            // ignore non-JSON SSE comments
          }
        };

        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          const lines = buffer.split('\n');
          buffer = lines.pop() || '';
          for (const rawLine of lines) {
            processSseLine(rawLine);
          }
        }
        buffer += decoder.decode();
        if (buffer.trim()) {
          for (const rawLine of buffer.split('\n')) {
            processSseLine(rawLine);
          }
        }

        if (streamErrorMsg) {
          setOutput(assembled ? `${assembled}\n\n[流式错误] ${streamErrorMsg}` : `[流式错误] ${streamErrorMsg}`);
          setReceipt({
            status: 'SSE Error',
            channel: res.headers.get('X-QuotaFlow-Channel') || '流式直连',
            tokens: usageSummary,
            cost: '按实结算',
            balance: '刷新后查看',
          });
          onNotify(`流式返回错误：${streamErrorMsg}`, true);
        } else {
          setReceipt({
            status: `${res.status} SSE`,
            channel: res.headers.get('X-QuotaFlow-Channel') || '流式直连',
            tokens: usageSummary,
            cost: '已实时结算',
            balance: '刷新后查看',
          });
          onNotify('流式请求已完成');
        }
        setTimeout(onCompleted, 450);
        return;
      }

      const data = await res.json().catch(() => ({}));
      const costHeader = res.headers.get('X-QuotaFlow-Cost-MicroUsd');
      const balHeader = res.headers.get('X-QuotaFlow-Balance-MicroUsd');
      const chHeader = res.headers.get('X-QuotaFlow-Channel') || '-';
      const usage = data.usage;

      setReceipt({
        status: `HTTP ${res.status}`,
        channel: formatChannelName(chHeader),
        tokens: usage ? `${usage.prompt_tokens}/${usage.completion_tokens} (${usage.total_tokens})` : '-',
        cost: costHeader ? formatUsd(Number(costHeader)) : '$0.000000',
        balance: balHeader ? formatUsd(Number(balHeader)) : '-',
      });
      setOutput(JSON.stringify(data, null, 2));
      onNotify(res.ok ? `调用成功（${formatChannelName(chHeader)}）` : `返回状态 HTTP ${res.status}`, !res.ok);
      setTimeout(onCompleted, 450);
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') {
        return;
      }
      const msg = err instanceof Error ? err.message : 'Request failed';
      setOutput(msg);
      onNotify(msg, true);
    } finally {
      setRunning(false);
    }
  }

  async function runIdempotencyScenario() {
    const key = `idem-${Date.now().toString(36)}`;
    setIdempotencyKey(key);
    await runSingleCall(prompt, apiKey, key, false);
    await runSingleCall(prompt, apiKey, key, false);
  }

  async function runRateLimitBurst() {
    setRunning(true);
    const results: string[] = [];
    try {
      for (let i = 1; i <= 6; i++) {
        const res = await fetch('/v1/chat/completions', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Authorization: `Bearer ${PRESET_KEYS[1].value}`,
          },
          body: JSON.stringify({
            model,
            messages: [{ role: 'user', content: `Rate limit probe #${i}` }],
            max_tokens: 32,
          }),
        });
        results.push(`#${i}: HTTP ${res.status}`);
      }
      setOutput(`限流连发测试（5 次/分租户连续发送 6 次）：\n${results.join('\n')}`);
      setReceipt({ status: '测试完成', channel: 'gateway', tokens: '-', cost: '-', balance: '-' });
      onNotify('限流测试已完成');
      setTimeout(onCompleted, 500);
    } catch (err) {
      onNotify(err instanceof Error ? err.message : '限流测试失败', true);
    } finally {
      setRunning(false);
    }
  }

  const origin = typeof window !== 'undefined' ? window.location.origin : 'http://localhost:8080';
  const snippet =
    snippetTab === 'python'
      ? `from openai import OpenAI

client = OpenAI(
    base_url="${origin}/v1",
    api_key="${apiKey}",
)

resp = client.chat.completions.create(
    model="${model}",
    messages=[{"role": "user", "content": "Summarize Q4 metrics"}],
    max_tokens=${maxTokens},
    stream=${streamMode ? 'True' : 'False'},
)`
      : `curl -X POST ${origin}/v1/chat/completions \\
  -H "Authorization: Bearer ${apiKey}" \\
  -H "Content-Type: application/json" \\
  -d '{"model":"${model}","messages":[{"role":"user","content":"Hello"}],"max_tokens":${maxTokens},"stream":${streamMode}}'`;

  return (
    <div className="page-container">
      <div className="page-header">
        <h1 className="page-title">演练场</h1>
      </div>

      <div className="playground-grid">
        {/* Left: Request Builder */}
        <div className="panel">
          <div className="panel-header">
            <h2 className="panel-title">对话补全测试</h2>
            <label style={{ display: 'inline-flex', alignItems: 'center', gap: 7, fontSize: 13, cursor: 'pointer' }}>
              <input
                type="checkbox"
                checked={streamMode}
                onChange={(e) => setStreamMode(e.target.checked)}
              />
              <span>流式打字机输出</span>
            </label>
          </div>
          <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: 14, paddingTop: 4 }}>
            <div className="field-grid">
              <div className="field">
                <label htmlFor="pg-key">选择测试账号</label>
                <select
                  id="pg-key"
                  className="select"
                  value={apiKey}
                  onChange={(e) => setApiKey(e.target.value)}
                >
                  {PRESET_KEYS.map((k) => (
                    <option key={k.value} value={k.value}>
                      {k.label}
                    </option>
                  ))}
                </select>
              </div>
              <div className="field">
                <label htmlFor="pg-model">模型</label>
                <select
                  id="pg-model"
                  className="select"
                  value={model}
                  onChange={(e) => setModel(e.target.value)}
                >
                  {(activeModels.length ? activeModels : [{ modelName: 'gpt-6.1-sol' } as ModelPricingEntity]).map(
                    (m) => (
                      <option key={m.modelName} value={m.modelName}>
                        {m.modelName}
                      </option>
                    ),
                  )}
                </select>
              </div>
            </div>

            <div className="field-grid">
              <div className="field">
                <label htmlFor="pg-max">最大回复字数上限</label>
                <input
                  id="pg-max"
                  className="input mono"
                  type="number"
                  min={16}
                  max={4096}
                  value={maxTokens}
                  onChange={(e) => setMaxTokens(Number(e.target.value) || 128)}
                />
              </div>
              <div className="field">
                <label htmlFor="pg-idem">防重复请求编号（选填）</label>
                <input
                  id="pg-idem"
                  className="input mono"
                  value={idempotencyKey}
                  placeholder="req-unique-key"
                  onChange={(e) => setIdempotencyKey(e.target.value)}
                />
              </div>
            </div>

            <div className="field">
              <label htmlFor="pg-prompt">提示词</label>
              <textarea
                id="pg-prompt"
                className="textarea"
                value={prompt}
                onChange={(e) => setPrompt(e.target.value)}
              />
            </div>

            <div className="chip-row">
              <button
                type="button"
                className="chip"
                onClick={() => {
                  const p = '[SIMULATE_PRIMARY_FAIL] 主渠道故障，验证自动切换备用渠道';
                  setPrompt(p);
                  runSingleCall(p, apiKey, '', false);
                }}
                disabled={running}
              >
                模拟主备切换
              </button>
              <button
                type="button"
                className="chip"
                onClick={() => {
                  const p = '[SIMULATE_ALL_FAIL] 全渠道不可用，验证预扣额度立即退还';
                  setPrompt(p);
                  runSingleCall(p, apiKey, '', false);
                }}
                disabled={running}
              >
                模拟全故障回滚
              </button>
              <button type="button" className="chip" onClick={runIdempotencyScenario} disabled={running}>
                测试重复提交 (409)
              </button>
              <button type="button" className="chip" onClick={runRateLimitBurst} disabled={running}>
                触发限流 (429)
              </button>
            </div>

            <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
              <button
                type="button"
                className="btn btn-primary"
                onClick={() => runSingleCall()}
                disabled={running}
              >
                <Play />
                <span>{running ? '请求中...' : streamMode ? '发送流式请求' : '发送请求'}</span>
              </button>
            </div>
          </div>
        </div>

        {/* Right: Response & SDK Snippet */}
        <div style={{ display: 'flex', flexDirection: 'column', gap: 20 }}>
          <div className="panel">
            <div className="panel-header">
              <h2 className="panel-title">响应与计费回执</h2>
              <span className="panel-meta mono">{receipt.status}</span>
            </div>
            <div className="panel-body" style={{ display: 'flex', flexDirection: 'column', gap: 14, paddingTop: 4 }}>
              <div className="receipt-strip">
                <div className="receipt-cell">
                  <div className="receipt-label">路由渠道</div>
                  <div className="receipt-val">{receipt.channel}</div>
                </div>
                <div className="receipt-cell">
                  <div className="receipt-label">Tokens</div>
                  <div className="receipt-val">{receipt.tokens}</div>
                </div>
                <div className="receipt-cell">
                  <div className="receipt-label">实扣费用</div>
                  <div className="receipt-val">{receipt.cost}</div>
                </div>
                <div className="receipt-cell">
                  <div className="receipt-label">剩余余额</div>
                  <div className="receipt-val">{receipt.balance}</div>
                </div>
              </div>
              <pre className="code-block" style={{ maxHeight: 230 }}>
                {output}
              </pre>
            </div>
          </div>

          <div className="panel">
            <div className="panel-header">
              <h2 className="panel-title">快速接入代码</h2>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <div className="segmented">
                  <button
                    type="button"
                    className={snippetTab === 'python' ? 'active' : ''}
                    onClick={() => setSnippetTab('python')}
                  >
                    Python
                  </button>
                  <button
                    type="button"
                    className={snippetTab === 'curl' ? 'active' : ''}
                    onClick={() => setSnippetTab('curl')}
                  >
                    cURL
                  </button>
                </div>
                <button
                  type="button"
                  className="btn btn-sm"
                  onClick={() => {
                    navigator.clipboard?.writeText(snippet);
                    onNotify('已复制接入代码');
                  }}
                >
                  <Copy />
                  <span>复制</span>
                </button>
              </div>
            </div>
            <div className="panel-body" style={{ paddingTop: 4 }}>
              <pre className="code-block">{snippet}</pre>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}
