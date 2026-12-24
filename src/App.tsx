import { useEffect, useState } from 'react';
import { BrowserRouter, NavLink, Route, Routes, useNavigate } from 'react-router-dom';
import { History, MessageSquare, Phone, Settings, X } from 'lucide-react';
import { ClientProvider, useClient } from './lib/client';
import { useContacts } from './lib/contacts';
import { CellularAudioProvider, useCellularAudio } from './lib/audio';
import { applyTheme, getInitialTheme, resolveTheme, type ResolvedTheme, type ThemeMode } from './lib/theme';
import { syncNativeTheme } from './lib/native';
import { Dialer } from './pages/Dialer';
import { SmsPage } from './pages/SmsPage';
import { CallsPage } from './pages/CallsPage';
import { StatusPage } from './pages/StatusPage';

function LoginGate() {
  const { login, authError, adminConfigured } = useClient();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [submitting, setSubmitting] = useState(false);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!username.trim() || !password || submitting) return;
    setSubmitting(true);
    try {
      await login(username, password);
      setPassword('');
    } catch {
      // authError is updated in ClientProvider
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="login-wrap">
      <form className="login-card" onSubmit={e => void handleSubmit(e)}>
        <div className="login-brand">
          <div className="login-brand__icon">
            <Phone size={22} />
          </div>
          <h1 className="login-brand__title">PhoneLink</h1>
          <p className="muted">登录远程电话与短信控制台</p>
        </div>
        {!adminConfigured && (
          <p className="muted" style={{ color: 'var(--warn)', textAlign: 'center' }} role="alert">
            管理员密码尚未配置，请在服务端 config.yaml 填写 admin.password 并重启服务。
          </p>
        )}
        <div className="field">
          <label htmlFor="login-username">用户名</label>
          <input
            id="login-username"
            className="input"
            type="text"
            autoComplete="username"
            placeholder="请输入用户名"
            value={username}
            onChange={e => setUsername(e.target.value)}
          />
        </div>
        <div className="field">
          <label htmlFor="login-password">密码</label>
          <input
            id="login-password"
            className="input"
            type="password"
            autoComplete="current-password"
            placeholder="请输入密码"
            value={password}
            onChange={e => setPassword(e.target.value)}
          />
        </div>
        {authError && (
          <p className="muted" style={{ color: 'var(--danger)' }} role="alert">
            {authError}
          </p>
        )}
        <button className="btn btn--full" type="submit" disabled={!adminConfigured || !username.trim() || !password || submitting}>
          {submitting ? '登录中…' : '登录'}
        </button>
      </form>
    </div>
  );
}

function Shell() {
  const navigate = useNavigate();
  const { authState, activeHost, activeHostId, setActiveHostId, alerts, dismissAlert } = useClient();
  const { getContactName } = useContacts();
  const audio = useCellularAudio();
  const [theme, setTheme] = useState<ThemeMode>(getInitialTheme);
  const [resolvedTheme, setResolvedTheme] = useState<ResolvedTheme>(() => resolveTheme(getInitialTheme()));

  useEffect(() => {
    const sync = () => {
      const resolved = applyTheme(theme);
      setResolvedTheme(resolved);
      syncNativeTheme(resolved);
    };
    sync();
    if (theme !== 'system' || typeof window === 'undefined' || !window.matchMedia) return;
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    if (typeof mq.addEventListener === 'function') {
      mq.addEventListener('change', sync);
      return () => mq.removeEventListener('change', sync);
    }
    mq.addListener?.(sync);
    return () => mq.removeListener?.(sync);
  }, [theme]);

  if (authState === 'checking') {
    return (
      <div className="login-wrap">
        <p className="muted">正在连接…</p>
      </div>
    );
  }

  if (authState !== 'authenticated') return <LoginGate />;

  return (
    <div className="app-shell">
      {audio.phase !== 'idle' && (
        <div className="active-call-bar" role="status" onClick={() => navigate('/')}>
          <span>
            {audio.phase === 'connecting' ? '正在建立通话音频…' : '通话中'}
            {activeHost?.call.number
              ? ` · ${getContactName(activeHost.call.number) || activeHost.call.number}`
              : ''}
          </span>
          <button
            className="btn btn--danger btn--sm"
            onClick={e => {
              e.stopPropagation();
              audio.stop();
            }}
          >
            结束音频
          </button>
        </div>
      )}

      {alerts.length > 0 && (
        <div className="alert-stack" aria-live="polite">
          {alerts.slice(0, 2).map(a => (
            <div
              key={a.id}
              className={`alert-banner alert-banner--${a.kind}`}
              role="button"
              tabIndex={0}
              onClick={() => {
                if (a.hostId && a.hostId !== activeHostId) setActiveHostId(a.hostId);
                if (a.kind === 'sms') {
                  navigate(a.smsId ? `/sms?smsId=${a.smsId}` : '/sms');
                } else if (a.kind === 'incoming_call') {
                  navigate('/');
                } else {
                  navigate('/status');
                }
                dismissAlert(a.id);
              }}
              onKeyDown={e => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  (e.currentTarget as HTMLDivElement).click();
                }
              }}
            >
              <div style={{ minWidth: 0, flex: 1 }}>
                <div className="alert-banner__title">{a.title}</div>
                <div className="muted sms-preview-clamp">{a.body}</div>
              </div>
              <button
                className="icon-btn"
                aria-label="关闭提醒"
                onClick={e => {
                  e.stopPropagation();
                  dismissAlert(a.id);
                }}
              >
                <X size={15} />
              </button>
            </div>
          ))}
        </div>
      )}

      <main className="main-content">
        <Routes>
          <Route path="/" element={<Dialer />} />
          <Route path="/sms" element={<SmsPage />} />
          <Route path="/calls" element={<CallsPage />} />
          <Route path="/status" element={<StatusPage theme={theme} resolvedTheme={resolvedTheme} onChangeTheme={setTheme} />} />
        </Routes>
      </main>

      <nav className="bottom-nav" aria-label="主导航">
        <div className="bottom-nav__inner">
          <NavLink to="/" end className={({ isActive }) => `nav-link ${isActive ? 'nav-link--active' : ''}`}>
            <Phone size={20} />
            <span>电话</span>
          </NavLink>
          <NavLink to="/sms" className={({ isActive }) => `nav-link ${isActive ? 'nav-link--active' : ''}`}>
            <MessageSquare size={20} />
            <span>短信</span>
          </NavLink>
          <NavLink to="/calls" className={({ isActive }) => `nav-link ${isActive ? 'nav-link--active' : ''}`}>
            <History size={20} />
            <span>通话</span>
          </NavLink>
          <NavLink to="/status" className={({ isActive }) => `nav-link ${isActive ? 'nav-link--active' : ''}`}>
            <Settings size={20} />
            <span>设置</span>
          </NavLink>
        </div>
      </nav>
    </div>
  );
}

export function App() {
  return (
    <BrowserRouter>
      <ClientProvider>
        <CellularAudioProvider>
          <Shell />
        </CellularAudioProvider>
      </ClientProvider>
    </BrowserRouter>
  );
}
