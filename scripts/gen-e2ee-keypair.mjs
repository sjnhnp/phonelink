#!/usr/bin/env node
import { generateKeyPair, publicKeyFingerprint } from '../server/e2ee.js';

const { publicKey, privateKey } = generateKeyPair();
console.log('=== PhoneLink 端到端加密 (E2EE) 密钥对 ===');
console.log('算法: ECDH P-256 + HKDF-SHA256 + AES-256-GCM');
console.log(`公钥指纹: ${publicKeyFingerprint(publicKey)}`);
console.log('');
console.log('【公钥 - 填写到备用机托管 App 的「端到端加密公钥」】');
console.log(publicKey);
console.log('');
console.log('【私钥 - 仅导入主力机 Web / 客户端「设置 -> 端到端加密」，切勿放到云服务器】');
console.log(privateKey);
