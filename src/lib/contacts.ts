import { useCallback, useEffect, useState } from 'react';
import { getNativeContactsMap } from './native';

const CONTACTS_STORAGE_KEY = 'phonelink:contacts:v1';

function normalizeDigits(raw: string): string {
  return raw.replace(/[^0-9]/g, '');
}

function stripCountryPrefix(digits: string): string {
  if (digits.startsWith('0086') && digits.length > 11) return digits.slice(4);
  if (digits.startsWith('86') && digits.length > 11) return digits.slice(2);
  return digits;
}

function loadManualAliases(): Record<string, string> {
  try {
    const raw = localStorage.getItem(CONTACTS_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const out: Record<string, string> = {};
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === 'string' && v.trim()) {
        const d = normalizeDigits(k);
        if (d) {
          out[d] = v.trim();
          const s = stripCountryPrefix(d);
          if (s) out[s] = v.trim();
        }
      }
    }
    return out;
  } catch {
    return {};
  }
}

function loadMergedContacts(): Record<string, string> {
  const nativeMap = getNativeContactsMap();
  const manual = loadManualAliases();
  return { ...nativeMap, ...manual };
}

export function lookupContactName(number: string | null | undefined, map: Record<string, string>): string {
  if (!number) return '';
  const digits = normalizeDigits(number);
  if (!digits) return '';
  if (map[digits]) return map[digits];
  const stripped = stripCountryPrefix(digits);
  if (map[stripped]) return map[stripped];
  if (stripped.length >= 7) {
    const tail = stripped.length > 11 ? stripped.slice(-11) : stripped;
    if (map[tail]) return map[tail];
  }
  return '';
}

/**
 * Local-only contact name resolver (reads Android client shell contacts via JSBridge
 * and optional browser localStorage aliases; NEVER sends contact data to the server).
 */
export function useContacts() {
  const [contacts, setContacts] = useState<Record<string, string>>(loadMergedContacts);

  useEffect(() => {
    const refresh = () => setContacts(loadMergedContacts());
    const prev = window.__phonelinkContactsUpdated;
    window.__phonelinkContactsUpdated = () => {
      refresh();
      prev?.();
    };
    refresh();
    return () => {
      window.__phonelinkContactsUpdated = prev;
    };
  }, []);

  const getContactName = useCallback(
    (number: string | null | undefined) => lookupContactName(number, contacts),
    [contacts]
  );

  return { contacts, getContactName };
}
