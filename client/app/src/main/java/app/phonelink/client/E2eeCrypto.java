package app.phonelink.client;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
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
 * Pure Java / Android API 26+ E2EE decryption helper matching server/e2ee.js and src/lib/e2ee.ts.
 */
final class E2eeCrypto {
    static final String PREFIX = "PLE2EE1:";
    private static final byte[] HKDF_INFO = "phonelink-e2ee-v1".getBytes(StandardCharsets.UTF_8);
    private static final Pattern ENVELOPE_RE = Pattern.compile("^PLE2EE1:([A-Za-z0-9_-]{87}):([A-Za-z0-9_-]{16}):([A-Za-z0-9_-]{22,})$");
    private static final int MAX_ENVELOPE_LENGTH = 16384;

    private E2eeCrypto() {}

    static boolean isEncrypted(String body) {
        return body != null && body.startsWith(PREFIX);
    }

    static String decryptForNotification(String recipientPrivB64, String body) {
        if (!isEncrypted(body)) return body;
        if (recipientPrivB64 == null || recipientPrivB64.trim().isEmpty()) {
            return "收到一条端到端加密短信，请打开应用导入私钥后查看";
        }
        try {
            return decrypt(recipientPrivB64, body);
        } catch (Exception e) {
            return "收到一条端到端加密短信（当前私钥无法解密）";
        }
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
        byte[] iv = Base64.getUrlDecoder().decode(m.group(2));
        byte[] payload = Base64.getUrlDecoder().decode(m.group(3));
        if (iv.length != 12 || payload.length < 16) {
            throw new IllegalArgumentException("E2EE 密文长度异常");
        }
        PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(
            new PKCS8EncodedKeySpec(Base64.getUrlDecoder().decode(recipientPrivB64.trim()))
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

    private static PublicKey decodeRawPublicKey(String publicKeyB64) throws Exception {
        byte[] raw = Base64.getUrlDecoder().decode(publicKeyB64);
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
}
