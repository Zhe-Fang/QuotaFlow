export interface ReceiptState {
  status: string;
  channel: string;
  tokens: string;
  cost: string;
  balance: string;
}

interface ReceiptPanelProps {
  receipt: ReceiptState;
  output: string;
}

export function ReceiptPanel({ receipt, output }: ReceiptPanelProps) {
  return (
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
  );
}
