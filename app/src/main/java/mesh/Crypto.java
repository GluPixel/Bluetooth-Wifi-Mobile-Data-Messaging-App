package mesh;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/**
 * Standard JDK/Android primitives only (P-256 ECDH, HKDF-SHA256, AES-256-GCM), so it works on Android 8+.
 * This composition is hand-built and NOT independently audited. Have it reviewed before real-world use.
 */
public final class Crypto {
    public static final int PUB_LEN = 65; // uncompressed P-256 point
    /** Routing ids and discovery tags rotate on this clock: 15 minutes. */
    public static final long EPOCH_MS = 15L * 60L * 1000L;
    private static final SecureRandom RND = new SecureRandom();
    private static final byte[] SPKI_PREFIX = {
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01,
        0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00 };

    public static final class Opened {
        public final byte[] senderPub, plaintext;
        Opened(byte[] s, byte[] p) { senderPub = s; plaintext = p; }
    }

    public static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }
    public static byte[] pubBytes(PublicKey k) {
        byte[] e = k.getEncoded();
        return Arrays.copyOfRange(e, e.length - PUB_LEN, e.length);
    }
    public static PublicKey pubFromBytes(byte[] raw) throws GeneralSecurityException {
        if (raw.length != PUB_LEN || raw[0] != 4) throw new InvalidKeyException("bad public key");
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(concat(SPKI_PREFIX, raw)));
    }
    public static PrivateKey privFromBytes(byte[] pkcs8) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    /** First 4 bytes of SHA-256(pub). Older builds route on this; it never rotates, so it is only kept for them. */
    public static byte[] hash4(byte[] pub) { return Arrays.copyOf(sha256(pub), 4); }
    public static byte[] tag8(byte[] pub) { return Arrays.copyOf(sha256(pub), 8); }
    public static String fingerprint(byte[] pub) { return format8(tag8(pub)); }
    public static String format8(byte[] t) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i > 0 && i % 2 == 0) s.append('-');
            s.append(String.format("%02x", t[i]));
        }
        return s.toString();
    }

    public static long epoch(long ms) { return Math.floorDiv(ms, EPOCH_MS); }

    private static byte[] epochKey(String label, byte[] pub, long epoch) {
        ByteBuffer b = ByteBuffer.allocate(label.length() + 8 + pub.length);
        b.put(label.getBytes(StandardCharsets.UTF_8));
        b.putLong(epoch);
        b.put(pub);
        return sha256(b.array());
    }

    /** 4-byte routing id for this recipient during this epoch. Different every 15 minutes. */
    public static byte[] routeId(byte[] pub, long epoch) { return Arrays.copyOf(epochKey("mc-route", pub, epoch), 4); }

    /**
     * 8-byte pseudonym for this epoch. Only someone who already holds the long-term key can compute
     * it, so a contact can recognise an announce while everyone else sees a value that changes.
     */
    public static byte[] epochTag(byte[] pub, long epoch) { return Arrays.copyOf(epochKey("mc-tag", pub, epoch), 8); }

    /** Encrypts for recipientPub. Relays see only the 4-byte routing id and ciphertext. */
    public static byte[] seal(PrivateKey senderPriv, byte[] senderPub, byte[] recipPub, byte[] plaintext)
            throws GeneralSecurityException {
        KeyPair eph = newKeyPair();
        byte[] ephPub = pubBytes(eph.getPublic());
        PublicKey rp = pubFromBytes(recipPub);
        byte[] k1 = hkdf(ecdh(eph.getPrivate(), rp), concat("mc1".getBytes(), ephPub, recipPub));
        byte[] k2 = hkdf(ecdh(senderPriv, rp), concat("mc2".getBytes(), senderPub, recipPub));
        byte[] inner = gcmEncrypt(k2, ephPub, plaintext);          // proves who sent it
        byte[] outer = gcmEncrypt(k1, recipPub, concat(senderPub, inner)); // hides sender from relays
        return concat(ephPub, outer);
    }

    /** Returns null for anything that is not a valid message to us (wrong key, tampered, forged sender). */
    public static Opened open(PrivateKey recipPriv, byte[] recipPub, byte[] data) {
        try {
            if (data.length < PUB_LEN + 12 + 16 + PUB_LEN + 12 + 16) return null;
            byte[] ephPub = Arrays.copyOfRange(data, 0, PUB_LEN);
            byte[] k1 = hkdf(ecdh(recipPriv, pubFromBytes(ephPub)), concat("mc1".getBytes(), ephPub, recipPub));
            byte[] mid = gcmDecrypt(k1, recipPub, Arrays.copyOfRange(data, PUB_LEN, data.length));
            byte[] senderPub = Arrays.copyOfRange(mid, 0, PUB_LEN);
            byte[] k2 = hkdf(ecdh(recipPriv, pubFromBytes(senderPub)), concat("mc2".getBytes(), senderPub, recipPub));
            byte[] pt = gcmDecrypt(k2, ephPub, Arrays.copyOfRange(mid, PUB_LEN, mid.length));
            return new Opened(senderPub, pt);
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    public static byte[] sign(PrivateKey k, byte[] data) throws GeneralSecurityException {
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(k); s.update(data);
        return s.sign();
    }
    public static boolean verify(byte[] pub, byte[] data, byte[] sig) {
        try {
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(pubFromBytes(pub)); s.update(data);
            return s.verify(sig);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    static byte[] sha256(byte[] b) {
        try { return MessageDigest.getInstance("SHA-256").digest(b); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static byte[] ecdh(PrivateKey priv, PublicKey pub) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(priv); ka.doPhase(pub, true);
        return ka.generateSecret();
    }
    private static byte[] hkdf(byte[] ikm, byte[] info) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info); mac.update((byte) 1);
        return mac.doFinal();
    }
    private static byte[] gcmEncrypt(byte[] key, byte[] aad, byte[] pt) throws GeneralSecurityException {
        byte[] nonce = new byte[12]; RND.nextBytes(nonce);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        return concat(nonce, c.doFinal(pt));
    }
    private static byte[] gcmDecrypt(byte[] key, byte[] aad, byte[] data) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, Arrays.copyOf(data, 12)));
        c.updateAAD(aad);
        return c.doFinal(data, 12, data.length - 12);
    }
    public static byte[] concat(byte[]... parts) {
        int n = 0; for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n]; int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }
}