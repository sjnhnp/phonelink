package app.phonelink.host;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java / Android API 26+ E2EE helper matching server/e2ee.js and src/lib/e2ee.ts.
 * Wire format: PLE2EE1:<ephPub65_b64url>:<iv12_b64url>:<ciphertext_and_tag_b64url>
 * Algorithm:   ECDH P-256 (secp256r1) + HKDF-SHA256 + AES-256-GCM (128-bit tag, AAD = "PLE2EE1:<ephPub65_b64url>")
 */
final class E2eeCrypto {
    static final String PREFIX = "PLE2EE1:";
    private static final byte[] HKDF_INFO = "phonelink-e2ee-v1".getBytes(StandardCharsets.UTF_8);
    private static final Pattern ENVELOPE_RE = Pattern.compile("^PLE2EE1:([A-Za-z0-9_-]{87}):([A-Za-z0-9_-]{16}):([A-Za-z0-9_-]{22,})$");
    private static final Pattern PUBKEY_RE = Pattern.compile("^[A-Za-z0-9_-]{87}$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_ENVELOPE_LENGTH = 16384;

    private E2eeCrypto() {}

    static boolean isEncrypted(String body) {
        return body != null && body.startsWith(PREFIX);
    }

    static boolean isValidPublicKey(String publicKeyB64) {
        if (publicKeyB64 == null) return false;
        String trimmed = publicKeyB64.trim();
        if (!PUBKEY_RE.matcher(trimmed).matches()) return false;
        try {
            byte[] raw = b64UrlDecode(trimmed);
            return raw.length == 65 && raw[0] == 0x04;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String[] generateKeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = kpg.generateKeyPair();
        String pub = b64UrlEncode(encodeUncompressedPoint((ECPublicKey) pair.getPublic()));
        String priv = b64UrlEncode(pair.getPrivate().getEncoded());
        return new String[] { pub, priv };
    }

    static String fingerprint(String publicKeyB64) {
        try {
            if (!isValidPublicKey(publicKeyB64)) return "";
            byte[] raw = b64UrlDecode(publicKeyB64.trim());
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw);
            StringBuilder sb = new StringBuilder(19);
            for (int i = 0; i < 8; i++) {
                if (i == 2 || i == 4 || i == 6) sb.append('-');
                sb.append(String.format("%02X", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static String encrypt(String recipientPubB64, String plaintext) throws Exception {
        PublicKey recipientPub = decodeRawPublicKey(recipientPubB64.trim());
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair eph = kpg.generateKeyPair();
        String ephPubB64 = b64UrlEncode(encodeUncompressedPoint((ECPublicKey) eph.getPublic()));
        byte[] aesKey = deriveAesKey(eph.getPrivate(), recipientPub);
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        byte[] aad = (PREFIX + ephPubB64).getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(aad);
        byte[] ctAndTag = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        return PREFIX + ephPubB64 + ":" + b64UrlEncode(iv) + ":" + b64UrlEncode(ctAndTag);
    }

    static String decrypt(String recipientPrivB64, String envelope) throws Exception {
        if (envelope == null || envelope.length() > MAX_ENVELOPE_LENGTH) {
            throw new IllegalArgumentException("无效的 E2EE 密文格式");
        }
        Matcher m = ENVELOPE_RE.matcher(envelope);
        if (!m.matches()) {
            throw new IllegalArgumentException("无效的 E2EE 密文格式");
        }
        String ephPubB64 = m.group(1);
        byte[] iv = b64UrlDecode(m.group(2));
        byte[] payload = b64UrlDecode(m.group(3));
        if (iv.length != 12 || payload.length < 16) {
            throw new IllegalArgumentException("E2EE 密文长度异常");
        }
        PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(
            new PKCS8EncodedKeySpec(b64UrlDecode(recipientPrivB64.trim()))
        );
        PublicKey ephPub = decodeRawPublicKey(ephPubB64);
        byte[] aesKey = deriveAesKey(priv, ephPub);
        byte[] aad = (PREFIX + ephPubB64).getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(aad);
        byte[] plain = cipher.doFinal(payload);
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static byte[] deriveAesKey(PrivateKey priv, PublicKey peerPub) throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(priv);
        ka.doPhase(peerPub, true);
        byte[] shared = ka.generateSecret();
        return hkdfSha256(shared, HKDF_INFO, 32);
    }

    private static byte[] hkdfSha256(byte[] ikm, byte[] info, int length) throws Exception {
        // RFC 5869: empty salt => HashLen (32) zero bytes
        byte[] zeroSalt = new byte[32];
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(zeroSalt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);

        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        byte[] okm = mac.doFinal();
        return Arrays.copyOf(okm, length);
    }

    private static byte[] encodeUncompressedPoint(ECPublicKey key) {
        ECPoint w = key.getW();
        byte[] out = new byte[65];
        out[0] = 0x04;
        copyFixed32(w.getAffineX(), out, 1);
        copyFixed32(w.getAffineY(), out, 33);
        return out;
    }

    private static void copyFixed32(BigInteger value, byte[] dest, int offset) {
        byte[] raw = value.toByteArray();
        if (raw.length == 32) {
            System.arraycopy(raw, 0, dest, offset, 32);
        } else if (raw.length > 32) {
            System.arraycopy(raw, raw.length - 32, dest, offset, 32);
        } else {
            System.arraycopy(raw, 0, dest, offset + (32 - raw.length), raw.length);
        }
    }

    private static PublicKey decodeRawPublicKey(String publicKeyB64) throws Exception {
        byte[] raw = b64UrlDecode(publicKeyB64);
        if (raw.length != 65 || raw[0] != 0x04) {
            throw new IllegalArgumentException("无效的 P-256 公钥格式");
        }
        byte[] x = Arrays.copyOfRange(raw, 1, 33);
        byte[] y = Arrays.copyOfRange(raw, 33, 65);
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
        ECPoint point = new ECPoint(new BigInteger(1, x), new BigInteger(1, y));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
    }

    private static String b64UrlEncode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] b64UrlDecode(String text) {
        return Base64.getUrlDecoder().decode(text);
    }
}
