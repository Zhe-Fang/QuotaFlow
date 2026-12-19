import { useEffect, useRef, useState } from 'react';

interface AdminModalProps {
  open: boolean;
  initialToken: string;
  errorMessage: string;
  onSubmit: (token: string) => void;
  onClose: () => void;
}

export function AdminModal({ open, initialToken, errorMessage, onSubmit, onClose }: AdminModalProps) {
  const [token, setToken] = useState(initialToken);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (open) {
      setToken(initialToken);
      setTimeout(() => inputRef.current?.focus(), 30);
    }
  }, [open, initialToken]);

  if (!open) return null;

  return (
    <div className="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="admin-modal-title">
      <div className="modal">
        <div>
          <h2 className="modal-title" id="admin-modal-title">
            管理权限验证
          </h2>
          <p className="modal-desc" style={{ marginTop: 6 }}>
            请输入管理口令以访问租户钱包、密钥、上游渠道与调用账本。
          </p>
        </div>

        <div className="field">
          <label htmlFor="admin-token-input">管理口令</label>
          <input
            ref={inputRef}
            id="admin-token-input"
            className="input mono"
            type="password"
            value={token}
            placeholder="qf_admin_local_2026"
            onChange={(e) => setToken(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') onSubmit(token.trim());
            }}
          />
          {errorMessage && <span className="error-text">{errorMessage}</span>}
        </div>

        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 10 }}>
          <button
            type="button"
            className="text-action"
            onClick={() => setToken('qf_admin_local_2026')}
            style={{ color: 'var(--text-muted)' }}
          >
            填入本地默认口令
          </button>
          <div style={{ display: 'flex', gap: 8 }}>
            <button type="button" className="btn btn-sm" onClick={onClose}>
              取消
            </button>
            <button type="button" className="btn btn-primary btn-sm" onClick={() => onSubmit(token.trim())}>
              验证进入
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
