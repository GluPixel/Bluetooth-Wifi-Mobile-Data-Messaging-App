package mesh;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.List;

/**
 * This phone's short-lived key pairs: one per 15-minute epoch, the last few kept so a message that
 * was sealed to an earlier one can still be opened. Nearby phones use these keys to start a
 * conversation before any long-term identity has been exchanged, which is what keeps the long-term
 * key off the air.
 */
public final class Ephemeral {
    public static final int KEEP = 5; // this epoch plus the previous hour

    public static final class Key {
        public final long epoch;
        public final byte[] pub;
        final PrivateKey priv;
        Key(long epoch, byte[] pub, PrivateKey priv) { this.epoch = epoch; this.pub = pub; this.priv = priv; }
    }

    private final List<Key> keys = new ArrayList<Key>();

    public Key current() { return current(System.currentTimeMillis()); }

    public Key current(long now) {
        long e = Crypto.epoch(now);
        synchronized (keys) {
            for (Key k : keys) if (k.epoch == e) return k;
            Key k = generate(e);
            keys.add(0, k);
            while (keys.size() > KEEP) keys.remove(keys.size() - 1);
            return k;
        }
    }

    /** Every key that can still open an incoming first-contact message, newest first. */
    public List<Key> all() {
        current(System.currentTimeMillis());
        synchronized (keys) { return new ArrayList<Key>(keys); }
    }

    private static Key generate(long epoch) {
        try {
            KeyPair kp = Crypto.newKeyPair();
            return new Key(epoch, Crypto.pubBytes(kp.getPublic()), kp.getPrivate());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}