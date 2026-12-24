import { useState } from 'react';
import { Copy } from 'lucide-react';
import { copyToClipboard } from '../../api/client';

interface SdkSnippetPanelProps {
  origin: string;
  apiKey: string;
  model: string;
  maxTokens: number;
  streamMode: boolean;
  onNotify: (msg: string, isError?: boolean) => void;
}

export function SdkSnippetPanel({
  origin,
  apiKey,
  model,
  maxTokens,
  streamMode,
  onNotify,
}: SdkSnippetPanelProps) {
  const [snippetTab, setSnippetTab] = useState<'python' | 'curl'>('python');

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

  async function handleCopy() {
    const ok = await copyToClipboard(snippet);
    onNotify(ok ? '已复制接入代码' : '复制失败，请手动选中复制', !ok);
  }

  return (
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
          <button type="button" className="btn btn-sm" onClick={handleCopy}>
            <Copy />
            <span>复制</span>
          </button>
        </div>
      </div>
      <div className="panel-body" style={{ paddingTop: 4 }}>
        <pre className="code-block">{snippet}</pre>
      </div>
    </div>
  );
}
