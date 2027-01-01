import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { useClient } from './client';
import type { CaptureDiagnostics } from './types';
import { microphoneError } from './sound';
import { canToggleNativeSpeakerphone, getNativeSpeakerphone, setNativeCallAudioActive, setNativeSpeakerphone } from './native';

interface CellularAudioValue {
  phase: 'idle' | 'connecting' | 'active';
  hostId: string | null;
  muted: boolean;
  speaker: boolean;
  canToggleSpeaker: boolean;
  notice: string | null;
  start: (hostId: string) => Promise<void>;
  stop: () => void;
  toggleMute: () => void;
  toggleSpeaker: () => void;
  recapture: () => Promise<void>;
  capture: CaptureDiagnostics | null;
}

const CellularAudioContext = createContext<CellularAudioValue | null>(null);

/** Global lifetime: navigating between Dialer / SMS / History never drops an active call. */
export function CellularAudioProvider({ children }: { children: ReactNode }) {
  const { wsStatus, hosts, iceServers, sendMedia, onMediaEvent } = useClient();
  const [phase, setPhase] = useState<'idle' | 'connecting' | 'active'>('idle');
  const [hostId, setHostId] = useState<string | null>(null);
  const [muted, setMuted] = useState(false);
  const [speaker, setSpeaker] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const canToggleSpeaker = canToggleNativeSpeakerphone();
  const [capture, setCapture] = useState<CaptureDiagnostics | null>(null);

  const hostIdRef = useRef<string | null>(null);
  const diagnosticTimer = useRef<number | null>(null);
  const transceiver = useRef<RTCRtpTransceiver | null>(null);
  const processing = useRef(true);
  const pc = useRef<RTCPeerConnection | null>(null);
  const mic = useRef<MediaStream | null>(null);
  const audio = useRef<HTMLAudioElement | null>(null);
  const readyWait = useRef<{ resolve: () => void; reject: (error: Error) => void } | null>(null);
  const serverReady = useRef(false);
  const playbackReady = useRef(false);
  const hadCall = useRef(false);
  const timer = useRef<number | null>(null);
  const generation = useRef(0);
  const incoming = useRef<RTCIceCandidateInit[]>([]);
  const outgoing = useRef<RTCIceCandidateInit[]>([]);

  const reset = useCallback((message: string | null = null) => {
    generation.current++;
    serverReady.current = false;
    playbackReady.current = false;
    readyWait.current?.reject(new Error(message || '语音准备已取消'));
    readyWait.current = null;
    if (timer.current) clearTimeout(timer.current);
    if (diagnosticTimer.current) clearTimeout(diagnosticTimer.current);
    setCapture(null);
    transceiver.current = null;
    pc.current?.close();
    pc.current = null;
    mic.current?.getTracks().forEach(t => t.stop());
    mic.current = null;
    if (audio.current) audio.current.srcObject = null;
    incoming.current = [];
    outgoing.current = [];
    hostIdRef.current = null;
    setHostId(null);
    setPhase('idle');
    setMuted(false);
    setSpeaker(false);
    setNativeCallAudioActive(false);
    if (message) setNotice(message);
  }, []);

  const markReady = useCallback(() => {
    if (serverReady.current && playbackReady.current && pc.current?.connectionState === 'connected') {
      if (timer.current) clearTimeout(timer.current);
      setPhase('active');
      setNativeCallAudioActive(true);
      setSpeaker(getNativeSpeakerphone());
      readyWait.current?.resolve();
      readyWait.current = null;
    }
  }, []);

  const stop = useCallback(() => {
    const activeId = hostIdRef.current;
    if (activeId) sendMedia({ t: 'media', hostId: activeId, op: 'stop' });
    reset();
  }, [sendMedia, reset]);

  useEffect(
    () =>
      onMediaEvent(event => {
        const peer = pc.current;
        if (!peer || event.hostId !== hostIdRef.current) return;
        if (event.event === 'state') {
          serverReady.current = event.media.ready === true;
          markReady();
        } else if (event.event === 'answer') {
          void peer
            .setRemoteDescription({ type: 'answer', sdp: event.sdp })
            .then(async () => {
              if (!['sendrecv', 'sendonly'].includes(transceiver.current?.currentDirection ?? '')) {
                throw new Error('WebRTC 没有协商上行发送方向，未拨号或接听');
              }
              for (const candidate of incoming.current.splice(0)) await peer.addIceCandidate(candidate);
              for (const candidate of outgoing.current.splice(0)) {
                sendMedia({ t: 'media', hostId: event.hostId, op: 'candidate', candidate });
              }
            })
            .catch(error => {
              stop();
              setNotice(error.message);
            });
        } else if (event.event === 'candidate') {
          if (peer.remoteDescription) void peer.addIceCandidate(event.candidate).catch(() => {});
          else incoming.current.push(event.candidate);
        } else if (event.event === 'ended' || event.event === 'error') {
          reset(event.message);
        }
      }),
    [onMediaEvent, reset, sendMedia, stop, markReady]
  );

  useEffect(() => {
    if (!pc.current || !hostIdRef.current) return;
    const host = hosts.find(h => h.id === hostIdRef.current);
    const callState = host?.call.state ?? 'unknown';
    if (callState !== 'idle' && callState !== 'unknown') hadCall.current = true;
    if (wsStatus !== 'online' || (hadCall.current && callState === 'idle')) stop();
  }, [wsStatus, hosts, stop]);

  useEffect(
    () => () => {
      const activeId = hostIdRef.current;
      if (activeId) sendMedia({ t: 'media', hostId: activeId, op: 'stop' });
      reset();
    },
    [reset, sendMedia]
  );

  const start = useCallback(
    async (targetHostId: string) => {
      if (pc.current) {
        if (hostIdRef.current === targetHostId && serverReady.current && pc.current.connectionState === 'connected') return;
        throw new Error('语音正在准备，请稍候');
      }
      setNotice(null);
      setPhase('connecting');
      hostIdRef.current = targetHostId;
      setHostId(targetHostId);
      const targetHost = hosts.find(h => h.id === targetHostId);
      hadCall.current = targetHost ? targetHost.call.state !== 'idle' && targetHost.call.state !== 'unknown' : false;
      const attempt = ++generation.current;

      try {
        if (!navigator.mediaDevices?.getUserMedia) throw new Error('麦克风需要 HTTPS 安全来源');
        const stream = await navigator.mediaDevices
          .getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true, channelCount: 1 } })
          .catch(error => {
            throw new Error(microphoneError(error));
          });
        if (attempt !== generation.current) {
          stream.getTracks().forEach(t => t.stop());
          throw new Error('语音准备已取消');
        }
        mic.current = stream;
        processing.current = true;
        setMuted(false);

        const peer = new RTCPeerConnection({ iceServers });
        pc.current = peer;
        const playback = audio.current ?? new Audio();
        audio.current = playback;
        playback.autoplay = true;

        const track = stream.getAudioTracks()[0];
        if (!track || track.readyState !== 'live') throw new Error('麦克风没有可用音轨');
        track.enabled = true;
        transceiver.current = peer.addTransceiver(track, { direction: 'sendrecv', streams: [stream] });
        if (transceiver.current.sender.track !== track) throw new Error('麦克风未绑定 WebRTC 发送端');

        const diagnose = async () => {
          try {
            const stats = await peer.getStats();
            if (pc.current !== peer) return;
            const reports = [...stats.values()];
            const tx = transceiver.current;
            const live = mic.current?.getAudioTracks()[0];
            const outbound = reports.filter(r => r.type === 'outbound-rtp' && (r.kind === 'audio' || r.mediaType === 'audio'));
            const source =
              reports.find(r => r.type === 'media-source' && r.kind === 'audio') ??
              reports.find(r => r.type === 'track' && r.kind === 'audio' && !r.remoteSource);
            const finiteLevel = (value: unknown) =>
              typeof value === 'number' && Number.isFinite(value) ? Math.max(0, Math.min(1, value)) : null;
            const snapshot: CaptureDiagnostics = {
              trackEnabled: live?.enabled ?? false,
              trackMuted: live?.muted ?? false,
              trackState: live?.readyState ?? 'absent',
              senderBound: !!live && tx?.sender.track === live,
              direction: tx?.currentDirection ?? 'unknown',
              packets: outbound.reduce((n, r) => n + (r.packetsSent ?? 0), 0),
              bytes: outbound.reduce((n, r) => n + (r.bytesSent ?? 0), 0),
              captureLevel: finiteLevel(source?.audioLevel),
              audioLevel: finiteLevel(outbound[0]?.audioLevel),
              processing: processing.current,
            };
            setCapture(snapshot);
            sendMedia({ t: 'media', hostId: targetHostId, op: 'diagnostics', capture: snapshot });
          } catch {}
          if (pc.current === peer) diagnosticTimer.current = window.setTimeout(diagnose, 1000);
        };
        diagnosticTimer.current = window.setTimeout(diagnose, 1000);

        peer.ontrack = event => {
          playback.srcObject = event.streams[0] ?? new MediaStream([event.track]);
          void playback
            .play()
            .then(() => {
              if (pc.current !== peer) return;
              playbackReady.current = true;
              markReady();
            })
            .catch(() => {
              reset('声音播放被浏览器拦截，未拨号或接听');
              sendMedia({ t: 'media', hostId: targetHostId, op: 'stop' });
            });
        };

        peer.onicecandidate = event => {
          if (event.candidate) {
            const candidate = event.candidate.toJSON();
            if (peer.remoteDescription) sendMedia({ t: 'media', hostId: targetHostId, op: 'candidate', candidate });
            else outgoing.current.push(candidate);
          }
        };

        peer.onconnectionstatechange = () => {
          if (pc.current !== peer) return;
          if (peer.connectionState === 'connected') markReady();
          if (['failed', 'closed'].includes(peer.connectionState)) {
            stop();
            setNotice('蜂窝语音连接失败，请检查网络与 TURN');
          }
        };

        await peer.setLocalDescription(await peer.createOffer());
        if (!sendMedia({ t: 'media', hostId: targetHostId, op: 'start', sdp: peer.localDescription!.sdp })) {
          throw new Error('服务端连接已断开');
        }

        await new Promise<void>((resolve, reject) => {
          readyWait.current = { resolve, reject };
          timer.current = window.setTimeout(() => {
            stop();
            setNotice('语音准备超时，未拨号或接听，请检查网络与麦克风权限');
          }, 30000);
          markReady();
        });
      } catch (error) {
        stop();
        const message = error instanceof Error ? error.message : String(error);
        setNotice(message);
        throw new Error(message);
      }
    },
    [hosts, iceServers, sendMedia, stop, reset, markReady]
  );

  const recapture = async () => {
    const peer = pc.current;
    const tx = transceiver.current;
    if (!peer || !tx) return;
    let replacement: MediaStream | null = null;
    try {
      replacement = await navigator.mediaDevices.getUserMedia({
        audio: { channelCount: 1, echoCancellation: false, noiseSuppression: false, autoGainControl: false },
      });
      const track = replacement.getAudioTracks()[0];
      if (!track || track.readyState !== 'live') throw new Error('新麦克风音轨不可用');
      if (pc.current !== peer) {
        replacement.getTracks().forEach(t => t.stop());
        return;
      }
      track.enabled = true;
      await tx.sender.replaceTrack(track);
      if (pc.current !== peer) {
        replacement.getTracks().forEach(t => t.stop());
        return;
      }
      mic.current?.getTracks().forEach(t => t.stop());
      mic.current = replacement;
      processing.current = false;
      setMuted(false);
      setNotice('已重新采集麦克风并关闭语音处理，请说话确认上行电平。');
    } catch (error) {
      replacement?.getTracks().forEach(t => t.stop());
      setNotice(microphoneError(error));
    }
  };

  const toggleMute = () => {
    if (!mic.current) return;
    const next = !muted;
    mic.current.getAudioTracks().forEach(t => {
      t.enabled = !next;
    });
    setMuted(next);
  };

  const toggleSpeaker = () => {
    if (!canToggleSpeaker) return;
    const next = !speaker;
    setNativeSpeakerphone(next);
    setSpeaker(next);
  };

  return (
    <CellularAudioContext.Provider
      value={{ phase, hostId, muted, speaker, canToggleSpeaker, notice, start, stop, toggleMute, toggleSpeaker, recapture, capture }}
    >
      {children}
    </CellularAudioContext.Provider>
  );
}

export function useCellularAudio() {
  const ctx = useContext(CellularAudioContext);
  if (!ctx) throw new Error('CellularAudioProvider required');
  return ctx;
}
