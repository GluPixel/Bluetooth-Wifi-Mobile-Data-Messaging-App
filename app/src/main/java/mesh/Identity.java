package mesh;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;

/** This phone's long-term key pair. */
public final class Identity {
    public final PrivateKey priv;
    public final byte[] pub, hash;

    private Identity(PrivateKey priv, byte[] pub) { this.priv = priv; this.pub = pub; this.hash = Crypto.hash4(pub); }

    public static Identity generate() throws GeneralSecurityException {
        KeyPair kp = Crypto.newKeyPair();
        return new Identity(kp.getPrivate(), Crypto.pubBytes(kp.getPublic()));
    }
    public static Identity load(byte[] pkcs8, byte[] pub) throws GeneralSecurityException {
        return new Identity(Crypto.privFromBytes(pkcs8), pub);
    }
    public byte[] privBytes() { return priv.getEncoded(); }
    public String fingerprint() { return Crypto.fingerprint(pub); }
}
