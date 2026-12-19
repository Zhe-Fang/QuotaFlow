import {
  Bell,
  KeyRound,
  Layers,
  LayoutGrid,
  Lock,
  Moon,
  ReceiptText,
  Sun,
  TerminalSquare,
  Unlock,
} from 'lucide-react';

export type ViewId = 'overview' | 'playground' | 'keys' | 'channels' | 'ledger' | 'alerts';

interface SidebarProps {
  activeView: ViewId;
  onSelect: (view: ViewId) => void;
  theme: 'light' | 'dark';
  onToggleTheme: () => void;
  unlocked: boolean;
  onOpenAdmin: () => void;
}

export function Sidebar({
  activeView,
  onSelect,
  theme,
  onToggleTheme,
  unlocked,
  onOpenAdmin,
}: SidebarProps) {
  const items: Array<{ id: ViewId; label: string; icon: typeof LayoutGrid }> = [
    { id: 'overview', label: '总览', icon: LayoutGrid },
    { id: 'playground', label: '演练场', icon: TerminalSquare },
    { id: 'keys', label: '租户与密钥', icon: KeyRound },
    { id: 'channels', label: '模型与渠道', icon: Layers },
    { id: 'ledger', label: '调用账本', icon: ReceiptText },
    { id: 'alerts', label: '告警记录', icon: Bell },
  ];

  return (
    <aside className="sidebar">
      <div className="brand">
        <span className="brand-mark" aria-hidden="true">
          <svg width="24" height="24" viewBox="0 0 24 24" fill="none">
            <path
              d="M12 3a9 9 0 1 0 6.36 15.36l2.14 2.14-1.77 1.77-2.2-2.2A8.96 8.96 0 0 0 12 21a9 9 0 0 0 0-18Zm0 3.75a5.25 5.25 0 1 1 0 10.5 5.25 5.25 0 0 1 0-10.5Z"
              fill="currentColor"
            />
          </svg>
        </span>
        <span className="brand-name">QuotaFlow</span>
      </div>

      <nav className="nav-list" aria-label="Main navigation">
        {items.map((item) => {
          const Icon = item.icon;
          const isActive = activeView === item.id;
          return (
            <button
              key={item.id}
              type="button"
              className={`nav-item${isActive ? ' active' : ''}`}
              onClick={() => onSelect(item.id)}
            >
              <Icon />
              <span>{item.label}</span>
            </button>
          );
        })}
      </nav>

      <div className="sidebar-footer">
        <span className="status-indicator">
          <span className={`dot ${unlocked ? 'ok' : 'warn'}`} />
          <span>{unlocked ? '运行正常' : '未解锁'}</span>
        </span>
        <div className="footer-actions">
          <button
            type="button"
            className="icon-btn"
            onClick={onToggleTheme}
            title={theme === 'light' ? '切换深色模式' : '切换浅色模式'}
            aria-label="切换主题"
          >
            {theme === 'light' ? <Sun /> : <Moon />}
          </button>
          <button
            type="button"
            className="icon-btn"
            onClick={onOpenAdmin}
            title={unlocked ? '管理权限已解锁' : '解锁管理权限'}
            aria-label="管理权限"
          >
            {unlocked ? <Unlock /> : <Lock />}
          </button>
        </div>
      </div>
    </aside>
  );
}
