import {
  createCipheriv,
  createDecipheriv,
  createHash,
  createPrivateKey,
  createPublicKey,
  diffieHellman,
  generateKeyPairSync,
  hkdfSync,
  randomBytes,
} from 'node:crypto';

export const E2EE_PREFIX = 'PLE2EE1:';
export const E2EE_INFO = Buffer.from('phonelink-e2ee-v1', 'utf8');
export const E2EE_ENVELOPE_RE = /^PLE2EE1:([A-Za-z0-9_-]{87}):([A-Za-z0-9_-]{16}):([A-Za-z0-9_-]{22,})$/;
export const E2EE_MAX_ENVELOPE_LENGTH = 16384;

const P256_SPKI_PREFIX = Buffer.from('3059301306072a8648ce3d020106082a8648ce3d030107034200', 'hex');

function toBase64Url(buf) {
  return Buffer.from(buf).toString('base64url');
}

function fromBase64Url(text) {
  return Buffer.from(text, 'base64url');
}

export function isEncryptedBody(body) {
  return typeof body === 'string' && body.startsWith(E2EE_PREFIX);
}

export function isValidEnvelope(body) {
  return (
    typeof body === 'string' &&
    body.length <= E2EE_MAX_ENVELOPE_LENGTH &&
    E2EE_ENVELOPE_RE.test(body)
  );
}

export function isValidPublicKey(publicKeyB64) {
  if (typeof publicKeyB64 !== 'string') return false;
  const trimmed = publicKeyB64.trim();
  if (!/^[A-Za-z0-9_-]{87}$/.test(trimmed)) return false;
  const raw = fromBase64Url(trimmed);
  return raw.length === 65 && raw[0] === 0x04;
}

export function isValidPrivateKey(privateKeyB64) {
  if (typeof privateKeyB64 !== 'string') return false;
  const trimmed = privateKeyB64.trim();
  if (!/^[A-Za-z0-9_-]{40,400}$/.test(trimmed)) return false;
  try {
    const key = createPrivateKey({ key: fromBase64Url(trimmed), format: 'der', type: 'pkcs8' });
    return key.asymmetricKeyType === 'ec' && key.asymmetricKeyDetails?.namedCurve === 'prime256v1';
  } catch {
    return false;
  }
}

function rawPublicKeyToKeyObject(raw65) {
  if (raw65.length !== 65 || raw65[0] !== 0x04) {
    throw new Error('无效的 P-256 公钥格式');
  }
  const spki = Buffer.concat([P256_SPKI_PREFIX, raw65]);
  return createPublicKey({ key: spki, format: 'der', type: 'spki' });
}

function keyObjectToRawPublicKey(pubKey) {
  const spki = pubKey.export({ format: 'der', type: 'spki' });
  const raw = spki.subarray(spki.length - 65);
  if (raw.length !== 65 || raw[0] !== 0x04) {
    throw new Error('导出的公钥格式异常');
  }
  return raw;
}

function deriveAesKey(privateKey, peerPublicKey) {
  const shared = diffieHellman({ privateKey, publicKey: peerPublicKey });
  return Buffer.from(hkdfSync('sha256', shared, Buffer.alloc(0), E2EE_INFO, 32));
}

export function generateKeyPair() {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const pubRaw = keyObjectToRawPublicKey(publicKey);
  const privDer = privateKey.export({ format: 'der', type: 'pkcs8' });
  return {
    publicKey: toBase64Url(pubRaw),
    privateKey: toBase64Url(privDer),
  };
}

export function derivePublicKeyFromPrivate(privateKeyB64) {
  const priv = createPrivateKey({ key: fromBase64Url(privateKeyB64.trim()), format: 'der', type: 'pkcs8' });
  const pub = createPublicKey(priv);
  return toBase64Url(keyObjectToRawPublicKey(pub));
}

export function publicKeyFingerprint(publicKeyB64) {
  const raw = fromBase64Url(publicKeyB64.trim());
  const hex = createHash('sha256').update(raw).digest('hex').slice(0, 16).toUpperCase();
  return `${hex.slice(0, 4)}-${hex.slice(4, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}`;
}

export function encryptText(publicKeyB64, plaintext) {
  const recipientPub = rawPublicKeyToKeyObject(fromBase64Url(publicKeyB64.trim()));
  const eph = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const ephPubB64 = toBase64Url(keyObjectToRawPublicKey(eph.publicKey));
  const aesKey = deriveAesKey(eph.privateKey, recipientPub);
  const iv = randomBytes(12);
  const aad = Buffer.from(`${E2EE_PREFIX}${ephPubB64}`, 'utf8');
  const cipher = createCipheriv('aes-256-gcm', aesKey, iv);
  cipher.setAAD(aad);
  const ct = Buffer.concat([cipher.update(Buffer.from(plaintext, 'utf8')), cipher.final()]);
  const tag = cipher.getAuthTag();
  return `${E2EE_PREFIX}${ephPubB64}:${toBase64Url(iv)}:${toBase64Url(Buffer.concat([ct, tag]))}`;
}

export function decryptText(privateKeyB64, envelope) {
  if (!isValidEnvelope(envelope)) {
    throw new Error('无效的 E2EE 密文格式');
  }
  const match = envelope.match(E2EE_ENVELOPE_RE);
  if (!match) throw new Error('无效的 E2EE 密文格式');
  const [, ephPubB64, ivB64, payloadB64] = match;
  const recipientPriv = createPrivateKey({
    key: fromBase64Url(privateKeyB64.trim()),
    format: 'der',
    type: 'pkcs8',
  });
  const ephPub = rawPublicKeyToKeyObject(fromBase64Url(ephPubB64));
  const aesKey = deriveAesKey(recipientPriv, ephPub);
  const iv = fromBase64Url(ivB64);
  const payload = fromBase64Url(payloadB64);
  if (iv.length !== 12 || payload.length < 16) {
    throw new Error('E2EE 密文长度异常');
  }
  const ct = payload.subarray(0, payload.length - 16);
  const tag = payload.subarray(payload.length - 16);
  const aad = Buffer.from(`${E2EE_PREFIX}${ephPubB64}`, 'utf8');
  const decipher = createDecipheriv('aes-256-gcm', aesKey, iv);
  decipher.setAAD(aad);
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(ct), decipher.final()]).toString('utf8');
}
