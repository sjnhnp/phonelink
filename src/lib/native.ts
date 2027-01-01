import { useEffect, useState } from 'react';
import type { ResolvedTheme } from './theme';

export type NativePlatform = 'android' | 'ios';

export interface NativeStatus {
  isNative: boolean;
  platform: NativePlatform;
  enabled: boolean;
  connected: boolean;
  statusText: string;
  versionName: string;
  origin: string;
  username: string;
}

interface PhoneLinkNativeBridge {
  isNative?: () => boolean;
  /** 仅 iOS 外壳提供；缺省视为 Android。 */
  getPlatform?: () => NativePlatform;
  getVersionName?: () => string;
  getOrigin?: () => string;
  getUsername?: () => string;
  isKeepAliveEnabled?: () => boolean;
  isKeepAliveConnected?: () => boolean;
  getKeepAliveStatus?: () => string;
  setKeepAliveEnabled?: (enabled: boolean) => void;
  openSettings?: () => void;
  logout?: () => void;
  setTheme?: (mode: ResolvedTheme) => void;
  isSpeakerphoneOn?: () => boolean;
  setSpeakerphoneOn?: (on: boolean) => boolean;
  setCallAudioActive?: (active: boolean) => void;
  getE2eePrivateKey?: () => string;
  setE2eePrivateKey?: (key: string) => void;
  getContactsMap?: () => string;
}

declare global {
  interface Window {
    PhoneLinkNative?: PhoneLinkNativeBridge;
    __phonelinkNativeStatus?: (payload: Partial<NativeStatus>) => void;
    __phonelinkContactsUpdated?: () => void;
  }
}

function readInitialNative(): NativeStatus {
  const bridge = typeof window !== 'undefined' ? window.PhoneLinkNative : undefined;
  if (!bridge || typeof bridge.isNative !== 'function' || !bridge.isNative()) {
    return {
      isNative: false,
      platform: 'android',
      enabled: false,
      connected: false,
      statusText: '',
      versionName: '',
      origin: '',
      username: '',
    };
  }
  return {
    isNative: true,
    platform: bridge.getPlatform?.() ?? 'android',
    enabled: Boolean(bridge.isKeepAliveEnabled?.()),
    connected: Boolean(bridge.isKeepAliveConnected?.()),
    statusText: bridge.getKeepAliveStatus?.() || '',
    versionName: bridge.getVersionName?.() || '',
    origin: bridge.getOrigin?.() || '',
    username: bridge.getUsername?.() || '',
  };
}

export function syncNativeTheme(mode: ResolvedTheme): void {
  try {
    window.PhoneLinkNative?.setTheme?.(mode);
  } catch {}
}

export function setNativeKeepAlive(enabled: boolean): void {
  try {
    window.PhoneLinkNative?.setKeepAliveEnabled?.(enabled);
  } catch {}
}

export function openNativeSettings(): void {
  try {
    window.PhoneLinkNative?.openSettings?.();
  } catch {}
}

export function triggerNativeLogout(): void {
  try {
    window.PhoneLinkNative?.logout?.();
  } catch {}
}

export function isNativeApp(): boolean {
  try {
    return Boolean(window.PhoneLinkNative?.isNative?.());
  } catch {
    return false;
  }
}

/** iOS 外壳无法切换 WebKit 通话的音频路由，因此不提供免提接口。 */
export function canToggleNativeSpeakerphone(): boolean {
  return isNativeApp() && typeof window.PhoneLinkNative?.setSpeakerphoneOn === 'function';
}

export function getNativeSpeakerphone(): boolean {
  try {
    return Boolean(window.PhoneLinkNative?.isSpeakerphoneOn?.());
  } catch {
    return false;
  }
}

export function setNativeSpeakerphone(on: boolean): void {
  try {
    window.PhoneLinkNative?.setSpeakerphoneOn?.(on);
  } catch {}
}

export function setNativeCallAudioActive(active: boolean): void {
  try {
    window.PhoneLinkNative?.setCallAudioActive?.(active);
  } catch {}
}

export function getNativeE2eePrivateKey(): string {
  try {
    return window.PhoneLinkNative?.getE2eePrivateKey?.() || '';
  } catch {
    return '';
  }
}

export function setNativeE2eePrivateKey(key: string): void {
  try {
    window.PhoneLinkNative?.setE2eePrivateKey?.(key);
  } catch {}
}

export function getNativeContactsMap(): Record<string, string> {
  try {
    const raw = window.PhoneLinkNative?.getContactsMap?.();
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  } catch {
    return {};
  }
}

export function useNativeBridge(): NativeStatus {
  const [status, setStatus] = useState<NativeStatus>(readInitialNative);

  useEffect(() => {
    const prev = window.__phonelinkNativeStatus;
    window.__phonelinkNativeStatus = payload => {
      setStatus(cur => ({
        isNative: true,
        platform: cur.platform,
        enabled: payload.enabled ?? cur.enabled,
        connected: payload.connected ?? cur.connected,
        statusText: payload.statusText ?? cur.statusText,
        versionName: payload.versionName ?? cur.versionName,
        origin: payload.origin ?? cur.origin,
        username: payload.username ?? cur.username,
      }));
      prev?.(payload);
    };
    setStatus(readInitialNative());
    return () => {
      window.__phonelinkNativeStatus = prev;
    };
  }, []);

  return status;
}
