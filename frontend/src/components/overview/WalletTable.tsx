import { useState } from 'react';
import { WalletSnapshot, formatShortUsd, formatUsd } from '../../api/client';

interface WalletTableProps {
  wallets: WalletSnapshot[];
  tenantNames: Map<number, string>;
  onTopUp: (tenantId: number, microUsd: number) => Promise<void> | void;
  onSyncWallet: (tenantId: number) => Promise<void> | void;
  onReconcileWallet: (tenantId: number) => Promise<void> | void;
}

export function WalletTable({
  wallets,
  tenantNames,
  onTopUp,
  onSyncWallet,
  onReconcileWallet,
}: WalletTableProps) {
  const [busyKey, setBusyKey] = useState<string | null>(null);

  async function runAction(key: string, fn: () => Promise<void> | void) {
    if (busyKey) return;
    setBusyKey(key);
    try {
      await fn();
    } finally {
      setBusyKey(null);
    }
  }

  return (
    <section className="panel">
      <div className="panel-header">
        <h2 className="panel-title">租户钱包</h2>
      </div>
      <div className="table-scroll">
        <table className="data-table">
          <thead>
            <tr>
              <th>租户</th>
              <th>实时余额</th>
              <th>累计充值</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {wallets.length === 0 ? (
              <tr>
                <td colSpan={5} className="empty-cell">
                  暂无租户钱包数据
                </td>
              </tr>
            ) : (
              wallets.map((w) => {
                const name = tenantNames.get(Number(w.tenantId)) || `Tenant #${w.tenantId}`;
                const rowBusy = busyKey?.startsWith(`${w.tenantId}:`) ?? false;
                return (
                  <tr key={w.tenantId}>
                    <td>
                      <strong>{name}</strong>
                      <span className="tenant-id-tag mono">(#{w.tenantId})</span>
                    </td>
                    <td className="mono">{formatUsd(w.redisBalanceMicroUsd)}</td>
                    <td className="mono">{formatShortUsd(w.totalTopupMicroUsd)}</td>
                    <td>
                      <span className="status-cell">
                        <span className={`dot ${w.aligned ? 'ok' : 'warn'}`} />
                        <span>{w.aligned ? '已同步' : '待同步'}</span>
                      </span>
                    </td>
                    <td>
                      <div className="actions-row">
                        <button
                          type="button"
                          className="text-action"
                          disabled={rowBusy}
                          title="为该租户增加 $5.00 可用额度"
                          onClick={() => runAction(`${w.tenantId}:topup`, () => onTopUp(w.tenantId, 5_000_000))}
                        >
                          +$5 充值
                        </button>
                        <button
                          type="button"
                          className="text-action"
                          disabled={rowBusy}
                          title="将当前实时余额保存至持久账面"
                          onClick={() => runAction(`${w.tenantId}:sync`, () => onSyncWallet(w.tenantId))}
                        >
                          保存账面
                        </button>
                        <button
                          type="button"
                          className="text-action"
                          disabled={rowBusy}
                          title="按充值总额减历史消费流水自动核对并校准余额"
                          onClick={() => runAction(`${w.tenantId}:reconcile`, () => onReconcileWallet(w.tenantId))}
                        >
                          一键对账
                        </button>
                      </div>
                    </td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>
    </section>
  );
}
