import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { webcrypto } from 'node:crypto';
import {
  E2EE_PREFIX,
  decryptText,
  derivePublicKeyFromPrivate,
  encryptText,
  generateKeyPair,
  isEncryptedBody,
  isValidEnvelope,
  isValidPrivateKey,
  isValidPublicKey,
  publicKeyFingerprint,
} from '../server/e2ee.js';
import { validateRequest } from '../server/protocol.js';
import { createHostManager } from '../server/host-manager.js';

test('E2EE keygen, encrypt/decrypt roundtrip, unicode, empty, and long SMS', () => {
  const kp = generateKeyPair();
  assert.equal(isValidPublicKey(kp.publicKey), true);
  assert.equal(isValidPrivateKey(kp.privateKey), true);
  assert.equal(derivePublicKeyFromPrivate(kp.privateKey), kp.publicKey);
  assert.match(publicKeyFingerprint(kp.publicKey), /^[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}$/);

  const samples = [
    '',
    '123456',
    '【银行】您的验证码是 482910，5 分钟内有效。请勿泄露给他人！🔐',
    '长短信测试'.repeat(400),
  ];
  for (const plain of samples) {
    const env = encryptText(kp.publicKey, plain);
    assert.equal(isEncryptedBody(env), true);
    assert.equal(isValidEnvelope(env), true);
    assert.equal(decryptText(kp.privateKey, env), plain);
  }
});

test('E2EE rejects wrong key and tampered ciphertext/AAD', () => {
  const alice = generateKeyPair();
  const bob = generateKeyPair();
  const env = encryptText(alice.publicKey, 'Secret OTP: 998877');

  assert.throws(() => decryptText(bob.privateKey, env));

  const parts = env.split(':');
  const ctBuf = Buffer.from(parts[3], 'base64url');
  ctBuf[0] ^= 0xff;
  const tamperedCt = `${parts[0]}:${parts[1]}:${parts[2]}:${ctBuf.toString('base64url')}`;
  assert.throws(() => decryptText(alice.privateKey, tamperedCt));

  const ivBuf = Buffer.from(parts[2], 'base64url');
  ivBuf[0] ^= 0x01;
  const tamperedIv = `${parts[0]}:${parts[1]}:${ivBuf.toString('base64url')}:${parts[3]}`;
  assert.throws(() => decryptText(alice.privateKey, tamperedIv));
});

test('E2EE is byte-for-byte compatible with WebCrypto SubtleCrypto', async () => {
  const subtle = webcrypto.subtle;
  const kp = generateKeyPair();
  const env = encryptText(kp.publicKey, 'WebCrypto 兼容测试 654321');
  const [, ephPubB64, ivB64, payloadB64] = env.split(':');

  const privKey = await subtle.importKey(
    'pkcs8',
    Buffer.from(kp.privateKey, 'base64url'),
    { name: 'ECDH', namedCurve: 'P-256' },
    true,
    ['deriveBits']
  );
  const ephPub = await subtle.importKey(
    'raw',
    Buffer.from(ephPubB64, 'base64url'),
    { name: 'ECDH', namedCurve: 'P-256' },
    false,
    []
  );
  const shared = await subtle.deriveBits({ name: 'ECDH', public: ephPub }, privKey, 256);
  const hkdfKey = await subtle.importKey('raw', shared, 'HKDF', false, ['deriveKey']);
  const aesKey = await subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: new ArrayBuffer(0), info: Buffer.from('phonelink-e2ee-v1', 'utf8') },
    hkdfKey,
    { name: 'AES-GCM', length: 256 },
    false,
    ['decrypt']
  );
  const plainBuf = await subtle.decrypt(
    {
      name: 'AES-GCM',
      iv: Buffer.from(ivB64, 'base64url'),
      additionalData: Buffer.from(`${E2EE_PREFIX}${ephPubB64}`, 'utf8'),
      tagLength: 128,
    },
    aesKey,
    Buffer.from(payloadB64, 'base64url')
  );
  assert.equal(Buffer.from(plainBuf).toString('utf8'), 'WebCrypto 兼容测试 654321');
});

test('protocol.js allows valid PLE2EE1 envelopes over 2000 chars and rejects malformed ones', () => {
  const kp = generateKeyPair();
  const longPlain = '你好世界'.repeat(450); // 1800 chars, ~5400 UTF-8 bytes -> >7200 chars envelope
  const env = encryptText(kp.publicKey, longPlain);
  assert.ok(env.length > 2000);

  const req = validateRequest({
    id: 'send-e2ee-1',
    op: 'send',
    args: { number: '+8613800138000', body: env },
  });
  assert.equal(req.args.body, env);

  assert.throws(() =>
    validateRequest({
      id: 'send-e2ee-bad',
      op: 'send',
      args: { number: '+8613800138000', body: 'PLE2EE1:not-a-valid-envelope' },
    })
  );
});

test('host-manager preserves full PLE2EE1 ciphertext in sms alerts without 120-char truncation', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'phonelink-e2ee-'));
  const kp = generateKeyPair();
  const env = encryptText(kp.publicKey, 'Your verification code is 776655. Keep it safe!');
  assert.ok(env.length > 120);

  const events = [];
  let hooks;
  const manager = createHostManager(
    {
      hosts: [{ id: 'line-1', name: '备用机', token: 'a'.repeat(64) }],
      telephony: { stateDbPath: join(dir, 'state.db'), requestTimeoutMs: 5000, offlineNoticeDelayMs: 60000 },
    },
    {
      broadcast: msg => events.push(msg),
      enableWebRtc: false,
      transportFactory: (_cfg, h) => {
        hooks = h;
        return {
          attach() {},
          available: () => true,
          webrtcState: () => ({ phase: 'disconnected', rtpPackets: 0, decodedFrames: 0 }),
          sendPcm: () => false,
          async request(_hostId, op) {
            if (op === 'status') {
              return {
                call: { state: 'idle', number: '', at: Date.now(), subscriptionId: null },
                subscriptions: [],
                highestSmsId: 1,
                e2eePublicKey: kp.publicKey,
                e2eeClientEnabled: true,
              };
            }
            return { messages: [], nextId: 0 };
          },
          close() {},
        };
      },
    }
  );

  try {
    hooks.onEvent('line-1', {
      event: 'sms',
      data: { id: 101, number: '10086', body: env, date: Date.now(), type: 1, subscriptionId: 1 },
    });
    const alert = events.find(e => e.t === 'alert' && e.kind === 'sms');
    assert.ok(alert, 'expected sms alert');
    assert.equal(alert.body, env);
    assert.equal(decryptText(kp.privateKey, alert.body), 'Your verification code is 776655. Keep it safe!');

    const list = manager.listSms('line-1', { limit: 10 });
    assert.equal(list.messages[0].body, env);
  } finally {
    await manager.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
