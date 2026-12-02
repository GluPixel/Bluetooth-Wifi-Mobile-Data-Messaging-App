package mesh;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;

/** Chat logic on top of Node: who's nearby, public messages, and end-to-end encrypted private messages. */
public final class Messenger {
    public interface Sender { void send(byte[] recipient, byte[] payload); }
    public interface Listener {
        void onPeersChanged();
        /** from is null when the sender isn't known (public message from someone whose announce we missed). */
        void onChat(Peer from, String text, boolean isPrivate);
    }

    public static final class Peer {
        public final byte[] pub, hash;
        public final String name, fingerprint;
        public volatile byte[] avatar;
        Peer(byte[] pub, String name, String fingerprint) {
            this.pub = pub; this.hash = Crypto.hash4(pub); this.name = name; this.fingerprint = fingerprint;
        }
        @Override public String toString() { return name + " (" + fingerprint.substring(0, 9) + ")"; }
    }

    private static final byte ANNOUNCE = 1, PUBLIC = 2, PRIVATE = 3, AVATAR = 4;
    private final Identity me;
    private volatile String name;
    private volatile byte[] avatar;
    private final Sender sender;
    private final Listener listener;
    private final SecureRandom rnd = new SecureRandom();
    private final Map<String, Peer> peers = new LinkedHashMap<String, Peer>();
    private final Set<String> seenMsgIds = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 4096; }
    });

    public Messenger(Identity me, String name, Sender sender, Listener listener) {
        this.me = me; this.name = clean(name); this.sender = sender; this.listener = listener;
    }

    public synchronized List<Peer> peers() { return new ArrayList<Peer>(peers.values()); }

    /** Update the advertised device name without changing this device's cryptographic identity. */
    public void setName(String value) { this.name = clean(value); announce(); }
    public void setAvatar(byte[] value) {
        this.avatar = value == null || value.length > 3000 ? null : Arrays.copyOf(value, value.length);
        sendAvatar();
    }
    public void sendAvatar() {
        byte[] image = avatar;
        if (image != null && image.length > 0) sender.send(Packet.BROADCAST, Crypto.concat(new byte[]{AVATAR}, Crypto.tag8(me.pub), image));
    }

    /** Tell everyone nearby who we are. Names are self-claimed; the fingerprint is the real identity. */
    public void announce() {
        byte[] nm = name.getBytes(StandardCharsets.UTF_8);
        byte[] payload = Crypto.concat(new byte[]{ANNOUNCE}, me.pub, nm);
        sender.send(Packet.BROADCAST, payload);
    }

    /** Public messages are readable by everyone and NOT authenticated: anyone could fake the sender. */
    public boolean sendPublic(String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length > 3800) return false; // keep a message within the bounded BLE fragmentation limit
        sender.send(Packet.BROADCAST, Crypto.concat(new byte[]{PUBLIC}, Crypto.tag8(me.pub), body));
        return true;
    }

    public boolean sendPrivate(Peer to, String text) {
        if (text.getBytes(StandardCharsets.UTF_8).length > 3800) return false;
        try {
            byte[] id = new byte[8]; rnd.nextBytes(id);
            byte[] pt = Crypto.concat(id, text.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = Crypto.seal(me.priv, me.pub, to.pub, pt);
            sender.send(to.hash, Crypto.concat(new byte[]{PRIVATE}, sealed));
            return true;
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /** Feed this every packet Node delivers to us. */
    public void onPacket(Packet p) {
        byte[] b = p.payload;
        if (b.length == 0) return;
        switch (b[0]) {
            case ANNOUNCE: onAnnounce(b); break;
            case PUBLIC: onPublic(b); break;
            case PRIVATE: onPrivate(p, b); break;
            case AVATAR: onAvatar(b); break;
            default: break;
        }
    }

    private void onAnnounce(byte[] b) {
        if (b.length < 1 + Crypto.PUB_LEN) return;
        byte[] pub = Arrays.copyOfRange(b, 1, 1 + Crypto.PUB_LEN);
        if (Arrays.equals(pub, me.pub)) return;
        try { Crypto.pubFromBytes(pub); } catch (GeneralSecurityException e) { return; }
        String nm = clean(new String(b, 1 + Crypto.PUB_LEN, b.length - 1 - Crypto.PUB_LEN, StandardCharsets.UTF_8));
        String fp = Crypto.fingerprint(pub);
        boolean changed;
        synchronized (this) {
            Peer old = peers.get(fp);
            changed = old == null || !old.name.equals(nm);
            if (changed) peers.put(fp, new Peer(pub, nm, fp));
        }
        if (changed) listener.onPeersChanged();
    }

    private void onAvatar(byte[] b) {
        if (b.length < 11 || b.length > 3009 || (b[9] & 0xFF) != 0xFF || (b[10] & 0xFF) != 0xD8) return;
        String fp = Crypto.format8(Arrays.copyOfRange(b, 1, 9));
        synchronized (this) {
            for (Peer peer : peers.values()) if (peer.fingerprint.equals(fp)) {
                peer.avatar = Arrays.copyOfRange(b, 9, b.length);
                listener.onPeersChanged();
                return;
            }
        }
    }

    private void onPublic(byte[] b) {
        if (b.length < 9) return;
        String fp = Crypto.format8(Arrays.copyOfRange(b, 1, 9));
        Peer from; synchronized (this) { from = peers.get(fp); }
        listener.onChat(from, new String(b, 9, b.length - 9, StandardCharsets.UTF_8), false);
    }

    private void onPrivate(Packet p, byte[] b) {
        if (!Arrays.equals(p.recipient, me.hash)) return;
        Crypto.Opened o = Crypto.open(me.priv, me.pub, Arrays.copyOfRange(b, 1, b.length));
        if (o == null || o.plaintext.length < 8) return; // not for us, tampered, or forged sender
        StringBuilder id = new StringBuilder();
        for (int i = 0; i < 8; i++) id.append(String.format("%02x", o.plaintext[i]));
        Peer from;
        synchronized (this) {
            if (!seenMsgIds.add(id.toString())) return; // replayed copy of a message we already showed
            from = peers.get(Crypto.fingerprint(o.senderPub));
        }
        if (from == null) from = new Peer(o.senderPub, "unknown", Crypto.fingerprint(o.senderPub));
        listener.onChat(from, new String(o.plaintext, 8, o.plaintext.length - 8, StandardCharsets.UTF_8), true);
    }

    private static String clean(String s) {
        StringBuilder out = new StringBuilder();
        for (char c : s.toCharArray()) if (c >= 32 && c != 127 && out.length() < 24) out.append(c);
        return out.length() == 0 ? "unnamed" : out.toString();
    }
}
