import { useEffect, useState } from 'react';
import { RefreshCw, ShieldAlert, Wifi } from 'lucide-react';
import type { NumberProfile, SwitchCapability, SwitchProfileResult } from '../lib/types';

const SWITCH_STAGES: Array<{ atSec: number; pct: number; label: string }> = [
  { atSec: 0, pct: 16, label: '唤醒设备并打开卡槽' },
  { atSec: 3, pct: 40, label: '进入菜单定位目标卡' },
  { atSec: 8, pct: 68, label: '启用配置并刷新卡槽' },
  { atSec: 14, pct: 90, label: '等待激活与网络注册' },
];

export function SwitchProgress({ label }: { label?: string }) {
  const [elapsed, setElapsed] = useState(0);
  useEffect(() => {
    const start = Date.now();
    const timer = window.setInterval(() => {
      setElapsed(Math.floor((Date.now() - start) / 1000));
    }, 500);
    return () => clearInterval(timer);
  }, []);

  let stage = SWITCH_STAGES[0];
  for (const s of SWITCH_STAGES) {
    if (elapsed >= s.atSec) stage = s;
  }
  const pct = Math.min(95, stage.pct + Math.min(6, Math.max(0, elapsed - stage.atSec)));

  return (
    <div className="switch-progress" role="status" aria-live="polite">
      <div className="switch-progress__head">
        <span className="switch-progress__title">
          <RefreshCw size={13} className="spin" style={{ flexShrink: 0 }} />
          <span className="switch-progress__text">
            {label ? `切换至 ${label} · ` : ''}
            {stage.label}
          </span>
        </span>
        <span className="switch-progress__elapsed mono muted">{elapsed}s</span>
      </div>
      <div className="switch-progress__track">
        <div className="switch-progress__bar" style={{ width: `${pct}%` }} />
      </div>
    </div>
  );
}

export function formatProfileTitle(p: NumberProfile): string {
  const num = p.phoneNumber || '号码未知';
  return `${p.label} · ${num}`;
}

export function isProfileServiceReady(p: NumberProfile | null | undefined): boolean {
  return Boolean(p && p.active && (p.cellularState === 'in_service' || p.imsRegistered === true));
}

export function formatSwitchResultFeedback(
  res: SwitchProfileResult,
  label: string
): { tone: 'ok' | 'warn' | 'danger'; text: string } {
  if (!res.activated) {
    return {
      tone: 'danger',
      text: `切卡未确认生效：目标「${label}」未在预期卡槽激活（ICCID 未匹配），请核对设备 SIM 状态，切勿继续拨号或发信。`,
    };
  }
  if (res.serviceReady) {
    return {
      tone: 'ok',
      text: `已切换到「${label}」，订阅激活且蜂窝/IMS 注册就绪。`,
    };
  }
  if (res.registrationState === 'iwlan_only') {
    return {
      tone: 'warn',
      text: `已激活「${label}」，但当前仅 IWLAN 已连接、IMS 尚未注册，暂不建议拨号或发信。`,
    };
  }
  return {
    tone: 'warn',
    text: `已激活「${label}」，但蜂窝与 IMS 均未注册，请等待网络注册后再操作。`,
  };
}

export function cellularBadge(p: NumberProfile): { text: string; tone: 'ok' | 'warn' | 'danger' | 'neutral' } {
  if (!p.active) return { text: '未激活', tone: 'neutral' };
  switch (p.cellularState) {
    case 'in_service':
      return {
        text: `蜂窝可用${p.cellularNetworkType && p.cellularNetworkType !== 'UNKNOWN' ? ` (${p.cellularNetworkType})` : ''}`,
        tone: 'ok',
      };
    case 'power_off':
      return { text: '蜂窝关闭', tone: 'warn' };
    case 'out_of_service':
      return { text: '蜂窝无服务', tone: 'danger' };
    case 'emergency_only':
      return { text: '仅紧急呼叫', tone: 'warn' };
    default:
      return { text: '蜂窝未知', tone: 'neutral' };
  }
}

export function imsBadge(p: NumberProfile): { text: string; tone: 'ok' | 'warn' | 'danger' | 'neutral' } {
  if (!p.active) return { text: 'IMS 未激活', tone: 'neutral' };
  if (p.wifiCallingRegistered === true) {
    return { text: 'Wi-Fi Calling', tone: 'ok' };
  }
  if (p.imsRegistered === true) {
    const tech = p.imsRegistrationTech && p.imsRegistrationTech !== 'none' && p.imsRegistrationTech !== 'unknown'
      ? p.imsRegistrationTech.toUpperCase()
      : 'IMS';
    return { text: `IMS (${tech})`, tone: 'ok' };
  }
  if (p.iwlanRegistered === true) {
    return { text: '仅 IWLAN', tone: 'warn' };
  }
  if (p.imsRegistered === false) {
    return { text: 'IMS 未注册', tone: 'warn' };
  }
  return { text: 'IMS 未知', tone: 'neutral' };
}

export function SignalBars({ level }: { level: number | null | undefined }) {
  const filled = typeof level === 'number' && level >= 0 ? Math.min(4, level) : 0;
  return (
    <span className="signal-bars" aria-label={`信号 ${filled}/4 格`}>
      {[1, 2, 3, 4].map(n => (
        <span
          key={n}
          className={`signal-bars__bar ${n <= filled ? 'signal-bars__bar--on' : ''}`}
          style={{ height: `${3 + n * 2}px` }}
        />
      ))}
    </span>
  );
}

export function ProfileStatusBadges({ profile }: { profile: NumberProfile }) {
  const cell = cellularBadge(profile);
  const ims = imsBadge(profile);
  const toneClass = (t: 'ok' | 'warn' | 'danger' | 'neutral') => (t === 'neutral' ? '' : `pill--${t}`);
  return (
    <span className="row" style={{ gap: 6 }}>
      <span className={`pill ${profile.active ? 'pill--ok' : 'pill--warn'}`}>
        {profile.active ? `已激活${profile.slot != null ? ` · 槽${profile.slot + 1}` : ''}` : '未激活'}
      </span>
      {profile.active && (
        <span className={`pill ${toneClass(cell.tone)}`}>
          <SignalBars level={profile.signalLevel} />
          {cell.text}
          {typeof profile.signalDbm === 'number' ? ` ${profile.signalDbm}dBm` : ''}
        </span>
      )}
      {profile.active && <span className={`pill ${toneClass(ims.tone)}`}>{ims.text}</span>}
      {profile.active && profile.wifiCallingEnabled && !profile.wifiCallingRegistered && (
        <span className="pill">
          <Wifi size={11} /> VoWiFi 待注册
        </span>
      )}
      {profile.active && !profile.phoneAccountReady && (
        <span className="pill pill--danger">PhoneAccount 未映射</span>
      )}
    </span>
  );
}

interface ProfilePickerProps {
  id: string;
  label?: string;
  profiles: NumberProfile[];
  selectedId: string;
  onChange: (profileId: string) => void;
  online: boolean;
  switchCapability?: SwitchCapability;
  onSwitchConfirm: (profileId: string) => Promise<SwitchProfileResult>;
  onSwitchingChange?: (switching: boolean) => void;
  actionLabel: string;
  placeholderOption?: string;
  compact?: boolean;
}

export function ProfilePicker({
  id,
  label,
  profiles,
  selectedId,
  onChange,
  online,
  switchCapability,
  onSwitchConfirm,
  onSwitchingChange,
  actionLabel,
  placeholderOption,
  compact = false,
}: ProfilePickerProps) {
  const [confirmingSwitch, setConfirmingSwitch] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [switchFeedback, setSwitchFeedback] = useState<{ tone: 'ok' | 'warn' | 'danger' | 'neutral'; text: string } | null>(null);

  const selected = profiles.find(p => p.id === selectedId) ?? null;

  const setSwitchingState = (val: boolean) => {
    setSwitching(val);
    onSwitchingChange?.(val);
  };

  const handleSwitch = async () => {
    if (!selected || switching) return;
    if (!confirmingSwitch) {
      setConfirmingSwitch(true);
      return;
    }
    setConfirmingSwitch(false);
    setSwitchingState(true);
    setSwitchFeedback({ tone: 'neutral', text: '正在切换并等待目标 ICCID 激活与业务注册…' });
    try {
      const res = await onSwitchConfirm(selected.id);
      setSwitchFeedback(formatSwitchResultFeedback(res, selected.label));
    } catch (err) {
      setSwitchFeedback({ tone: 'danger', text: err instanceof Error ? err.message : String(err) });
    } finally {
      setSwitchingState(false);
    }
  };

  const feedbackColor =
    switchFeedback?.tone === 'danger'
      ? 'var(--danger)'
      : switchFeedback?.tone === 'warn'
        ? 'var(--warn)'
        : switchFeedback?.tone === 'ok'
          ? 'var(--ok)'
          : 'var(--text-muted)';

  return (
    <div className="field" id={id}>
      {label && <label>{label}</label>}
      {profiles.length === 0 ? (
        <span className="muted">当前设备无可用号码</span>
      ) : (
        <div className="chip-strip" role="radiogroup" aria-label={label || '选择本机号码'}>
          {profiles.map(p => {
            const isSelected = p.id === selectedId;
            return (
              <button
                key={p.id}
                type="button"
                role="radio"
                aria-checked={isSelected}
                disabled={switching}
                className={`sim-chip ${isSelected ? 'sim-chip--selected' : ''} ${!p.active ? 'sim-chip--inactive' : ''}`}
                onClick={() => {
                  setConfirmingSwitch(false);
                  setSwitchFeedback(null);
                  onChange(p.id);
                }}
              >
                <span className={`dot ${p.active ? (isProfileServiceReady(p) ? 'dot--ok' : 'dot--warn') : ''}`} />
                <span className="sim-chip__label">{p.label}</span>
                {p.phoneNumber && <span className="sim-chip__num mono">{p.phoneNumber}</span>}
                {!p.active && <span className="sim-chip__num">未激活</span>}
              </button>
            );
          })}
        </div>
      )}

      {!selected && profiles.length > 0 && placeholderOption && (
        <p className="muted" style={{ color: 'var(--warn)', fontSize: 12 }}>
          {placeholderOption}
        </p>
      )}

      {selected && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
          {!compact && <ProfileStatusBadges profile={selected} />}

          {selected.active && !isProfileServiceReady(selected) && (
            <p className="muted" style={{ color: 'var(--warn)', fontSize: 12 }}>
              当前卡蜂窝与 IMS 均未注册
              {selected.iwlanRegistered ? '（仅 IWLAN 已连）' : ''}，{actionLabel}可能无响应。
            </p>
          )}

          {!selected.active && (
            <div className="warn-callout">
              <div className="row" style={{ gap: 6 }}>
                <ShieldAlert size={14} style={{ color: 'var(--warn)' }} />
                <strong>该卡未激活，请先切换后再{actionLabel}</strong>
              </div>
              {switchCapability && !switchCapability.available && (
                <p className="muted" style={{ color: 'var(--warn)', fontSize: 12 }}>
                  远程切卡受限：{switchCapability.reason}
                </p>
              )}
              {!selected.iccid && (
                <p className="muted" style={{ color: 'var(--danger)', fontSize: 12 }}>
                  缺少目标 ICCID，无法切卡。
                </p>
              )}
              <div className="row">
                <button
                  type="button"
                  className={`btn btn--sm ${confirmingSwitch ? 'btn--pending' : 'btn--ghost'}`}
                  disabled={!online || switching || !selected.iccid || switchCapability?.available === false}
                  onClick={() => void handleSwitch()}
                >
                  <RefreshCw size={13} className={switching ? 'spin' : undefined} />
                  {switching
                    ? '正在切换并等待注册…'
                    : confirmingSwitch
                      ? `确认切换到 ${selected.label}`
                      : `切换到 ${selected.label}`}
                </button>
                {confirmingSwitch && (
                  <button type="button" className="btn btn--sm btn--ghost" onClick={() => setConfirmingSwitch(false)}>
                    取消
                  </button>
                )}
              </div>
            </div>
          )}

          {switching && <SwitchProgress label={selected.label} />}

          {switchFeedback && !switching && (
            <p className="muted" role="status" style={{ color: feedbackColor, fontSize: 12 }}>
              {switchFeedback.text}
            </p>
          )}
        </div>
      )}
    </div>
  );
}
