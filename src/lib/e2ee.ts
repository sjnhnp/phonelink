import { getNativeE2eePrivateKey, setNativeE2eePrivateKey } from './native';

export const E2EE_PREFIX = 'PLE2EE1:';
const E2EE_INFO = new TextEncoder().encode('phonelink-e2ee-v1');
const E2EE_ENVELOPE_RE = /^PLE2EE1:([A-Za-z0-9_-]{87}):([A-Za-z0-9_-]{16}):([A-Za-z0-9_-]{22,})$/;

const PRIV_STORAGE_KEY = 'phonelink:e2ee:priv:v1';
const PUB_STORAGE_KEY = 'phonelink:e2ee:pub:v1';

// Fixed ASN.1 SPKI header for uncompressed P-256 public key (65 bytes)
const P256_SPKI_PREFIX = new Uint8Array([
  0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01,
  0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
]);

// Cache decrypted plaintexts in memory to avoid repeating ECDH per render (bounded FIFO)
const DECRYPT_CACHE_MAX = 2000;
const decryptCache = new Map<string, string>();
let cachedPrivKeyB64 = '';
let cachedPrivKeyPromise: Promise<CryptoKey> | null = null;

function putDecryptCache(envelope: string, plain: string): void {
  if (decryptCache.has(envelope)) return;
  if (decryptCache.size >= DECRYPT_CACHE_MAX) {
    const oldest = decryptCache.keys().next().value;
    if (oldest !== undefined) decryptCache.delete(oldest);
  }
  decryptCache.set(envelope, plain);
}

function resetPrivateKeyCache(): void {
  cachedPrivKeyB64 = '';
  cachedPrivKeyPromise = null;
}

function toBase64Url(bytes: Uint8Array): string {
  let binary = '';
  for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function fromBase64Url(text: string): Uint8Array {
  const padded = text.replace(/-/g, '+').replace(/_/g, '/');
  const padLen = (4 - (padded.length % 4)) % 4;
  const binary = atob(padded + '='.repeat(padLen));
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
  return out;
}

function toArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
}

function extractRawPubFromSpki(spki: Uint8Array): Uint8Array {
  if (spki.length < 65) throw new Error('SPKI 公钥长度异常');
  const raw = spki.subarray(spki.length - 65);
  if (raw[0] !== 0x04) throw new Error('仅支持未压缩 P-256 公钥');
  return raw;
}

export function isEncryptedBody(body: string | null | undefined): boolean {
  return typeof body === 'string' && body.startsWith(E2EE_PREFIX);
}

export function isValidPublicKey(publicKeyB64: string | null | undefined): boolean {
  if (typeof publicKeyB64 !== 'string') return false;
  const trimmed = publicKeyB64.trim();
  if (!/^[A-Za-z0-9_-]{87}$/.test(trimmed)) return false;
  try {
    const raw = fromBase64Url(trimmed);
    return raw.length === 65 && raw[0] === 0x04;
  } catch {
    return false;
  }
}

export function isCryptoAvailable(): boolean {
  return typeof window !== 'undefined' && Boolean(window.crypto?.subtle);
}

export async function publicKeyFingerprint(publicKeyB64: string): Promise<string> {
  if (!isCryptoAvailable() || !isValidPublicKey(publicKeyB64)) return '';
  const digest = new Uint8Array(await window.crypto.subtle.digest('SHA-256', toArrayBuffer(fromBase64Url(publicKeyB64.trim()))));
  let hex = '';
  for (let i = 0; i < 8; i++) hex += digest[i].toString(16).padStart(2, '0');
  const upper = hex.toUpperCase();
  return `${upper.slice(0, 4)}-${upper.slice(4, 8)}-${upper.slice(8, 12)}-${upper.slice(12, 16)}`;
}

async function importRawPublicKey(publicKeyB64: string): Promise<CryptoKey> {
  const raw = fromBase64Url(publicKeyB64.trim());
  if (raw.length !== 65 || raw[0] !== 0x04) throw new Error('无效的 P-256 公钥格式');
  return window.crypto.subtle.importKey('raw', toArrayBuffer(raw), { name: 'ECDH', namedCurve: 'P-256' }, true, []);
}

async function importPkcs8PrivateKey(privateKeyB64: string): Promise<CryptoKey> {
  const trimmed = privateKeyB64.trim();
  if (cachedPrivKeyPromise && cachedPrivKeyB64 === trimmed) {
    return cachedPrivKeyPromise;
  }
  const der = fromBase64Url(trimmed);
  const promise = window.crypto.subtle
    .importKey('pkcs8', toArrayBuffer(der), { name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits'])
    .catch(err => {
      if (cachedPrivKeyB64 === trimmed) resetPrivateKeyCache();
      throw err;
    });
  cachedPrivKeyB64 = trimmed;
  cachedPrivKeyPromise = promise;
  return promise;
}

async function deriveAesKey(privateKey: CryptoKey, peerPublicKey: CryptoKey): Promise<CryptoKey> {
  const sharedBits = await window.crypto.subtle.deriveBits({ name: 'ECDH', public: peerPublicKey }, privateKey, 256);
  const hkdfKey = await window.crypto.subtle.importKey('raw', sharedBits, 'HKDF', false, ['deriveKey']);
  return window.crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: new ArrayBuffer(0), info: toArrayBuffer(E2EE_INFO) },
    hkdfKey,
    { name: 'AES-GCM', length: 256 },
    false,
    ['encrypt', 'decrypt']
  );
}

/**
 * Derive uncompressed 65-byte P-256 public key from PKCS#8 private key via JWK export.
 */
export async function derivePublicKeyFromPrivate(privateKeyB64: string): Promise<string> {
  const privKey = await importPkcs8PrivateKey(privateKeyB64);
  const jwk = await window.crypto.subtle.exportKey('jwk', privKey);
  if (!jwk.x || !jwk.y || jwk.crv !== 'P-256') {
    throw new Error('私钥不是有效的 P-256 密钥');
  }
  const x = fromBase64Url(jwk.x);
  const y = fromBase64Url(jwk.y);
  if (x.length !== 32 || y.length !== 32) {
    throw new Error('私钥坐标长度异常');
  }
  const raw = new Uint8Array(65);
  raw[0] = 0x04;
  raw.set(x, 1);
  raw.set(y, 33);
  return toBase64Url(raw);
}

export async function generateClientKeyPair(): Promise<{ publicKey: string; privateKey: string }> {
  if (!isCryptoAvailable()) {
    throw new Error('当前环境不支持 WebCrypto（请使用 HTTPS 访问）');
  }
  const pair = await window.crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']);
  const privDer = new Uint8Array(await window.crypto.subtle.exportKey('pkcs8', pair.privateKey));
  const pubRaw = new Uint8Array(await window.crypto.subtle.exportKey('raw', pair.publicKey));
  return {
    publicKey: toBase64Url(pubRaw),
    privateKey: toBase64Url(privDer),
  };
}

export async function encryptWithPublicKey(publicKeyB64: string, plaintext: string): Promise<string> {
  if (!isCryptoAvailable()) {
    throw new Error('当前环境不支持 WebCrypto（请使用 HTTPS 访问）');
  }
  const recipientPub = await importRawPublicKey(publicKeyB64);
  const eph = await window.crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']);
  const ephSpki = new Uint8Array(await window.crypto.subtle.exportKey('spki', eph.publicKey));
  const ephPubB64 = toBase64Url(extractRawPubFromSpki(ephSpki));
  const aesKey = await deriveAesKey(eph.privateKey, recipientPub);
  const iv = window.crypto.getRandomValues(new Uint8Array(12));
  const aad = new TextEncoder().encode(`${E2EE_PREFIX}${ephPubB64}`);
  const ctAndTag = new Uint8Array(
    await window.crypto.subtle.encrypt(
      { name: 'AES-GCM', iv: toArrayBuffer(iv), additionalData: toArrayBuffer(aad), tagLength: 128 },
      aesKey,
      toArrayBuffer(new TextEncoder().encode(plaintext))
    )
  );
  return `${E2EE_PREFIX}${ephPubB64}:${toBase64Url(iv)}:${toBase64Url(ctAndTag)}`;
}

export async function decryptWithPrivateKey(privateKeyB64: string, envelope: string): Promise<string> {
  if (!isCryptoAvailable()) {
    throw new Error('当前环境不支持 WebCrypto（请使用 HTTPS 访问）');
  }
  const match = envelope.match(E2EE_ENVELOPE_RE);
  if (!match) throw new Error('无效的 E2EE 密文格式');
  const [, ephPubB64, ivB64, payloadB64] = match;
  const recipientPriv = await importPkcs8PrivateKey(privateKeyB64);
  const ephRaw = fromBase64Url(ephPubB64);
  const spki = new Uint8Array(P256_SPKI_PREFIX.length + ephRaw.length);
  spki.set(P256_SPKI_PREFIX, 0);
  spki.set(ephRaw, P256_SPKI_PREFIX.length);
  const ephPub = await window.crypto.subtle.importKey('spki', toArrayBuffer(spki), { name: 'ECDH', namedCurve: 'P-256' }, false, []);
  const aesKey = await deriveAesKey(recipientPriv, ephPub);
  const iv = fromBase64Url(ivB64);
  const payload = fromBase64Url(payloadB64);
  const aad = new TextEncoder().encode(`${E2EE_PREFIX}${ephPubB64}`);
  const plainBuf = await window.crypto.subtle.decrypt(
    { name: 'AES-GCM', iv: toArrayBuffer(iv), additionalData: toArrayBuffer(aad), tagLength: 128 },
    aesKey,
    toArrayBuffer(payload)
  );
  return new TextDecoder().decode(plainBuf);
}

export interface StoredE2eeKeys {
  privateKey: string;
  publicKey: string;
}

export function loadStoredE2eeKeys(): StoredE2eeKeys {
  try {
    let priv = localStorage.getItem(PRIV_STORAGE_KEY) || '';
    const pub = localStorage.getItem(PUB_STORAGE_KEY) || '';
    if (!priv) {
      const nativePriv = getNativeE2eePrivateKey();
      if (nativePriv) {
        priv = nativePriv;
        localStorage.setItem(PRIV_STORAGE_KEY, priv);
      }
    }
    return { privateKey: priv.trim(), publicKey: pub.trim() };
  } catch {
    return { privateKey: '', publicKey: '' };
  }
}

export function saveStoredE2eeKeys(keys: StoredE2eeKeys): void {
  const priv = keys.privateKey.trim();
  const pub = keys.publicKey.trim();
  try {
    if (priv) localStorage.setItem(PRIV_STORAGE_KEY, priv);
    else localStorage.removeItem(PRIV_STORAGE_KEY);
    if (pub) localStorage.setItem(PUB_STORAGE_KEY, pub);
    else localStorage.removeItem(PUB_STORAGE_KEY);
  } catch {}
  decryptCache.clear();
  resetPrivateKeyCache();
  setNativeE2eePrivateKey(priv);
}

export function clearStoredE2eeKeys(): void {
  try {
    localStorage.removeItem(PRIV_STORAGE_KEY);
    localStorage.removeItem(PUB_STORAGE_KEY);
  } catch {}
  decryptCache.clear();
  resetPrivateKeyCache();
  setNativeE2eePrivateKey('');
}

export function syncStoredE2eeKeyToNative(): void {
  const { privateKey } = loadStoredE2eeKeys();
  if (privateKey) {
    const nativePriv = getNativeE2eePrivateKey();
    if (!nativePriv || nativePriv !== privateKey) {
      setNativeE2eePrivateKey(privateKey);
    }
  }
}

export function getCachedDecryptedBody(body: string): string | undefined {
  return decryptCache.get(body);
}

export async function tryDecryptBody(body: string, privateKeyB64: string): Promise<{ ok: boolean; text: string }> {
  if (!isEncryptedBody(body)) return { ok: true, text: body };
  const cached = decryptCache.get(body);
  if (cached !== undefined) return { ok: true, text: cached };
  if (!privateKeyB64) return { ok: false, text: '端到端加密短信（请在「设置」导入私钥后解密）' };
  try {
    const plain = await decryptWithPrivateKey(privateKeyB64, body);
    putDecryptCache(body, plain);
    return { ok: true, text: plain };
  } catch {
    return { ok: false, text: '端到端加密短信（当前私钥无法解密）' };
  }
}
