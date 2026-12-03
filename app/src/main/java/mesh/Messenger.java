package mesh;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;

/**
 * Chat logic on top of Node: profiles, public room, end-to-end encrypted private messages, delivery receipts.
 * Announces, avatars and public messages are signed, so nobody can pose as someone else's name, photo or messages.
 */
public final class Messenger {
    public interface Sender { void send(byte[] recipient, byte[] payload); }
    public interface Listener {
        void onPeersChanged();
        /** msgId is null for public messages. from may be a placeholder named "unknown". */
        void onChat(Peer from, String text, boolean isPrivate, String msgId);
        void onDelivered(String msgId);
    }

    public static final class Peer {
        public final byte[] pub, hash;
        public final String fingerprint;
        public volatile String name;
        public volatile byte[] avatar;
        public volatile long lastSeen; // local clock, ms; 0 = never seen since restore
        volatile long nameTs, avatarTs;

        public Peer(byte[] pub, String name, byte[] avatar, long lastSeen) {
            this.pub = pub; this.hash = Crypto.hash4(pub); this.fingerprint = Crypto.fingerprint(pub);
            this.name = name; this.avatar = avatar; this.lastSeen = lastSeen;
        }
        @Override public String toString() { return name + " (" + fingerprint.substring(0, 9) + ")"; }
    }

    public static final int MAX_AVATAR = 3000;
    private static final byte ANNOUNCE = 1, PUBLIC = 2, PRIVATE = 3, AVATAR = 4;
    private static final int KIND_TEXT = 0, KIND_ACK = 1;

    private final Identity me;
    private final Sender sender;
    private final Listener listener;
    private final SecureRandom rnd = new SecureRandom();
    private volatile String name;
    private volatile byte[] avatar;
    private final Map<String, Peer> peers = new LinkedHashMap<String, Peer>();
    private final Set<String> seen = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 4096; }
    });

    public Messenger(Identity me, String name, byte[] avatar, Sender sender, Listener listener) {
        this.me = me; this.name = clean(name); this.avatar = avatar; this.sender = sender; this.listener = listener;
    }

    public synchronized List<Peer> peers() { return new ArrayList<Peer>(peers.values()); }
    public synchronized void restorePeers(Collection<Peer> saved) { for (Peer p : saved) peers.put(p.fingerprint, p); }

    // ---------- sending ----------

    public void announce() {
        byte[] p = signed(ANNOUNCE, "ann", name.getBytes(StandardCharsets.UTF_8));
        if (p != null) sender.send(Packet.BROADCAST, p);
    }

    public void announceAvatar() {
        byte[] a = avatar;
        if (a == null || a.length == 0 || a.length > MAX_AVATAR) return;
        byte[] p = signed(AVATAR, "avt", a);
        if (p != null) sender.send(Packet.BROADCAST, p);
    }

    public void setProfile(String newName, byte[] newAvatar) {
        boolean avatarChanged = !Arrays.equals(avatar, newAvatar);
        name = clean(newName); avatar = newAvatar;
        announce();
        if (avatarChanged) announceAvatar();
    }

    /** Public room: readable by everyone nearby, but signed so the sender can't be faked. */
    public void sendPublic(String text) {
        byte[] p = signed(PUBLIC, "pub", text.getBytes(StandardCharsets.UTF_8));
        if (p != null) sender.send(Packet.BROADCAST, p);
    }

    /** Returns the message id (for delivery ticks), or null if it couldn't be encrypted. */
    public String sendPrivate(Peer to, String text) {
        try {
            byte[] id = new byte[8]; rnd.nextBytes(id);
            sendSealed(to.pub, id, KIND_TEXT, text.getBytes(StandardCharsets.UTF_8));
            return hex(id);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    private void sendSealed(byte[] toPub, byte[] id, int kind, byte[] body) throws GeneralSecurityException {
        byte[] pt = Crypto.concat(id, new byte[]{(byte) kind}, body);
        byte[] sealed = Crypto.seal(me.priv, me.pub, toPub, pt);
        sender.send(Crypto.hash4(toPub), Crypto.concat(new byte[]{PRIVATE}, sealed));
    }

    // ---------- receiving ----------

    /** Feed this every packet Node delivers to us. */
    public void onPacket(Packet p) {
        byte[] b = p.payload;
        if (b.length == 0) return;
        switch (b[0]) {
            case ANNOUNCE: onAnnounce(b); break;
            case AVATAR: onAvatar(b); break;
            case PUBLIC: onPublic(b); break;
            case PRIVATE: onPrivate(p, b); break;
            default: break;
        }
    }

    private void onAnnounce(byte[] b) {
        Signed s = parseSigned(b, "ann");
        if (s == null || Arrays.equals(s.pub, me.pub)) return;
        String nm = clean(new String(s.body, StandardCharsets.UTF_8));
        boolean changed = false;
        synchronized (this) {
            String fp = Crypto.fingerprint(s.pub);
            Peer p = peers.get(fp);
            if (p == null) {
                p = new Peer(s.pub, nm, null, System.currentTimeMillis());
                p.nameTs = s.ts; peers.put(fp, p); changed = true;
            } else if (s.ts >= p.nameTs) { // older (replayed) announces are ignored
                if (s.ts > p.nameTs) p.lastSeen = System.currentTimeMillis();
                if (!p.name.equals(nm)) { p.name = nm; changed = true; }
                p.nameTs = s.ts;
            }
        }
        if (changed) listener.onPeersChanged();
    }

    private void onAvatar(byte[] b) {
        Signed s = parseSigned(b, "avt");
        if (s == null || s.body.length > MAX_AVATAR || Arrays.equals(s.pub, me.pub)) return;
        boolean changed = false;
        synchronized (this) {
            String fp = Crypto.fingerprint(s.pub);
            Peer p = peers.get(fp);
            if (p == null) { p = new Peer(s.pub, "unknown", null, System.currentTimeMillis()); peers.put(fp, p); }
            if (s.ts >= p.avatarTs && !Arrays.equals(p.avatar, s.body)) { p.avatar = s.body; p.avatarTs = s.ts; changed = true; }
        }
        if (changed) listener.onPeersChanged();
    }

    private void onPublic(byte[] b) {
        Signed s = parseSigned(b, "pub");
        if (s == null || Arrays.equals(s.pub, me.pub)) return;
        synchronized (this) { if (!seen.add("p" + hex(Arrays.copyOf(Crypto.sha256(b), 8)))) return; }
        Peer from = peerOrPlaceholder(s.pub);
        listener.onChat(from, new String(s.body, StandardCharsets.UTF_8), false, null);
    }

    private void onPrivate(Packet p, byte[] b) {
        if (!Arrays.equals(p.recipient, me.hash)) return;
        Crypto.Opened o = Crypto.open(me.priv, me.pub, Arrays.copyOfRange(b, 1, b.length));
        if (o == null || o.plaintext.length < 9) return; // not for us, tampered, or forged sender
        byte[] id = Arrays.copyOfRange(o.plaintext, 0, 8);
        int kind = o.plaintext[8];
        byte[] body = Arrays.copyOfRange(o.plaintext, 9, o.plaintext.length);
        synchronized (this) { if (!seen.add("m" + hex(id))) return; } // replayed copy
        if (kind == KIND_ACK) {
            if (body.length == 8) listener.onDelivered(hex(body));
        } else if (kind == KIND_TEXT) {
            listener.onChat(peerOrPlaceholder(o.senderPub), new String(body, StandardCharsets.UTF_8), true, hex(id));
            try {
                byte[] ackId = new byte[8]; rnd.nextBytes(ackId);
                sendSealed(o.senderPub, ackId, KIND_ACK, id);
            } catch (GeneralSecurityException ignored) { }
        }
    }

    /** Anyone with a valid signature/decryption becomes a known contact, named "unknown" until their announce arrives. */
    private synchronized Peer peerOrPlaceholder(byte[] pub) {
        String fp = Crypto.fingerprint(pub);
        Peer p = peers.get(fp);
        if (p == null) { p = new Peer(pub, "unknown", null, System.currentTimeMillis()); peers.put(fp, p); }
        return p;
    }

    // ---------- signed envelope: [type][pub 65][ts 4][sigLen 1][sig][body] ----------

    private byte[] signed(byte type, String label, byte[] body) {
        try {
            long ts = System.currentTimeMillis() / 1000;
            byte[] ts4 = {(byte) (ts >> 24), (byte) (ts >> 16), (byte) (ts >> 8), (byte) ts};
            byte[] sig = Crypto.sign(me.priv, Crypto.concat(label.getBytes(StandardCharsets.US_ASCII), me.pub, ts4, body));
            return Crypto.concat(new byte[]{type}, me.pub, ts4, new byte[]{(byte) sig.length}, sig, body);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    private static final class Signed { byte[] pub, body; long ts; }

    private static Signed parseSigned(byte[] b, String label) {
        int o = 1;
        if (b.length < o + Crypto.PUB_LEN + 5) return null;
        byte[] pub = Arrays.copyOfRange(b, o, o + Crypto.PUB_LEN); o += Crypto.PUB_LEN;
        byte[] ts4 = Arrays.copyOfRange(b, o, o + 4); o += 4;
        int sl = b[o++] & 0xFF;
        if (b.length < o + sl) return null;
        byte[] sig = Arrays.copyOfRange(b, o, o + sl); o += sl;
        byte[] body = Arrays.copyOfRange(b, o, b.length);
        if (!Crypto.verify(pub, Crypto.concat(label.getBytes(StandardCharsets.US_ASCII), pub, ts4, body), sig)) return null;
        Signed s = new Signed();
        s.pub = pub; s.body = body;
        s.ts = ((ts4[0] & 0xFFL) << 24) | ((ts4[1] & 0xFFL) << 16) | ((ts4[2] & 0xFFL) << 8) | (ts4[3] & 0xFFL);
        return s;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    private static String clean(String s) {
        StringBuilder out = new StringBuilder();
        for (char c : s.trim().toCharArray()) if (c >= 32 && c != 127 && out.length() < 24) out.append(c);
        return out.length() == 0 ? "unnamed" : out.toString();
    }
}
