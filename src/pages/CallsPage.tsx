import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { Filter, MessageSquare, Phone, PhoneIncoming, PhoneMissed, PhoneOutgoing, RefreshCw, X } from 'lucide-react';
import { useClient } from '../lib/client';
import { useContacts } from '../lib/contacts';
import { formatRelativeTime } from '../lib/format';
import type { CallRecord } from '../lib/types';
import { HostChipStrip } from '../components/HostChipStrip';

const QUERY_STORAGE_KEY = 'phonelink:calls-query:v1';

function formatDuration(active: number | null, end: number | null): string {
  if (!active || !end || end < active) return '未接通';
  const sec = Math.max(0, Math.round((end - active) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return m > 0 ? `${m}分${s}秒` : `${s}秒`;
}

function formatLocalCallTag(c: CallRecord): string {
  if (c.localLabel) return c.localLabel;
  if (c.localNumber) return c.localNumber;
  if (c.subscriptionId && c.subscriptionId > 0) return `SIM #${c.subscriptionId}`;
  return '归属未知';
}

export function CallsPage() {
  const navigate = useNavigate();
  const { hosts, activeHost, activeHostId, setActiveHostId, apiFetch } = useClient();
  const { getContactName } = useContacts();
  const [searchParams, setSearchParams] = useSearchParams();
  const [filterOpen, setFilterOpen] = useState(false);
  const [calls, setCalls] = useState<CallRecord[]>([]);
  const [nextId, setNextId] = useState(0);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    if ([...searchParams.keys()].length > 0) {
      try {
        localStorage.setItem(QUERY_STORAGE_KEY, searchParams.toString());
      } catch {}
    } else {
      try {
        const saved = localStorage.getItem(QUERY_STORAGE_KEY);
        if (saved) setSearchParams(new URLSearchParams(saved), { replace: true });
      } catch {}
    }
  }, [searchParams, setSearchParams]);

  const appliedProfile = searchParams.get('profile') || '';
  const profiles = useMemo(() => (activeHost?.profiles ?? []).filter(p => !p.hidden), [activeHost?.profiles]);
  const activeProfileLabel = profiles.find(p => p.id === appliedProfile)?.label || appliedProfile;

  const setProfileFilter = useCallback(
    (profileId: string, replace = false) => {
      const next = new URLSearchParams(searchParams);
      if (profileId) next.set('profile', profileId);
      else next.delete('profile');
      setSearchParams(next, { replace });
      try {
        if (next.toString()) localStorage.setItem(QUERY_STORAGE_KEY, next.toString());
        else localStorage.removeItem(QUERY_STORAGE_KEY);
      } catch {}
    },
    [searchParams, setSearchParams]
  );

  // Automatically clear ?profile= when it does not belong to the active host
  useEffect(() => {
    if (!activeHost || !appliedProfile) return;
    if (!profiles.some(p => p.id === appliedProfile)) {
      setProfileFilter('', true);
    }
  }, [activeHost, appliedProfile, profiles, setProfileFilter]);

  const handleSelectHost = (nextHostId: string) => {
    if (nextHostId === activeHostId) return;
    setActiveHostId(nextHostId);
    if (appliedProfile) {
      const nextHost = hosts.find(h => h.id === nextHostId);
      const nextProfiles = nextHost?.profiles ?? [];
      if (!nextProfiles.some(p => p.id === appliedProfile)) {
        setProfileFilter('', true);
      }
    }
  };

  const load = useCallback(
    async (beforeId = 0) => {
      if (!activeHostId) return;
      setLoading(true);
      setError('');
      try {
        const params = new URLSearchParams({ limit: '30' });
        if (beforeId > 0) params.set('beforeId', String(beforeId));
        if (appliedProfile) params.set('localProfileId', appliedProfile);
        const res = await apiFetch<{ calls: CallRecord[]; nextId: number }>(
          `/api/hosts/${encodeURIComponent(activeHostId)}/calls?${params.toString()}`
        );
        setCalls(prev => (beforeId > 0 ? [...prev, ...res.calls] : res.calls));
        setNextId(res.nextId || 0);
      } catch (err) {
        setError(err instanceof Error ? err.message : String(err));
      } finally {
        setLoading(false);
      }
    },
    [activeHostId, apiFetch, appliedProfile]
  );

  useEffect(() => {
    void load(0);
  }, [load]);

  const callState = activeHost?.call.state ?? 'idle';
  const callAt = activeHost?.call.at ?? 0;
  const prevCallRef = useRef<{ hostId: string; state: string; at: number } | null>(null);

  useEffect(() => {
    const prev = prevCallRef.current;
    prevCallRef.current = { hostId: activeHostId, state: callState, at: callAt };
    if (!prev || prev.hostId !== activeHostId) return;
    if (callState === 'idle' && (prev.state !== 'idle' || (callAt > 0 && callAt !== prev.at))) {
      void load(0);
    }
  }, [activeHostId, callState, callAt, load]);

  return (
    <>
      <header className="page-header">
        <div className="page-header__left">
          <h1 className="page-header__title">通话</h1>
        </div>
        <div className="page-header__actions">
          <button
            type="button"
            className={`icon-btn ${filterOpen || appliedProfile ? 'icon-btn--active' : ''}`}
            aria-label="按本机号码筛选"
            title="按本机号码筛选"
            onClick={() => setFilterOpen(v => !v)}
          >
            <Filter size={17} />
          </button>
          <button
            type="button"
            className="icon-btn"
            aria-label="刷新通话记录"
            title="刷新通话记录"
            disabled={loading}
            onClick={() => void load(0)}
          >
            <RefreshCw size={18} />
          </button>
        </div>
      </header>

      <HostChipStrip hosts={hosts} activeHostId={activeHostId} onSelect={handleSelectHost} />

      {filterOpen && (
        <div className="search-drawer">
          <div className="chip-strip">
            <button
              type="button"
              className={`sim-chip ${!appliedProfile ? 'sim-chip--selected' : ''}`}
              onClick={() => setProfileFilter('')}
            >
              全部号码
            </button>
            {profiles.map(p => (
              <button
                key={p.id}
                type="button"
                className={`sim-chip ${appliedProfile === p.id ? 'sim-chip--selected' : ''}`}
                onClick={() => setProfileFilter(p.id)}
              >
                {p.label}
              </button>
            ))}
          </div>
        </div>
      )}

      {!filterOpen && appliedProfile && (
        <div className="filter-summary">
          <span>已筛选：本机 {activeProfileLabel}</span>
          <button type="button" className="icon-btn icon-btn--sm" onClick={() => setProfileFilter('')} aria-label="清除筛选">
            <X size={14} />
          </button>
        </div>
      )}

      {error && (
        <p className="muted" role="alert" style={{ padding: '10px 16px', color: 'var(--danger)' }}>
          {error}
        </p>
      )}

      {!calls.length ? (
        <div className="empty-state">{loading ? '正在加载通话记录…' : '暂无通话记录'}</div>
      ) : (
        <ul className="feed-list">
          {calls.map(c => {
            const missed = c.direction === 'incoming' && Boolean(c.endedAt) && !c.activeAt;
            const contactName = getContactName(c.number);
            return (
              <li key={c.id} className="feed-row">
                <div className="feed-row__top">
                  <span className="feed-row__title">
                    {missed ? (
                      <PhoneMissed size={15} style={{ color: 'var(--danger)', flexShrink: 0 }} />
                    ) : c.direction === 'incoming' ? (
                      <PhoneIncoming size={15} style={{ color: 'var(--ok)', flexShrink: 0 }} />
                    ) : (
                      <PhoneOutgoing size={15} style={{ color: 'var(--accent)', flexShrink: 0 }} />
                    )}
                    <span className={contactName ? undefined : 'mono'} style={missed ? { color: 'var(--danger)' } : undefined}>
                      {contactName || c.number || '未知号码'}
                    </span>
                    {contactName && c.number && (
                      <span className="mono muted" style={{ fontSize: 12 }}>
                        {c.number}
                      </span>
                    )}
                    <span className="pill">{formatLocalCallTag(c)}</span>
                  </span>
                  <div className="row" style={{ gap: 2 }}>
                    <span className="feed-row__time" style={{ marginRight: 4 }}>
                      {formatRelativeTime(c.startedAt)}
                    </span>
                    {c.number && (
                      <>
                        <button
                          type="button"
                          className="icon-btn icon-btn--sm"
                          title="回拨"
                          onClick={() => navigate(`/?number=${encodeURIComponent(c.number)}`)}
                        >
                          <Phone size={15} />
                        </button>
                        <button
                          type="button"
                          className="icon-btn icon-btn--sm"
                          title="发短信"
                          onClick={() => navigate(`/sms?compose=1&to=${encodeURIComponent(c.number)}`)}
                        >
                          <MessageSquare size={15} />
                        </button>
                      </>
                    )}
                  </div>
                </div>
                <div className="muted" style={{ fontSize: 12 }}>
                  {missed ? '未接来电' : c.direction === 'incoming' ? '呼入' : '呼出'} ·{' '}
                  {c.endedAt ? formatDuration(c.activeAt, c.endedAt) : '进行中'}
                  {c.disconnectCause != null ? ` · 码 ${c.disconnectCause}` : ''}
                </div>
              </li>
            );
          })}
        </ul>
      )}

      {nextId > 0 && (
        <div className="load-more">
          <button className="btn btn--ghost btn--sm" disabled={loading} onClick={() => void load(nextId)}>
            加载更早通话
          </button>
        </div>
      )}
    </>
  );
}
