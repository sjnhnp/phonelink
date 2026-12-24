import { useEffect, useMemo, useRef, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { Delete, Mic, MicOff, Phone, PhoneCall, PhoneOff, RefreshCw, Volume2, VolumeX } from 'lucide-react';
import { useClient } from '../lib/client';
import { useContacts } from '../lib/contacts';
import { useCellularAudio } from '../lib/audio';
import { callLabel, type HostCommand, type HostState, type NumberProfile, type SwitchProfileResult } from '../lib/types';
import { isProfileServiceReady, ProfilePicker } from '../components/ProfilePicker';

const DIAL_KEYS: Array<{ k: string; sub: string }> = [
  { k: '1', sub: '' },
  { k: '2', sub: 'ABC' },
  { k: '3', sub: 'DEF' },
  { k: '4', sub: 'GHI' },
  { k: '5', sub: 'JKL' },
  { k: '6', sub: 'MNO' },
  { k: '7', sub: 'PQRS' },
  { k: '8', sub: 'TUV' },
  { k: '9', sub: 'WXYZ' },
  { k: '+', sub: '' },
  { k: '0', sub: '' },
  { k: 'del', sub: '' },
];

export function Dialer() {
  const { wsStatus, hosts, activeHost, activeHostId, setActiveHostId, apiFetch, requestHost } = useClient();
  const { getContactName } = useContacts();
  const [searchParams, setSearchParams] = useSearchParams();
  const audio = useCellularAudio();
  const [number, setNumber] = useState('');
  const [selectedProfileId, setSelectedProfileId] = useState('');
  const [switchingProfile, setSwitchingProfile] = useState(false);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState('');
  const [confirmOp, setConfirmOp] = useState<string | null>(null);
  const confirmTimer = useRef<number | null>(null);
  const autoAnsweredRef = useRef(false);
  const prevHostIdRef = useRef(activeHostId);
  const pendingSelectRef = useRef<{ hostId: string; profileId: string } | null>(null);

  const online = wsStatus === 'online' && Boolean(activeHost?.connected);
  const call = activeHost?.call ?? { state: 'unknown', number: '', at: null };
  const inCall = call.state === 'ringing' || call.state === 'offhook' || audio.phase !== 'idle';
  const profiles = useMemo(() => (activeHost?.profiles ?? []).filter(p => !p.hidden), [activeHost?.profiles]);
  const selectedProfile = useMemo(
    () => profiles.find(p => p.id === selectedProfileId) ?? null,
    [profiles, selectedProfileId]
  );

  // Unified one-tap active SIM strip across all lines when multiple hosts exist
  const unifiedActiveCards = useMemo(() => {
    if (hosts.length <= 1) return [] as Array<{ host: HostState; profile: NumberProfile }>;
    const list: Array<{ host: HostState; profile: NumberProfile }> = [];
    for (const h of hosts) {
      for (const p of h.profiles ?? []) {
        if (p.active && !p.hidden) list.push({ host: h, profile: p });
      }
    }
    return list;
  }, [hosts]);
  const useUnifiedStrip = hosts.length > 1 && unifiedActiveCards.length > 0;

  useEffect(() => {
    const hostChanged = prevHostIdRef.current !== activeHostId;
    prevHostIdRef.current = activeHostId;
    if (!profiles.length) {
      setSelectedProfileId('');
      return;
    }
    const pending = pendingSelectRef.current;
    if (pending && pending.hostId === activeHostId && profiles.some(p => p.id === pending.profileId)) {
      pendingSelectRef.current = null;
      if (selectedProfileId !== pending.profileId) setSelectedProfileId(pending.profileId);
      if (hostChanged) setFeedback('');
      return;
    }
    if (hostChanged || !selectedProfileId || !profiles.some(p => p.id === selectedProfileId)) {
      const firstActive = profiles.find(p => p.active) ?? profiles[0];
      setSelectedProfileId(firstActive.id);
      if (hostChanged) setFeedback('');
    }
  }, [profiles, selectedProfileId, activeHostId]);

  const numberValid = /^\+?[0-9]{3,20}$/.test(number.trim());
  const canDialProfile = profiles.length === 0 || (Boolean(selectedProfile?.active) && Boolean(selectedProfile?.phoneAccountReady));

  const activeCallProfile = useMemo(() => {
    if (!call.subscriptionId) return null;
    return profiles.find(p => p.subscriptionId === call.subscriptionId) ?? null;
  }, [call.subscriptionId, profiles]);

  useEffect(() => {
    setConfirmOp(null);
    if (confirmTimer.current) clearTimeout(confirmTimer.current);
  }, [number, selectedProfileId, online]);

  useEffect(() => () => {
    if (confirmTimer.current) clearTimeout(confirmTimer.current);
  }, []);

  useEffect(() => {
    const preset = searchParams.get('number');
    if (preset) {
      setNumber(preset);
      const next = new URLSearchParams(searchParams);
      next.delete('number');
      setSearchParams(next, { replace: true });
    }
  }, [searchParams, setSearchParams]);

  useEffect(() => {
    if (autoAnsweredRef.current || !online || busy || call.state !== 'ringing') return;
    const params = new URLSearchParams(window.location.search);
    if (params.get('autoAnswer') !== '1') return;
    const targetHost = params.get('host')?.trim();
    if (targetHost && targetHost !== activeHostId) return;
    autoAnsweredRef.current = true;
    params.delete('autoAnswer');
    const nextSearch = params.toString();
    const nextUrl = `${window.location.pathname}${nextSearch ? `?${nextSearch}` : ''}${window.location.hash}`;
    window.history.replaceState(null, '', nextUrl);
    void execute({ op: 'answer', args: {} });
  }, [online, busy, call.state, activeHostId]);

  const handleSwitchProfile = async (profileId: string): Promise<SwitchProfileResult> => {
    if (!activeHostId) throw new Error('未选择设备线路');
    return apiFetch<SwitchProfileResult>(
      `/api/hosts/${encodeURIComponent(activeHostId)}/profiles/${encodeURIComponent(profileId)}/switch`,
      {
        method: 'POST',
        body: JSON.stringify({ confirm: true }),
        timeoutMs: 90000,
      }
    );
  };

  const execute = async (command: HostCommand, requireConfirm = false) => {
    if (!activeHostId || !online || (busy && command.op !== 'hangup')) return;
    if (requireConfirm && confirmOp !== command.op) {
      setConfirmOp(command.op);
      if (confirmTimer.current) clearTimeout(confirmTimer.current);
      confirmTimer.current = window.setTimeout(() => setConfirmOp(null), 4000);
      return;
    }
    setConfirmOp(null);
    setBusy(true);
    setFeedback('');
    try {
      if (command.op === 'hangup') audio.stop();
      if (command.op === 'dial' || command.op === 'answer') {
        setFeedback('正在建立语音通道…');
        await audio.start(activeHostId);
      }
      const res = await requestHost(activeHostId, command);
      if (!res.ok) {
        if (command.op === 'dial' || command.op === 'answer') audio.stop();
        setFeedback(res.error || '操作失败');
        return;
      }
      setFeedback(res.data?.accepted === false ? '设备未执行，请查看通话状态' : '');
    } catch (error) {
      setFeedback(error instanceof Error ? error.message : String(error));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <header className="page-header">
        <div className="page-header__left">
          <h1 className="page-header__title">电话</h1>
        </div>
        <div className="page-header__actions">
          {useUnifiedStrip ? (
            activeHost && (
              <span className={`pill ${online ? 'pill--ok' : 'pill--warn'}`}>
                <span className={`dot ${online ? 'dot--ok' : 'dot--warn'}`} />
                {activeHost.name}
              </span>
            )
          ) : hosts.length > 1 ? (
            <div className="chip-strip">
              {hosts.map(h => (
                <button
                  key={h.id}
                  type="button"
                  className={`sim-chip ${h.id === activeHostId ? 'sim-chip--selected' : ''}`}
                  onClick={() => setActiveHostId(h.id)}
                >
                  <span className={`dot ${h.connected ? 'dot--ok' : 'dot--warn'}`} />
                  {h.name}
                </button>
              ))}
            </div>
          ) : (
            activeHost && (
              <span className={`pill ${online ? 'pill--ok' : 'pill--warn'}`}>
                <span className={`dot ${online ? 'dot--ok' : 'dot--warn'}`} />
                {activeHost.name}
              </span>
            )
          )}
        </div>
      </header>

      {inCall && (
        <section className="call-stage">
          <span className="pill pill--ok">{callLabel(call)}</span>
          {(() => {
            const contactName = getContactName(call.number);
            return (
              <>
                <div className={`call-stage__number${contactName ? '' : ' mono'}`}>
                  {contactName || call.number || '通话中'}
                </div>
                {contactName && call.number && (
                  <p className="muted mono" style={{ marginTop: -4 }}>
                    {call.number}
                  </p>
                )}
              </>
            );
          })()}
          {activeCallProfile && (
            <p className="muted">
              {activeCallProfile.label} · {activeCallProfile.phoneNumber || ''}
            </p>
          )}
          <p className="muted">
            {audio.phase === 'connecting'
              ? '正在连接双向语音…'
              : audio.phase === 'active'
                ? call.foreground === 'active'
                  ? '双向语音已接通'
                  : call.phase === 'alerting'
                    ? '对方响铃中…'
                    : '语音链路就绪'
                : ''}
          </p>
          {audio.notice && <p className="muted" role="alert" style={{ color: 'var(--warn)' }}>{audio.notice}</p>}

          <div className="call-stage__actions">
            {call.state === 'ringing' && (
              <button className="btn btn--ok" disabled={!online || busy} onClick={() => void execute({ op: 'answer', args: {} })}>
                <PhoneCall size={17} /> 接听
              </button>
            )}
            {['ringing', 'offhook'].includes(call.state) && (
              <button className="btn btn--danger" disabled={!online} onClick={() => void execute({ op: 'hangup', args: {} })}>
                <PhoneOff size={17} /> 挂断
              </button>
            )}
            {audio.phase === 'active' && (
              <>
                <button
                  className="btn btn--ghost"
                  aria-pressed={audio.muted}
                  onClick={audio.toggleMute}
                >
                  {audio.muted ? <MicOff size={16} /> : <Mic size={16} />}
                  {audio.muted ? '取消静音' : '静音'}
                </button>
                {audio.canToggleSpeaker && (
                  <button
                    className={`btn ${audio.speaker ? '' : 'btn--ghost'}`}
                    aria-pressed={audio.speaker}
                    onClick={audio.toggleSpeaker}
                  >
                    {audio.speaker ? <Volume2 size={16} /> : <VolumeX size={16} />}
                    {audio.speaker ? '免提已开' : '免提'}
                  </button>
                )}
                <button className="btn btn--ghost" onClick={() => void audio.recapture()} title="重新采集麦克风">
                  <RefreshCw size={15} />
                </button>
              </>
            )}
            {audio.phase === 'connecting' && (
              <button className="btn btn--ghost" onClick={audio.stop}>
                取消准备
              </button>
            )}
          </div>
        </section>
      )}

      <div className="dialer-wrap">
        <div className="sim-bar">
          {useUnifiedStrip ? (
            <div className="chip-strip" role="radiogroup" aria-label="选择拨出线路与号码">
              {unifiedActiveCards.map(({ host, profile }) => {
                const isSelected = host.id === activeHostId && profile.id === selectedProfileId;
                const cardOnline = wsStatus === 'online' && Boolean(host.connected);
                const ready = cardOnline && isProfileServiceReady(profile);
                return (
                  <button
                    key={`${host.id}:${profile.id}`}
                    type="button"
                    role="radio"
                    aria-checked={isSelected}
                    className={`sim-chip ${isSelected ? 'sim-chip--selected' : ''}`}
                    onClick={() => {
                      pendingSelectRef.current = { hostId: host.id, profileId: profile.id };
                      setActiveHostId(host.id);
                      setSelectedProfileId(profile.id);
                      setFeedback('');
                    }}
                  >
                    <span className={`dot ${ready ? 'dot--ok' : 'dot--warn'}`} />
                    <span className="sim-chip__label">{profile.label}</span>
                    {profile.phoneNumber && <span className="sim-chip__num mono">{profile.phoneNumber}</span>}
                    <span className="sim-chip__num" style={{ opacity: 0.65 }}>· {host.name}</span>
                  </button>
                );
              })}
            </div>
          ) : (
            <ProfilePicker
              key={activeHostId || 'none'}
              id="dial-profile"
              profiles={profiles}
              selectedId={selectedProfileId}
              onChange={setSelectedProfileId}
              online={online}
              switchCapability={activeHost?.switchCapability}
              onSwitchConfirm={handleSwitchProfile}
              onSwitchingChange={setSwitchingProfile}
              actionLabel="拨号"
              compact
            />
          )}
          {activeHost?.error && <p className="muted" style={{ color: 'var(--danger)' }}>{activeHost.error}</p>}
        </div>

        <div className="dial-display">
          <input
            id="dial-number"
            aria-label="输入对方号码"
            className="dial-display__input mono"
            type="tel"
            autoComplete="off"
            maxLength={21}
            placeholder="输入号码"
            value={number}
            onChange={e => setNumber(e.target.value)}
          />
          {feedback && (
            <p className="muted" role="status" style={{ textAlign: 'center' }}>
              {feedback}
            </p>
          )}
        </div>

        <div className="dialpad" aria-label="拨号键盘">
          {DIAL_KEYS.map(item => (
            <button
              key={item.k}
              type="button"
              className="dialpad__key"
              onClick={() => {
                if (item.k === 'del') {
                  setNumber(prev => prev.slice(0, -1));
                } else if (number.length < 21) {
                  setNumber(prev => prev + item.k);
                }
              }}
              aria-label={item.k === 'del' ? '退格' : item.k}
            >
              {item.k === 'del' ? (
                <Delete size={20} />
              ) : (
                <>
                  <span className="dialpad__num">{item.k}</span>
                  {item.sub && <span className="dialpad__sub">{item.sub}</span>}
                </>
              )}
            </button>
          ))}
        </div>

        <div className="dial-cta">
          <button
            className={`btn dial-cta__btn ${confirmOp === 'dial' ? 'btn--pending' : 'btn--ok'}`}
            disabled={!online || busy || switchingProfile || !numberValid || !canDialProfile || call.state !== 'idle'}
            onClick={() =>
              void execute(
                {
                  op: 'dial',
                  args: {
                    number: number.trim(),
                    ...(selectedProfileId ? { profileId: selectedProfileId } : {}),
                  },
                },
                true
              )
            }
          >
            <Phone size={18} />
            {confirmOp === 'dial'
              ? `再次点击确认呼叫 ${number.trim()}`
              : '呼叫'}
          </button>
        </div>
      </div>
    </>
  );
}
