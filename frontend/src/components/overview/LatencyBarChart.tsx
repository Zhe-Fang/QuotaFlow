import { useMemo, useState } from 'react';
import { UsageRecord, formatChannelName } from '../../api/client';

interface LatencyBarChartProps {
  usage: UsageRecord[];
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

export function LatencyBarChart({ usage, onInspectTrace }: LatencyBarChartProps) {
  const [hoveredIdx, setHoveredIdx] = useState<number | null>(null);
  const recent20 = useMemo(() => [...usage.slice(0, 20)].reverse(), [usage]);

  const latencyStats = useMemo(() => {
    const vals = recent20.map((u) => Number(u.latencyMs) || 0).sort((a, b) => a - b);
    const p50 = percentile(vals, 0.5);
    const p95 = percentile(vals, 0.95);
    const max = vals.length ? vals[vals.length - 1] : 0;
    return { p50, p95, max, yMax: niceMaxTick(max) };
  }, [recent20]);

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
            const showTick =
              labelIndex === 1 || labelIndex === 5 || labelIndex === 10 || labelIndex === 15 || labelIndex === recent20.length;
            return (
              <g
                key={rec.requestId + idx}
                role="button"
                tabIndex={0}
                aria-label={`${rec.requestId} ${rec.latencyMs}ms`}
                style={{ cursor: 'pointer', outline: 'none' }}
                onMouseEnter={() => setHoveredIdx(idx)}
                onMouseLeave={() => setHoveredIdx(null)}
                onFocus={() => setHoveredIdx(idx)}
                onBlur={() => setHoveredIdx(null)}
                onClick={() => onInspectTrace(rec)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault();
                    onInspectTrace(rec);
                  }
                }}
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
  );
}
