import { useEffect, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import {
  ArrowLeft,
  Battery,
  BatteryCharging,
  ChevronRight,
  Copy,
  Download,
  Edit2,
  Eye,
  EyeOff,
  KeyRound,
  Lock,
  LogOut,
  Monitor,
  Moon,
  Plus,
  RefreshCw,
  Shield,
  Sun,
  Trash2,
} from 'lucide-react';
import { useClient } from '../lib/client';
import { useCellularAudio } from '../lib/audio';
import type { ResolvedTheme, ThemeMode } from '../lib/theme';
import { openNativeSettings, setNativeKeepAlive, triggerNativeLogout, useNativeBridge } from '../lib/native';
import { copyText } from '../lib/format';
import {
  clearStoredE2eeKeys,
  derivePublicKeyFromPrivate,
  generateClientKeyPair,
  isCryptoAvailable,
  isValidPublicKey,
  loadStoredE2eeKeys,
  publicKeyFingerprint,
  saveStoredE2eeKeys,
} from '../lib/e2ee';
import type { NumberProfile, SwitchProfileResult } from '../lib/types';
import { formatSwitchResultFeedback, ProfileStatusBadges, SwitchProgress } from '../components/ProfilePicker';

interface ProfileFormState {
  id: string;
  label: string;
  phoneNumber: string;
  iccid: string;
  slot: string;
  switchTarget: string;
  editingExisting: boolean;
}

const EMPTY_FORM: ProfileFormState = {
  id: '',
  label: '',
  phoneNumber: '',
  iccid: '',
  slot: '',
  switchTarget: '',
  editingExisting: false,
};

function compareVersions(a: string, b: string): number {
  const pa = a.replace(/^v/i, '').split('.').map(n => Number.parseInt(n, 10) || 0);
  const pb = b.replace(/^v/i, '').split('.').map(n => Number.parseInt(n, 10) || 0);
  const len = Math.max(pa.length, pb.length);
  for (let i = 0; i < len; i++) {
    const diff = (pa[i] || 0) - (pb[i] || 0);
    if (diff !== 0) return diff;
  }
  return 0;
}

export function StatusPage({
  theme,
  resolvedTheme,
  onChangeTheme,
}: {
  theme: ThemeMode;
  resolvedTheme: ResolvedTheme;
  onChangeTheme: (mode: ThemeMode) => void;
}) {
  const { hosts, activeHost, activeHostId, setActiveHostId, activeMedia, wsStatus, username, logout, apiFetch, bumpE2eeVersion } = useClient();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const audio = useCellularAudio();
  const native = useNativeBridge();

  const editProfileParam = searchParams.get('editProfile') || '';
  const newProfileParam = searchParams.get('newProfile') === '1';
  const [form, setForm] = useState<ProfileFormState | null>(null);
  const [saving, setSaving] = useState(false);
  const [switchingId, setSwitchingId] = useState('');
  const [confirmSwitchId, setConfirmSwitchId] = useState('');
  const [showHiddenProfiles, setShowHiddenProfiles] = useState(false);
  const [feedback, setFeedback] = useState<{ tone: 'ok' | 'warn' | 'danger' | 'neutral'; text: string; profileId?: string } | null>(null);
  const [apkInfo, setApkInfo] = useState<{
    available: boolean;
    version: string;
    filename: string;
    size: number;
    updatedAt: number | null;
  } | null>(null);
  const [checkingUpdate, setCheckingUpdate] = useState(false);
  const [updateMessage, setUpdateMessage] = useState('');
  const [pendingUpdate, setPendingUpdate] = useState<{
    version: string;
    filename: string;
    size: number;
    updatedAt: number | null;
  } | null>(null);

  // E2EE key management state (private key NEVER leaves this device)
  const [e2eeKeys, setE2eeKeys] = useState(() => loadStoredE2eeKeys());
  const [e2eeFingerprint, setE2eeFingerprint] = useState('');
  const [hostE2eeFingerprint, setHostE2eeFingerprint] = useState('');
  const [e2eeMsg, setE2eeMsg] = useState('');
  const [e2eeImportOpen, setE2eeImportOpen] = useState(false);
  const [e2eeImportDraft, setE2eeImportDraft] = useState('');
  const [e2eeConfirmGen, setE2eeConfirmGen] = useState(false);
  const [e2eeConfirmClear, setE2eeConfirmClear] = useState(false);

  useEffect(() => {
    let alive = true;
    const pub = e2eeKeys.publicKey;
    if (!pub) {
      if (e2eeKeys.privateKey && isCryptoAvailable()) {
        void derivePublicKeyFromPrivate(e2eeKeys.privateKey)
          .then(derived => {
            if (!alive) return;
            saveStoredE2eeKeys({ privateKey: e2eeKeys.privateKey, publicKey: derived });
            setE2eeKeys({ privateKey: e2eeKeys.privateKey, publicKey: derived });
            bumpE2eeVersion();
          })
          .catch(() => {
            if (alive) setE2eeFingerprint('');
          });
      } else {
        setE2eeFingerprint('');
      }
      return () => {
        alive = false;
      };
    }
    void publicKeyFingerprint(pub).then(fp => {
      if (alive) setE2eeFingerprint(fp);
    });
    return () => {
      alive = false;
    };
  }, [e2eeKeys.publicKey, e2eeKeys.privateKey, bumpE2eeVersion]);

  useEffect(() => {
    let alive = true;
    const hostPub = activeHost?.e2eePublicKey || '';
    if (!isValidPublicKey(hostPub)) {
      setHostE2eeFingerprint('');
      return;
    }
    void publicKeyFingerprint(hostPub).then(fp => {
      if (alive) setHostE2eeFingerprint(fp);
    });
    return () => {
      alive = false;
    };
  }, [activeHost?.e2eePublicKey]);

  const handleGenerateE2ee = async () => {
    if (e2eeKeys.privateKey && !e2eeConfirmGen) {
      setE2eeConfirmGen(true);
      setE2eeMsg('已有私钥，再次点击将生成新密钥（旧密文将无法解密）');
      return;
    }
    setE2eeConfirmGen(false);
    try {
      const pair = await generateClientKeyPair();
      saveStoredE2eeKeys(pair);
      setE2eeKeys(pair);
      bumpE2eeVersion();
      setE2eeMsg('已生成新密钥对。请点击「复制公钥」粘贴到备用机托管 App，并妥善备份私钥。');
    } catch (err) {
      setE2eeMsg(err instanceof Error ? err.message : '生成密钥失败');
    }
  };

  const handleImportE2ee = async () => {
    const raw = e2eeImportDraft.trim();
    if (!raw) return;
    try {
      const derivedPub = await derivePublicKeyFromPrivate(raw);
      saveStoredE2eeKeys({ privateKey: raw, publicKey: derivedPub });
      setE2eeKeys({ privateKey: raw, publicKey: derivedPub });
      bumpE2eeVersion();
      setE2eeImportDraft('');
      setE2eeImportOpen(false);
      setE2eeMsg('已导入私钥并同步至客户端通知服务');
    } catch {
      setE2eeMsg('私钥格式无效，请粘贴完整的 P-256 PKCS#8 私钥');
    }
  };

  const handleClearE2ee = () => {
    if (!e2eeConfirmClear) {
      setE2eeConfirmClear(true);
      setE2eeMsg('再次点击确认清除本机私钥（清除后需重新导入才能查看加密短信）');
      return;
    }
    setE2eeConfirmClear(false);
    clearStoredE2eeKeys();
    setE2eeKeys({ privateKey: '', publicKey: '' });
    bumpE2eeVersion();
    setE2eeMsg('已清除本机端到端加密密钥');
  };

  useEffect(() => {
    let active = true;
    void apiFetch<{ available: boolean; version: string; filename: string; size: number; updatedAt: number | null }>(
      '/api/client/apk/info'
    )
      .then(data => {
        if (active) setApkInfo(data);
      })
      .catch(() => {});
    return () => {
      active = false;
    };
  }, [apiFetch]);

  const isIos = native.isNative && native.platform === 'ios';

  const hasNewerVersion = Boolean(
    native.isNative &&
      !isIos &&
      apkInfo?.available &&
      apkInfo.version &&
      (!native.versionName || compareVersions(apkInfo.version, native.versionName) > 0)
  );

  const handleCheckUpdate = async () => {
    if (checkingUpdate) return;
    setCheckingUpdate(true);
    setUpdateMessage('');
    try {
      const data = await apiFetch<{
        available: boolean;
        version: string;
        filename: string;
        size: number;
        updatedAt: number | null;
      }>('/api/client/apk/info');
      setApkInfo(data);
      if (!data.available) {
        setUpdateMessage('服务端暂未构建客户端安装包');
        return;
      }
      if (!native.versionName || !data.version || compareVersions(data.version, native.versionName) > 0) {
        setPendingUpdate({
          version: data.version,
          filename: data.filename || 'phonelink-client.apk',
          size: data.size,
          updatedAt: data.updatedAt,
        });
      } else {
        setUpdateMessage(`当前已是最新版本 v${native.versionName}`);
      }
    } catch (err) {
      setUpdateMessage(err instanceof Error ? err.message : '检查更新失败');
    } finally {
      setCheckingUpdate(false);
    }
  };

  const triggerApkDownload = (filename: string) => {
    const a = document.createElement('a');
    a.href = '/api/client/apk';
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
  };

  const profiles = activeHost?.profiles ?? [];
  const capture = audio.capture ?? activeMedia.diagnostics?.capture ?? null;

  // Sync full-screen profile editor with URL history so Android system Back returns to /status
  useEffect(() => {
    if (newProfileParam) {
      setForm(cur => (cur && !cur.editingExisting ? cur : { ...EMPTY_FORM }));
      return;
    }
    if (editProfileParam) {
      const target = profiles.find(p => p.id === editProfileParam);
      if (target) {
        setForm(cur =>
          cur && cur.editingExisting && cur.id === target.id
            ? cur
            : {
                id: target.id,
                label: target.label,
                phoneNumber: target.boundNumber || target.phoneNumber,
                iccid: target.iccid,
                slot: target.slot != null ? String(target.slot) : '',
                switchTarget: target.switchTarget,
                editingExisting: true,
              }
        );
      }
      return;
    }
    setForm(null);
  }, [newProfileParam, editProfileParam, profiles]);

  const closeEditor = () => {
    if (window.history.length > 1) {
      navigate(-1);
    } else {
      const next = new URLSearchParams(searchParams);
      next.delete('editProfile');
      next.delete('newProfile');
      setSearchParams(next, { replace: true });
    }
  };

  const openEdit = (p: NumberProfile) => {
    setFeedback(null);
    const next = new URLSearchParams(searchParams);
    next.set('editProfile', p.id);
    next.delete('newProfile');
    setSearchParams(next);
  };

  const openNew = () => {
    setFeedback(null);
    const next = new URLSearchParams(searchParams);
    next.set('newProfile', '1');
    next.delete('editProfile');
    setSearchParams(next);
  };

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!form || !activeHostId || saving) return;
    const cleanId = form.id.trim();
    if (!cleanId) {
      setFeedback({ tone: 'warn', text: '请填写稳定的配置 ID（例如 voxi / dito2）' });
      return;
    }
    setSaving(true);
    setFeedback(null);
    try {
      await apiFetch(`/api/hosts/${encodeURIComponent(activeHostId)}/profiles/${encodeURIComponent(cleanId)}`, {
        method: 'PUT',
        body: JSON.stringify({
          label: form.label.trim(),
          phoneNumber: form.phoneNumber.trim(),
          iccid: form.iccid.trim(),
          slot: form.slot === '' ? null : Number(form.slot),
          switchTarget: form.switchTarget.trim(),
        }),
      });
      closeEditor();
      setFeedback({ tone: 'ok', text: `已保存号码绑定 ${cleanId}` });
    } catch (err) {
      setFeedback({ tone: 'danger', text: err instanceof Error ? err.message : String(err) });
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async (profileId: string) => {
    if (!activeHostId) return;
    setFeedback(null);
    try {
      await apiFetch(`/api/hosts/${encodeURIComponent(activeHostId)}/profiles/${encodeURIComponent(profileId)}`, {
        method: 'DELETE',
      });
      setFeedback({ tone: 'ok', text: `已移除人工绑定 ${profileId}` });
    } catch (err) {
      setFeedback({ tone: 'danger', text: err instanceof Error ? err.message : String(err) });
    }
  };

  const handleSetHidden = async (profile: NumberProfile, hidden: boolean) => {
    if (!activeHostId) return;
    setFeedback(null);
    try {
      await apiFetch(`/api/hosts/${encodeURIComponent(activeHostId)}/profiles/${encodeURIComponent(profile.id)}/hidden`, {
        method: 'POST',
        body: JSON.stringify({ hidden }),
      });
      setFeedback({
        tone: 'ok',
        text: hidden
          ? `已隐藏历史卡「${profile.label}」，可在下方「已隐藏的历史卡」随时恢复`
          : `已恢复显示「${profile.label}」`,
      });
    } catch (err) {
      setFeedback({ tone: 'danger', text: err instanceof Error ? err.message : String(err) });
    }
  };

  const handleSwitch = async (profile: NumberProfile) => {
    if (!activeHostId || switchingId) return;
    if (confirmSwitchId !== profile.id) {
      setConfirmSwitchId(profile.id);
      return;
    }
    setConfirmSwitchId('');
    setSwitchingId(profile.id);
    setFeedback({ tone: 'neutral', text: `正在切换到 ${profile.label} 并等待激活与注册…`, profileId: profile.id });
    try {
      const res = await apiFetch<SwitchProfileResult>(
        `/api/hosts/${encodeURIComponent(activeHostId)}/profiles/${encodeURIComponent(profile.id)}/switch`,
        {
          method: 'POST',
          body: JSON.stringify({ confirm: true }),
          timeoutMs: 90000,
        }
      );
      setFeedback({ ...formatSwitchResultFeedback(res, profile.label), profileId: profile.id });
    } catch (err) {
      setFeedback({ tone: 'danger', text: err instanceof Error ? err.message : String(err), profileId: profile.id });
    } finally {
      setSwitchingId('');
    }
  };

  const handleUnifiedLogout = async () => {
    await logout();
    if (native.isNative) {
      triggerNativeLogout();
    }
  };

  // --- Full-screen Profile Editor Subpage ---
  if (form) {
    return (
      <div className="subpage">
        <header className="page-header">
          <div className="page-header__left">
            <button type="button" className="icon-btn" aria-label="返回设置" onClick={closeEditor}>
              <ArrowLeft size={20} />
            </button>
            <h1 className="page-header__title">
              {form.editingExisting ? `编辑绑定 · ${form.id}` : '新增号码绑定'}
            </h1>
          </div>
        </header>
        <form className="subpage__body" onSubmit={e => void handleSave(e)}>
          <div className="field">
            <label htmlFor="pf-id">稳定配置 ID</label>
            <input
              id="pf-id"
              className="input mono"
              disabled={form.editingExisting}
              placeholder="如 voxi / dito1 / ct"
              value={form.id}
              onChange={e => setForm({ ...form, id: e.target.value })}
            />
          </div>
          <div className="field">
            <label htmlFor="pf-label">展示别名</label>
            <input
              id="pf-label"
              className="input"
              placeholder="如 VOXI / 中国电信"
              value={form.label}
              onChange={e => setForm({ ...form, label: e.target.value })}
            />
          </div>
          <div className="field">
            <label htmlFor="pf-number">本机号码</label>
            <input
              id="pf-number"
              className="input mono"
              placeholder="+15550000001"
              value={form.phoneNumber}
              onChange={e => setForm({ ...form, phoneNumber: e.target.value })}
            />
          </div>
          <div className="field">
            <label htmlFor="pf-iccid">ICCID（18–22位，可选）</label>
            <input
              id="pf-iccid"
              className="input mono"
              placeholder="89000000000000000001"
              value={form.iccid}
              onChange={e => setForm({ ...form, iccid: e.target.value })}
            />
          </div>
          <div className="field">
            <label>卡槽提示</label>
            <div className="chip-strip">
              {[
                { val: '', label: '自动' },
                { val: '0', label: '卡槽 1' },
                { val: '1', label: '卡槽 2' },
              ].map(opt => (
                <button
                  key={opt.val || 'auto'}
                  type="button"
                  className={`sim-chip ${form.slot === opt.val ? 'sim-chip--selected' : ''}`}
                  onClick={() => setForm({ ...form, slot: opt.val })}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>
          <div className="field">
            <label htmlFor="pf-switch">STK 切换菜单名（可选）</label>
            <input
              id="pf-switch"
              className="input"
              placeholder="如 VOXI / DITO1"
              value={form.switchTarget}
              onChange={e => setForm({ ...form, switchTarget: e.target.value })}
            />
          </div>
          <button type="submit" className="btn btn--full" disabled={saving}>
            {saving ? '保存中…' : '保存绑定'}
          </button>
        </form>
      </div>
    );
  }

  const displayOrigin = native.origin || window.location.origin;
  const displayUser = username || native.username || '已登录';

  return (
    <>
      <header className="page-header">
        <div className="page-header__left">
          <h1 className="page-header__title">设置</h1>
        </div>
        <div className="page-header__actions">
          <span className={`pill ${wsStatus === 'online' ? 'pill--ok' : 'pill--warn'}`}>
            <span className={`dot ${wsStatus === 'online' ? 'dot--ok' : 'dot--warn'}`} />
            {wsStatus === 'online' ? '已连接' : wsStatus === 'connecting' ? '连接中' : '已断开'}
          </span>
        </div>
      </header>

      {/* 1. 应用与通知 */}
      <div className="group-header">
        <span>应用与通知</span>
      </div>
      <div className="settings-group">
        {native.isNative && (
          <>
            <div className="settings-row">
              <div className="settings-row__main">
                <span className="settings-row__label">后台保活与系统通知</span>
                <span className="settings-row__sub">
                  {native.enabled ? native.statusText || '后台常驻已开启' : '已关闭（无常驻通知与推送）'}
                </span>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={native.enabled}
                aria-label="开关后台保活与通知"
                className={`switch ${native.enabled ? 'switch--on' : ''}`}
                onClick={() => setNativeKeepAlive(!native.enabled)}
              >
                <span className="switch__thumb" />
              </button>
            </div>
            <div
              className="settings-row settings-row--clickable"
              role="button"
              tabIndex={0}
              onClick={openNativeSettings}
              onKeyDown={e => {
                if (e.key === 'Enter' || e.key === ' ') openNativeSettings();
              }}
            >
              <div className="settings-row__main">
                <span className="settings-row__label">后台保活与锁屏来电引导</span>
                <span className="settings-row__sub">
                  {isIos
                    ? '通知权限、通知类型与 5 秒延迟锁屏来电测试'
                    : '按机型适配省电策略、自启动、全屏权限与 5 秒延迟锁屏来电测试'}
                </span>
              </div>
              <div className="row" style={{ gap: 4, color: 'var(--text-muted)' }}>
                <Shield size={16} />
                <ChevronRight size={16} />
              </div>
            </div>
          </>
        )}

        <div className="settings-row" style={{ flexWrap: 'wrap', gap: 10 }}>
          <div className="settings-row__main">
            <span className="settings-row__label">外观主题</span>
            <span className="settings-row__sub">
              {theme === 'system'
                ? `跟随系统（当前${resolvedTheme === 'dark' ? '深色' : '浅色'}）`
                : theme === 'dark'
                  ? '深色模式'
                  : '浅色模式'}
            </span>
          </div>
          <div className="chip-strip" role="radiogroup" aria-label="外观主题" style={{ flexShrink: 0 }}>
            {(
              [
                { value: 'system', label: '跟随系统', icon: <Monitor size={13} /> },
                { value: 'light', label: '浅色', icon: <Sun size={13} /> },
                { value: 'dark', label: '深色', icon: <Moon size={13} /> },
              ] as const
            ).map(opt => (
              <button
                key={opt.value}
                type="button"
                role="radio"
                aria-checked={theme === opt.value}
                className={`sim-chip ${theme === opt.value ? 'sim-chip--selected' : ''}`}
                style={{ padding: '5px 10px', fontSize: 12.5 }}
                onClick={() => onChangeTheme(opt.value)}
              >
                {opt.icon}
                {opt.label}
              </button>
            ))}
          </div>
        </div>

        {native.isNative ? (
          <>
            {isIos ? (
              <a className="settings-row settings-row--clickable" href="https://github.com/sjnhnp/phonelink/releases">
                <div className="settings-row__main">
                  <span className="settings-row__label">查看新版本</span>
                  <span className="settings-row__sub">当前版本 v{native.versionName}，更新需下载 IPA 后重新签名安装</span>
                </div>
                <Download size={16} style={{ color: 'var(--text-muted)' }} />
              </a>
            ) : (
              <div
                className="settings-row settings-row--clickable"
                role="button"
                tabIndex={0}
                onClick={() => void handleCheckUpdate()}
                onKeyDown={e => {
                  if (e.key === 'Enter' || e.key === ' ') void handleCheckUpdate();
                }}
              >
                <div className="settings-row__main">
                  <span className="settings-row__label">检查更新</span>
                  <span className="settings-row__sub">
                    {checkingUpdate
                      ? '正在检查新版本…'
                      : updateMessage ||
                        (native.versionName ? `当前版本 v${native.versionName}` : '点击检查服务端最新版本')}
                  </span>
                </div>
                <div className="row" style={{ gap: 6 }}>
                  {hasNewerVersion && <span className="pill pill--ok">新版本 v{apkInfo?.version}</span>}
                  <RefreshCw size={16} className={checkingUpdate ? 'spin' : undefined} style={{ color: 'var(--text-muted)' }} />
                </div>
              </div>
            )}
            <div
              className="settings-row settings-row--clickable"
              role="button"
              tabIndex={0}
              onClick={() => window.location.reload()}
              onKeyDown={e => {
                if (e.key === 'Enter' || e.key === ' ') window.location.reload();
              }}
            >
              <div className="settings-row__main">
                <span className="settings-row__label">刷新页面</span>
                <span className="settings-row__sub">重新加载最新网页控制台界面</span>
              </div>
              <RefreshCw size={16} style={{ color: 'var(--text-muted)' }} />
            </div>
          </>
        ) : (
          apkInfo?.available && (
            <a
              className="settings-row settings-row--clickable"
              href="/api/client/apk"
              download={apkInfo.filename || 'phonelink-client.apk'}
            >
              <div className="settings-row__main">
                <span className="settings-row__label">下载 Android 保活客户端</span>
                <span className="settings-row__sub">
                  {apkInfo.version ? `v${apkInfo.version} · ` : ''}
                  {(apkInfo.size / 1024 / 1024).toFixed(2)} MB
                </span>
              </div>
              <Download size={17} style={{ color: 'var(--accent)' }} />
            </a>
          )
        )}
      </div>

      {/* 2. 托管设备 */}
      <div className="group-header">
        <span>托管设备</span>
      </div>
      <div className="settings-group">
        {hosts.length === 0 ? (
          <div className="settings-row">
            <span className="muted">尚无已配置的托管线路</span>
          </div>
        ) : (
          hosts.map(host => {
            const isSelectedHost = hosts.length > 1 && host.id === activeHostId;
            return (
              <div
                key={host.id}
                className={`settings-row ${hosts.length > 1 ? 'settings-row--clickable' : ''}`}
                style={
                  isSelectedHost
                    ? {
                        background: 'var(--accent-soft, rgba(56, 189, 248, 0.08))',
                        boxShadow: 'inset 3px 0 0 var(--accent)',
                      }
                    : undefined
                }
                onClick={() => {
                  if (hosts.length > 1) setActiveHostId(host.id);
                }}
              >
                <div className="settings-row__main">
                  <div className="row" style={{ gap: 6 }}>
                    <span className="settings-row__label">{host.name}</span>
                    <span className="muted mono" style={{ fontSize: 12 }}>
                      {host.id}
                    </span>
                    {isSelectedHost && (
                      <span className="pill" style={{ color: 'var(--accent)', fontSize: 11, padding: '1px 6px' }}>
                        当前查看
                      </span>
                    )}
                  </div>
                <span className="settings-row__sub">
                  信令 {host.call.precise ? '就绪' : '等待'} · 托管 WebRTC {host.webrtc?.phase ?? 'disconnected'} ·{' '}
                  {host.switchCapability
                    ? host.switchCapability.available
                      ? '切卡就绪'
                      : host.switchCapability.locked
                        ? '已锁屏'
                        : '切卡不可用'
                    : '切卡未知'}
                </span>
              </div>
              <div className="row" style={{ gap: 6 }}>
                {host.connected && host.battery && typeof host.battery.level === 'number' && (
                  <span
                    className={`pill ${
                      host.battery.level <= 20 && !host.battery.charging
                        ? 'pill--danger'
                        : host.battery.charging || host.battery.full
                          ? 'pill--ok'
                          : ''
                    }`}
                    title={
                      host.battery.temperatureC != null ? `电池温度 ${host.battery.temperatureC.toFixed(1)}°C` : undefined
                    }
                  >
                    {host.battery.charging || host.battery.plugged ? <BatteryCharging size={13} /> : <Battery size={13} />}
                    {host.battery.level}%
                    {host.battery.full ? ' 已充满' : host.battery.charging ? ' 充电中' : ''}
                  </span>
                )}
                <span className={`pill ${host.connected ? 'pill--ok' : 'pill--danger'}`}>
                  <span className={`dot ${host.connected ? 'dot--ok' : 'dot--danger'}`} />
                  {host.connected ? '在线' : '离线'}
                </span>
              </div>
            </div>
            );
          })
        )}
      </div>

      {/* 3. SIM 与本机号码 */}
      {activeHost && (
        <>
          <div className="group-header">
            <span>SIM 与本机号码 · {activeHost.name}</span>
            <button type="button" className="btn btn--ghost btn--sm" onClick={openNew}>
              <Plus size={13} /> 新增
            </button>
          </div>

          {activeHost.switchCapability && !activeHost.switchCapability.available && (
            <p className="muted" style={{ padding: '4px 16px 8px', color: 'var(--warn)', fontSize: 12.5 }}>
              远程切卡受限：{activeHost.switchCapability.reason}
            </p>
          )}

          {feedback && !feedback.profileId && !switchingId && (
            <p
              className="muted"
              role="status"
              style={{
                padding: '6px 16px',
                color:
                  feedback.tone === 'danger'
                    ? 'var(--danger)'
                    : feedback.tone === 'warn'
                      ? 'var(--warn)'
                      : feedback.tone === 'ok'
                        ? 'var(--ok)'
                        : 'var(--accent)',
              }}
            >
              {feedback.text}
            </p>
          )}

          <div className="settings-group">
            {profiles.filter(p => !p.hidden).length === 0 ? (
              <div className="settings-row">
                <span className="muted">{profiles.some(p => p.hidden) ? '当前无可见号码（历史卡已隐藏）' : '暂无号码配置'}</span>
              </div>
            ) : (
              profiles.filter(p => !p.hidden).map(p => (
                <div key={p.id} className="feed-row" style={{ background: 'transparent' }}>
                  <div className="feed-row__top">
                    <div className="row" style={{ gap: 6, minWidth: 0, flex: 1 }}>
                      <strong style={{ fontSize: 15, whiteSpace: 'nowrap', flexShrink: 0 }}>{p.label}</strong>
                      <span
                        className="mono muted"
                        style={{ whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis', minWidth: 0 }}
                      >
                        {p.phoneNumber || '号码未知'}
                      </span>
                    </div>
                    <div className="row" style={{ gap: 4, flexShrink: 0 }}>
                      {!p.active && p.iccid && (
                        <button
                          type="button"
                          className={`btn btn--sm ${confirmSwitchId === p.id ? 'btn--pending' : 'btn--ghost'}`}
                          style={{ whiteSpace: 'nowrap', flexShrink: 0 }}
                          disabled={!activeHost.connected || Boolean(switchingId) || activeHost.switchCapability?.available === false}
                          onClick={() => void handleSwitch(p)}
                        >
                          <RefreshCw size={12} className={switchingId === p.id ? 'spin' : undefined} />
                          {switchingId === p.id ? '切换中…' : confirmSwitchId === p.id ? '确认切换' : '切换'}
                        </button>
                      )}
                      <button type="button" className="icon-btn icon-btn--sm" title="编辑" onClick={() => openEdit(p)}>
                        <Edit2 size={15} />
                      </button>
                      {!p.active && (
                        <button
                          type="button"
                          className="icon-btn icon-btn--sm"
                          title="隐藏历史卡"
                          onClick={() => void handleSetHidden(p, true)}
                        >
                          <EyeOff size={15} />
                        </button>
                      )}
                      {p.source === 'manual' && (
                        <button type="button" className="icon-btn icon-btn--sm" title="删除" onClick={() => void handleDelete(p.id)}>
                          <Trash2 size={15} />
                        </button>
                      )}
                    </div>
                  </div>
                  <ProfileStatusBadges profile={p} />
                  <div className="muted mono" style={{ fontSize: 11.5 }}>
                    ICCID {p.iccid || '未知'}
                    {p.subscriptionId != null ? ` · subId=${p.subscriptionId}` : ''}
                  </div>
                  {switchingId === p.id && <SwitchProgress />}
                  {feedback && feedback.profileId === p.id && !switchingId && (
                    <p
                      className="muted"
                      role="status"
                      style={{
                        margin: 0,
                        fontSize: 12.5,
                        color:
                          feedback.tone === 'danger'
                            ? 'var(--danger)'
                            : feedback.tone === 'warn'
                              ? 'var(--warn)'
                              : feedback.tone === 'ok'
                                ? 'var(--ok)'
                                : 'var(--accent)',
                      }}
                    >
                      {feedback.text}
                    </p>
                  )}
                </div>
              ))
            )}
            {profiles.some(p => p.hidden) && (
              <>
                <div
                  className="settings-row settings-row--clickable"
                  onClick={() => setShowHiddenProfiles(v => !v)}
                >
                  <div className="settings-row__main">
                    <span className="settings-row__sub">
                      已隐藏 {profiles.filter(p => p.hidden).length} 张历史卡
                    </span>
                  </div>
                  <span className="muted" style={{ fontSize: 12.5 }}>
                    {showHiddenProfiles ? '收起' : '显示'}
                  </span>
                </div>
                {showHiddenProfiles &&
                  profiles
                    .filter(p => p.hidden)
                    .map(p => (
                      <div key={p.id} className="feed-row" style={{ background: 'transparent', opacity: 0.65 }}>
                        <div className="feed-row__top">
                          <div className="row" style={{ gap: 6, minWidth: 0, flex: 1 }}>
                            <strong style={{ fontSize: 14, whiteSpace: 'nowrap', flexShrink: 0 }}>{p.label}</strong>
                            <span className="mono muted" style={{ fontSize: 12 }}>
                              {p.phoneNumber || '号码未知'}
                            </span>
                          </div>
                          <button
                            type="button"
                            className="btn btn--ghost btn--sm"
                            style={{ whiteSpace: 'nowrap', flexShrink: 0 }}
                            onClick={() => void handleSetHidden(p, false)}
                          >
                            <Eye size={13} /> 恢复
                          </button>
                        </div>
                        <div className="muted mono" style={{ fontSize: 11.5 }}>
                          ICCID {p.iccid || '未知'}
                          {p.subscriptionId != null ? ` · subId=${p.subscriptionId}` : ''}
                        </div>
                      </div>
                    ))}
              </>
            )}
          </div>
        </>
      )}

      {/* 4. 音频诊断（从拨号页移入此处，不打扰日常拨号） */}
      {(activeMedia.active || activeMedia.diagnostics) && (
        <>
          <div className="group-header">
            <span>通话音频诊断</span>
          </div>
          <div className="settings-group">
            <details className="diagnostics-panel" style={{ borderTop: 'none' }}>
              <summary>{activeMedia.active ? '实时音频链路诊断（展开查看）' : '上次通话音频诊断（展开查看）'}</summary>
              {activeMedia.diagnostics && (
                <div className="diagnostics-box">
                  <div>
                    服务端收包：{activeMedia.diagnostics.rtp.packets} 包 · 解码 {activeMedia.diagnostics.decoded.dbfs.toFixed(0)} dBFS
                    <meter min={-120} max={0} value={activeMedia.diagnostics.decoded.dbfs} />
                  </div>
                  <div>
                    上行门控：{activeMedia.diagnostics.gateOpen ? '已放行' : `等待 ${activeMedia.diagnostics.foreground}`} · 转发{' '}
                    {activeMedia.diagnostics.forwarded.frames} 帧
                  </div>
                  {activeMedia.diagnostics.device && (
                    <div>
                      手机注入：收到 {activeMedia.diagnostics.device.receivedFrames} · 写入 {activeMedia.diagnostics.device.writtenFrames} ·{' '}
                      {activeMedia.diagnostics.device.gate}
                      {activeMedia.diagnostics.device.output !== undefined &&
                        ` · output=${activeMedia.diagnostics.device.output}`}
                      {activeMedia.diagnostics.device.outputFlags !== undefined &&
                        ` · flags=0x${(activeMedia.diagnostics.device.outputFlags >>> 0).toString(16)}`}
                      {activeMedia.diagnostics.device.gate === 'missing-incall-music' &&
                        '（未找到 INCALL_MUSIC 注入通道，已停用上行并保留下行）'}
                    </div>
                  )}
                  {capture && (
                    <div className="mono">
                      Mic: {capture.trackState} enabled={String(capture.trackEnabled)} sent={capture.packets}pkts
                    </div>
                  )}
                </div>
              )}
            </details>
          </div>
        </>
      )}

      {/* 4.5 端到端加密 (E2EE) */}
      <div className="group-header">
        <span>端到端加密 (E2EE)</span>
      </div>
      <div className="settings-group">
        <div className="settings-row">
          <div className="settings-row__main">
            <span className="settings-row__label row" style={{ gap: 6 }}>
              <Lock size={15} />
              本机解密私钥
            </span>
            <span className="settings-row__sub">
              {e2eeKeys.privateKey
                ? `指纹 ${e2eeFingerprint || '计算中…'}（仅存本机，不上传服务器）`
                : '未配置：点击下方生成密钥对，或导入已有私钥'}
            </span>
          </div>
          <span className={`pill ${e2eeKeys.privateKey ? 'pill--ok' : ''}`}>
            {e2eeKeys.privateKey ? '已就绪' : '未配置'}
          </span>
        </div>

        {activeHost && (
          <div className="settings-row">
            <div className="settings-row__main">
              <span className="settings-row__label">当前线路加密状态 · {activeHost.name}</span>
              <span className="settings-row__sub">
                接收：{activeHost.e2eeClientEnabled ? '已加密上报' : '明文模式（未填公钥）'}
                {' · '}
                发送：{hostE2eeFingerprint ? `已加密（${hostE2eeFingerprint}）` : '等待托管端上报公钥'}
              </span>
            </div>
            <span className={`pill ${activeHost.e2eeClientEnabled ? 'pill--ok' : ''}`}>
              {activeHost.e2eeClientEnabled ? '接收已加密' : '未开启'}
            </span>
          </div>
        )}

        <div className="settings-row" style={{ flexWrap: 'wrap', gap: 8 }}>
          <button
            type="button"
            className={`btn btn--sm ${e2eeConfirmGen ? 'btn--pending' : ''}`}
            onClick={() => void handleGenerateE2ee()}
          >
            <KeyRound size={13} />
            {e2eeConfirmGen ? '确认覆盖生成' : e2eeKeys.privateKey ? '重新生成' : '生成密钥对'}
          </button>
          {e2eeKeys.publicKey && (
            <button
              type="button"
              className="btn btn--ghost btn--sm"
              onClick={() =>
                void copyText(e2eeKeys.publicKey).then(ok =>
                  setE2eeMsg(ok ? '已复制公钥，请粘贴到备用机托管 App 的「端到端加密公钥」' : '复制失败')
                )
              }
            >
              <Copy size={13} /> 复制公钥
            </button>
          )}
          <button
            type="button"
            className="btn btn--ghost btn--sm"
            onClick={() => {
              setE2eeImportOpen(v => !v);
              setE2eeConfirmGen(false);
              setE2eeConfirmClear(false);
            }}
          >
            导入私钥
          </button>
          {e2eeKeys.privateKey && (
            <>
              <button
                type="button"
                className="btn btn--ghost btn--sm"
                onClick={() =>
                  void copyText(e2eeKeys.privateKey).then(ok =>
                    setE2eeMsg(ok ? '已复制私钥，请离线妥善保存（切勿发到服务器）' : '复制失败')
                  )
                }
              >
                复制私钥
              </button>
              <button
                type="button"
                className={`btn btn--ghost btn--sm ${e2eeConfirmClear ? 'btn--pending' : ''}`}
                style={{ color: 'var(--danger)' }}
                onClick={handleClearE2ee}
              >
                {e2eeConfirmClear ? '确认清除' : '清除'}
              </button>
            </>
          )}
        </div>

        {e2eeImportOpen && (
          <div className="settings-row" style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}>
            <textarea
              className="textarea mono"
              rows={3}
              placeholder="粘贴从其他设备导出的 PKCS#8 私钥"
              value={e2eeImportDraft}
              onChange={e => setE2eeImportDraft(e.target.value)}
            />
            <div className="row" style={{ justifyContent: 'flex-end', gap: 8 }}>
              <button type="button" className="btn btn--ghost btn--sm" onClick={() => setE2eeImportOpen(false)}>
                取消
              </button>
              <button
                type="button"
                className="btn btn--sm"
                disabled={!e2eeImportDraft.trim()}
                onClick={() => void handleImportE2ee()}
              >
                确认导入
              </button>
            </div>
          </div>
        )}

        {e2eeMsg && (
          <div className="settings-row">
            <span className="settings-row__sub" role="status">
              {e2eeMsg}
            </span>
          </div>
        )}
      </div>

      {/* 5. 账号（唯一登出入口，展示当前域名与账号） */}
      <div className="group-header">
        <span>当前账号</span>
      </div>
      <div className="settings-group" style={{ marginBottom: 20 }}>
        <div className="settings-row">
          <div className="settings-row__main">
            <span className="settings-row__label">{displayUser}</span>
            <span className="settings-row__sub mono">{displayOrigin}</span>
          </div>
        </div>
        <div
          className="settings-row settings-row--clickable"
          role="button"
          tabIndex={0}
          onClick={() => void handleUnifiedLogout()}
          onKeyDown={e => {
            if (e.key === 'Enter' || e.key === ' ') void handleUnifiedLogout();
          }}
        >
          <span className="settings-row__label" style={{ color: 'var(--danger)' }}>
            退出登录
          </span>
          <LogOut size={17} style={{ color: 'var(--danger)' }} />
        </div>
      </div>

      {pendingUpdate && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label="发现新版本"
          onClick={() => setPendingUpdate(null)}
        >
          <div className="modal-sheet" style={{ maxWidth: 420 }} onClick={e => e.stopPropagation()}>
            <div className="modal-sheet__head">
              <strong style={{ fontSize: 16 }}>发现新版本 v{pendingUpdate.version}</strong>
            </div>
            <div className="modal-sheet__body">
              <p className="muted">
                当前版本：{native.versionName ? `v${native.versionName}` : '未知'} → 最新版本：v{pendingUpdate.version}
                <br />
                安装包：<span className="mono">{pendingUpdate.filename}</span>（
                {(pendingUpdate.size / 1024 / 1024).toFixed(2)} MB）
              </p>
              <div className="row" style={{ justifyContent: 'flex-end', marginTop: 4 }}>
                <button type="button" className="btn btn--ghost btn--sm" onClick={() => setPendingUpdate(null)}>
                  暂不更新
                </button>
                <button
                  type="button"
                  className="btn btn--sm"
                  onClick={() => {
                    const target = pendingUpdate.filename;
                    setPendingUpdate(null);
                    triggerApkDownload(target);
                  }}
                >
                  <Download size={14} /> 确认下载
                </button>
              </div>
            </div>
          </div>
        </div>
      )}
    </>
  );
}
