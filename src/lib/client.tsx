import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import type {
  AlertItem,
  CommandResult,
  HostCommand,
  HostState,
  MediaEvent,
  MediaState,
  SmsMessage,
  SmsReceipt,
} from './types';
import { playAlertSound } from './sound';
import { isEncryptedBody, loadStoredE2eeKeys, syncStoredE2eeKeyToNative, tryDecryptBody } from './e2ee';
import { lookupContactName } from './contacts';
import { getNativeContactsMap } from './native';

type SmsEventListener = (
  event:
    | { hostId: string; type: 'sms'; message: SmsMessage }
    | { hostId: string; type: 'sms_status'; receipt: SmsReceipt }
) => void;
type MediaEventListener = (event: MediaEvent) => void;

interface ClientContextValue {
  authState: 'checking' | 'authenticated' | 'unauthenticated';
  adminConfigured: boolean;
  username: string | null;
  authError: string | null;
  login: (username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  wsStatus: 'disconnected' | 'connecting' | 'online';
  hosts: HostState[];
  activeHostId: string;
  setActiveHostId: (hostId: string) => void;
  activeHost: HostState | null;
  mediaByHost: Record<string, MediaState>;
  activeMedia: MediaState;
  iceServers: RTCIceServer[];
  alerts: AlertItem[];
  dismissAlert: (id: string) => void;
  apiFetch: <T>(path: string, init?: RequestInit & { timeoutMs?: number }) => Promise<T>;
  requestHost: (hostId: string, command: HostCommand) => Promise<CommandResult>;
  sendMedia: (payload: Record<string, unknown>) => boolean;
  onSmsEvent: (listener: SmsEventListener) => () => void;
  onMediaEvent: (listener: MediaEventListener) => () => void;
  e2eeVersion: number;
  bumpE2eeVersion: () => void;
}

const ClientContext = createContext<ClientContextValue | null>(null);
const IDLE_MEDIA: MediaState = { active: false, diagnostics: null };
const ACTIVE_HOST_STORAGE_KEY = 'phonelink:active-host:v1';

function readInitialHostId(): string {
  try {
    const fromUrl = new URLSearchParams(window.location.search).get('host')?.trim();
    if (fromUrl) return fromUrl;
  } catch {}
  try {
    return localStorage.getItem(ACTIVE_HOST_STORAGE_KEY)?.trim() ?? '';
  } catch {
    return '';
  }
}

export function ClientProvider({ children }: { children: ReactNode }) {
  const [authState, setAuthState] = useState<'checking' | 'authenticated' | 'unauthenticated'>('checking');
  const [adminConfigured, setAdminConfigured] = useState(true);
  const [username, setUsername] = useState<string | null>(null);
  const [authError, setAuthError] = useState<string | null>(null);
  const [wsStatus, setWsStatus] = useState<'disconnected' | 'connecting' | 'online'>('disconnected');
  const [hosts, setHosts] = useState<HostState[]>([]);
  const [selectedHostId, setSelectedHostId] = useState<string>(readInitialHostId);
  const [mediaByHost, setMediaByHost] = useState<Record<string, MediaState>>({});
  const [iceServers, setIceServers] = useState<RTCIceServer[]>([]);
  const [alerts, setAlerts] = useState<AlertItem[]>([]);
  const [e2eeVersion, setE2eeVersion] = useState(0);

  const bumpE2eeVersion = useCallback(() => {
    setE2eeVersion(v => v + 1);
  }, []);

  useEffect(() => {
    syncStoredE2eeKeyToNative();
  }, []);

  const wsRef = useRef<WebSocket | null>(null);
  const pendingRef = useRef<Map<string, { resolve: (res: CommandResult) => void; timer: number }>>(new Map());
  const smsListeners = useRef<Set<SmsEventListener>>(new Set());
  const mediaListeners = useRef<Set<MediaEventListener>>(new Set());
  const reconnectTimer = useRef<number | null>(null);

  const expireSession = useCallback((message = '登录会话已过期，请重新登录') => {
    setAuthState('unauthenticated');
    setUsername(null);
    setAuthError(message);
    setHosts([]);
    setMediaByHost({});
    setAlerts([]);
    setWsStatus('disconnected');
  }, []);

  const checkSession = useCallback(async () => {
    try {
      const res = await fetch('/api/auth/me', { credentials: 'same-origin' });
      const data = await res.json().catch(() => ({}));
      setAdminConfigured(data.configured !== false);
      if (res.ok && data.authenticated) {
        setUsername(data.username ?? null);
        setAuthState('authenticated');
        setAuthError(null);
      } else {
        setUsername(null);
        setAuthState('unauthenticated');
      }
    } catch {
      setAuthState('unauthenticated');
    }
  }, []);

  useEffect(() => {
    void checkSession();
  }, [checkSession]);

  const login = useCallback(async (user: string, password: string) => {
    setAuthError(null);
    const res = await fetch('/api/auth/login', {
      method: 'POST',
      credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: user.trim(), password }),
    });
    const data = await res.json().catch(() => ({ ok: false, error: `HTTP ${res.status}` }));
    if (!res.ok || data.ok === false) {
      if (res.status === 503) setAdminConfigured(false);
      const message = data.error || `登录失败 (${res.status})`;
      setAuthError(message);
      throw new Error(message);
    }
    setAdminConfigured(true);
    setUsername(data.username ?? user.trim());
    setAuthState('authenticated');
    setAuthError(null);
  }, []);

  const logout = useCallback(async () => {
    try {
      await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' });
    } catch {}
    wsRef.current?.close();
    wsRef.current = null;
    setAuthState('unauthenticated');
    setUsername(null);
    setAuthError(null);
    setHosts([]);
    setMediaByHost({});
    setAlerts([]);
    setWsStatus('disconnected');
  }, []);

  const dismissAlert = useCallback((id: string) => {
    setAlerts(prev => prev.filter(a => a.id !== id));
  }, []);

  const apiFetch = useCallback(
    async <T,>(path: string, init?: RequestInit & { timeoutMs?: number }): Promise<T> => {
      const { timeoutMs, ...fetchInit } = init || {};
      const headers = new Headers(fetchInit.headers || {});
      if (fetchInit.body && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
      let controller: AbortController | null = null;
      let timer: number | null = null;
      if (timeoutMs && timeoutMs > 0 && !fetchInit.signal) {
        controller = new AbortController();
        timer = window.setTimeout(() => controller?.abort(), timeoutMs);
      }
      try {
        const res = await fetch(path, {
          ...fetchInit,
          headers,
          credentials: 'same-origin',
          signal: fetchInit.signal ?? controller?.signal,
        });
        const data = await res.json().catch(() => ({ ok: false, error: `HTTP ${res.status}` }));
        if (res.status === 401) {
          expireSession('登录会话已过期，请重新登录');
          throw new Error(data.error || '未登录');
        }
        if (!res.ok || data.ok === false) {
          throw new Error(data.error || `请求失败 (${res.status})`);
        }
        return data as T;
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          throw new Error('请求超时，请检查设备状态后重试');
        }
        throw err;
      } finally {
        if (timer !== null) clearTimeout(timer);
      }
    },
    [expireSession]
  );

  useEffect(() => {
    if (authState !== 'authenticated') {
      wsRef.current?.close();
      wsRef.current = null;
      setWsStatus('disconnected');
      return;
    }

    let cancelled = false;
    const connect = () => {
      if (cancelled) return;
      setWsStatus('connecting');
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      const ws = new WebSocket(`${proto}//${window.location.host}/ws/client`);
      wsRef.current = ws;

      ws.onmessage = event => {
        if (cancelled) return;
        try {
          const msg = JSON.parse(String(event.data));
          if (msg.t === 'auth_error') {
            expireSession(msg.error || '登录会话已过期，请重新登录');
            ws.close();
            return;
          }
          if (msg.t === 'ready') {
            setAuthError(null);
            setWsStatus('online');
            setHosts(msg.hosts ?? []);
            setMediaByHost(msg.media ?? {});
            setIceServers(msg.iceServers ?? []);
            return;
          }
          if (msg.t === 'host_state' && msg.host) {
            setHosts(prev => {
              const idx = prev.findIndex(h => h.id === msg.hostId);
              if (idx === -1) return [...prev, msg.host];
              const next = [...prev];
              next[idx] = msg.host;
              return next;
            });
            const call = msg.host.call;
            if (call && call.state === 'ringing' && typeof call.number === 'string' && call.number.trim()) {
              const num = call.number.trim();
              const name = lookupContactName(num, getNativeContactsMap());
              const updatedTitle = name ? `来电 · ${name} (${num})` : `来电 · ${num}`;
              setAlerts(prev =>
                prev.map(a =>
                  a.kind === 'incoming_call' && a.hostId === msg.hostId && a.title !== updatedTitle
                    ? { ...a, title: updatedTitle, number: num }
                    : a
                )
              );
            }
            return;
          }
          if (msg.t === 'sms' && msg.message) {
            for (const fn of smsListeners.current) fn({ hostId: msg.hostId, type: 'sms', message: msg.message });
            return;
          }
          if (msg.t === 'sms_status' && msg.receipt) {
            for (const fn of smsListeners.current) fn({ hostId: msg.hostId, type: 'sms_status', receipt: msg.receipt });
            return;
          }
          if (msg.t === 'alert') {
            const rawBody = typeof msg.body === 'string' ? msg.body : '';
            const id = `${msg.at}-${Math.random().toString(36).slice(2, 8)}`;
            let displayTitle = typeof msg.title === 'string' ? msg.title : '';
            if (msg.kind === 'sms' && typeof msg.number === 'string' && msg.number) {
              const name = lookupContactName(msg.number, getNativeContactsMap());
              if (name) displayTitle = displayTitle.replace(msg.number, `${name} (${msg.number})`);
            } else if (msg.kind === 'incoming_call' && displayTitle.startsWith('来电 · ')) {
              const num = displayTitle.slice('来电 · '.length).trim();
              if (num && num !== '未知号码') {
                const name = lookupContactName(num, getNativeContactsMap());
                if (name) displayTitle = `来电 · ${name} (${num})`;
              }
            }
            const baseItem: AlertItem = {
              id,
              hostId: msg.hostId,
              kind: msg.kind,
              title: displayTitle,
              body: rawBody,
              at: msg.at,
              smsId: typeof msg.smsId === 'number' ? msg.smsId : undefined,
              number: typeof msg.number === 'string' ? msg.number : undefined,
            };
            const updateOnly = msg.updateOnly === true;
            if (msg.kind === 'sms' && isEncryptedBody(rawBody)) {
              const { privateKey } = loadStoredE2eeKeys();
              void tryDecryptBody(rawBody, privateKey).then(res => {
                if (cancelled) return;
                setAlerts(prev => [{ ...baseItem, body: res.text }, ...prev].slice(0, 12));
                playAlertSound(msg.kind);
              });
            } else {
              setAlerts(prev => {
                if (updateOnly && msg.kind === 'incoming_call') {
                  const idx = prev.findIndex(a => a.kind === 'incoming_call' && a.hostId === msg.hostId);
                  if (idx >= 0) {
                    const next = [...prev];
                    next[idx] = { ...next[idx], title: baseItem.title, body: baseItem.body, number: baseItem.number, at: baseItem.at };
                    return next;
                  }
                }
                return [baseItem, ...prev].slice(0, 12);
              });
              if (!updateOnly) {
                playAlertSound(msg.kind);
              }
            }
            return;
          }
          if (msg.t === 'media') {
            if (msg.event === 'state' && msg.media) {
              setMediaByHost(prev => ({ ...prev, [msg.hostId]: msg.media }));
            }
            for (const fn of mediaListeners.current) fn(msg as MediaEvent);
            return;
          }
          if (msg.t === 'result' && typeof msg.id === 'string') {
            const entry = pendingRef.current.get(msg.id);
            if (entry) {
              clearTimeout(entry.timer);
              pendingRef.current.delete(msg.id);
              entry.resolve({
                id: msg.id,
                hostId: msg.hostId,
                ok: msg.ok,
                data: msg.data,
                error: msg.error,
              });
            }
          }
        } catch {
          // Ignore malformed server message
        }
      };

      ws.onclose = event => {
        if (wsRef.current === ws) wsRef.current = null;
        for (const [id, entry] of pendingRef.current.entries()) {
          clearTimeout(entry.timer);
          entry.resolve({ id, hostId: '', ok: false, error: '连接已断开' });
        }
        pendingRef.current.clear();
        if (cancelled) return;
        setWsStatus('disconnected');
        if (event.code === 4003) {
          expireSession('登录会话已过期，请重新登录');
        } else {
          reconnectTimer.current = window.setTimeout(connect, 2500);
        }
      };
    };

    connect();
    return () => {
      cancelled = true;
      if (reconnectTimer.current) clearTimeout(reconnectTimer.current);
      wsRef.current?.close();
      wsRef.current = null;
    };
  }, [authState, expireSession]);

  const requestHost = useCallback((hostId: string, command: HostCommand): Promise<CommandResult> => {
    const ws = wsRef.current;
    const id = crypto.randomUUID ? crypto.randomUUID() : `${Date.now()}-${Math.random().toString(36).slice(2)}`;
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      return Promise.resolve({ id, hostId, ok: false, error: '与服务端的实时连接已断开' });
    }
    return new Promise(resolve => {
      const timer = window.setTimeout(() => {
        pendingRef.current.delete(id);
        resolve({ id, hostId, ok: false, error: '请求超时，请检查线路状态' });
      }, 20000);
      pendingRef.current.set(id, { resolve, timer });
      ws.send(JSON.stringify({ t: 'request', id, hostId, op: command.op, args: command.args }));
    });
  }, []);

  const sendMedia = useCallback((payload: Record<string, unknown>) => {
    const ws = wsRef.current;
    if (!ws || ws.readyState !== WebSocket.OPEN) return false;
    ws.send(JSON.stringify(payload));
    return true;
  }, []);

  const onSmsEvent = useCallback((listener: SmsEventListener) => {
    smsListeners.current.add(listener);
    return () => {
      smsListeners.current.delete(listener);
    };
  }, []);

  const onMediaEvent = useCallback((listener: MediaEventListener) => {
    mediaListeners.current.add(listener);
    return () => {
      mediaListeners.current.delete(listener);
    };
  }, []);

  const activeHostId = useMemo(() => {
    if (selectedHostId && hosts.some(h => h.id === selectedHostId)) return selectedHostId;
    return hosts.find(h => h.connected)?.id ?? hosts[0]?.id ?? '';
  }, [hosts, selectedHostId]);
  const setActiveHostId = useCallback((hostId: string) => {
    setSelectedHostId(hostId);
    try {
      if (hostId) localStorage.setItem(ACTIVE_HOST_STORAGE_KEY, hostId);
      else localStorage.removeItem(ACTIVE_HOST_STORAGE_KEY);
    } catch {}
  }, []);
  const activeHost = useMemo(() => hosts.find(h => h.id === activeHostId) ?? null, [hosts, activeHostId]);
  const activeMedia = mediaByHost[activeHostId] ?? IDLE_MEDIA;

  const value = useMemo<ClientContextValue>(
    () => ({
      authState,
      adminConfigured,
      username,
      authError,
      login,
      logout,
      wsStatus,
      hosts,
      activeHostId,
      setActiveHostId,
      activeHost,
      mediaByHost,
      activeMedia,
      iceServers,
      alerts,
      dismissAlert,
      apiFetch,
      requestHost,
      sendMedia,
      onSmsEvent,
      onMediaEvent,
      e2eeVersion,
      bumpE2eeVersion,
    }),
    [
      authState,
      adminConfigured,
      username,
      authError,
      login,
      logout,
      wsStatus,
      hosts,
      activeHostId,
      setActiveHostId,
      activeHost,
      mediaByHost,
      activeMedia,
      iceServers,
      alerts,
      dismissAlert,
      apiFetch,
      requestHost,
      sendMedia,
      onSmsEvent,
      onMediaEvent,
      e2eeVersion,
      bumpE2eeVersion,
    ]
  );

  return <ClientContext.Provider value={value}>{children}</ClientContext.Provider>;
}

export function useClient() {
  const ctx = useContext(ClientContext);
  if (!ctx) throw new Error('ClientProvider required');
  return ctx;
}
