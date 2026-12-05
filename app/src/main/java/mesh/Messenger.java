package mesh;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Signed announcements, ECDH-sealed private chats, arrival receipts, reply metadata, emoji reactions
 * and short-lived typing signals over mesh packets.
 *
 * Discovery is anonymous. An announce carries a key that changes every 15 minutes plus a tag that
 * only a contact who already holds the long-term key can compute, so no public key and no nickname
 * goes out in cleartext. A phone that is not a contact yet is reached by sealing the first message
 * to its short-lived key: that message carries the sender's long-term key inside the ciphertext,
 * and the answer tells the sender which identity they are talking to. Identities are pinned by
 * comparing safety numbers in person.
 *
 * Older builds put the long-term key and the nickname in the clear and route on a static id. They
 * are still understood, and are flagged on the peer so replies to them use the old format.
 */
public final class Messenger {
    public static final class Peer {
        public final byte[] pub;
        public final String fingerprint;
        public String name;
        public byte[] avatar;
        public long lastSeen;
        /** True while only a 15-minute key is known: this "pub" is not an identity yet. */
        public boolean provisional;
        /** Epoch of the short-lived key, for provisional peers. */
        public long ephEpoch;
        /** Speaks the older protocol (static routing id, key and nickname in cleartext). */
        public boolean legacy;
        /** Link the last packet from this peer arrived on; not stored. */
        public String via;
        /** True when that last packet came straight from the peer, not through a relay. */
        public boolean viaDirect;
        /** When this phone last sent its profile to this peer; not stored. */
        public long profileSentAt;

        public Peer(byte[] pub, String name, byte[] avatar, long lastSeen) {
            this.pub = pub;
            this.fingerprint = Crypto.fingerprint(pub);
            this.name = (name == null || name.isBlank()) ? "unknown" : name;
            this.avatar = avatar;
            this.lastSeen = lastSeen;
        }
    }

    public interface Sender {
        /** Sends one mesh payload. Returns the packet id, or null if nothing went out. */
        String send(byte[] recipient, byte[] payload);

        /** Typing: one hop, never stored. Falls back to a normal send if unsupported. */
        default void sendEphemeral(byte[] recipient, byte[] payload) { send(recipient, payload); }

        /** A verified packet from this key just arrived straight from that link. */
        default void directLink(byte[] pub, String link) {}
    }

    public interface Listener {
        void onPeersChanged();
        void onChat(Peer from, String text, boolean isPrivate, String msgId);
        void onDelivered(String msgId);

        default void onReply(Peer from, String text, boolean isPrivate, String msgId,
                             String replyToId, String replyToAuthor, String replyToText) {
            onChat(from, text, isPrivate, msgId);
        }

        default void onReaction(Peer from, String targetMsgId, String emoji, boolean isPrivate) {}

        /** Ephemeral typing signal. preview is empty when the sender is in masked mode. */
        default void onTyping(Peer from, boolean typing, String preview) {}

        /** A first-contact message was answered: that short-lived key now belongs to this contact. */
        default void onPaired(String provisionalFp, Peer contact) {}

        /**
         * One chunk of a voice note or video clip. Media arrives as several sealed chunks; the app
         * reassembles them by mediaId and only then writes a message row. index is 0-based.
         */
        default void onMedia(Peer from, String mediaId, int mediaKind, int durationMs,
                             int total, int index, String mime, byte[] data, String msgId) {}
    }

    private static final byte T_ANNOUNCE = 1;
    private static final byte T_PUBLIC = 2;
    private static final byte T_PRIVATE = 3;
    private static final byte T_DELIVERED = 4;
    private static final byte T_AVATAR = 5;
    private static final byte T_REACTION = 6;

    private static final byte KIND_TEXT = 1;
    private static final byte KIND_REPLY = 2;
    private static final byte KIND_REACTION = 3;
    private static final byte KIND_TYPING = 4;
    private static final byte KIND_HELLO_ACK = 5;
    private static final byte KIND_PROFILE = 6;
    private static final byte KIND_HELLO = 7;
    /** Voice/video chunk. Private only: media is never flooded to the public room. */
    private static final byte KIND_MEDIA = 8;
    public static final int MEDIA_VOICE = 1, MEDIA_VIDEO = 2, MEDIA_GIF = 3;
    /** Largest media chunk carried in one sealed inner message. */
    public static final int MEDIA_CHUNK = 800;

    /** Version byte of the signed envelope that keeps keys and names off the air. */
    private static final byte VER = 2;

    private static final int RCPT_LEN = Packet.RCPT_LEN;
    private static final int MAX_BODY = 900;
    private static final int MAX_PROFILE = 9_000;
    private static final int MAX_AVATAR = 12_000;
    private static final int MAX_SEEN = 2048;
    private static final long MAX_SKEW_MS = 10 * 60_000L;
    private static final long PROVISIONAL_TTL_MS = 30 * 60_000L;
    private static final long PROFILE_EVERY_MS = 5 * 60_000L;

    private final Routes routes;
    private final Identity id;
    private final Ephemeral eph;
    private String name;
    private byte[] avatar;
    private final Sender sender;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final Map<String, Peer> peers = new LinkedHashMap<>();
    // Relay count per delivered message, so the UI can say "direct" or "N relays" (never a read state).
    private final Map<String, Integer> hops = new LinkedHashMap<String, Integer>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > 512;
        }
    };
    // message id <-> mesh packet id, so "carried by N couriers" can be shown per message.
    private final Map<String, String> packetOfMsg = new LinkedHashMap<String, String>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 512;
        }
    };
    private final Map<String, String> msgOfPacket = new LinkedHashMap<String, String>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 512;
        }
    };
    // Typing signals have their own short memory and are never stored with messages.
    private final Set<String> ephSeen = new LinkedHashSet<String>() {
        @Override
        public boolean add(String s) {
            boolean fresh = super.add(s);
            if (size() > 256) { Iterator<String> it = iterator(); if (it.hasNext()) { it.next(); it.remove(); } }
            return fresh;
        }
    };
    private int lastTtl = Node.DEFAULT_TTL;
    private final Map<String, Long> seenIds = new LinkedHashMap<>(MAX_SEEN, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_SEEN;
        }
    };
    private boolean legacyVisible;

    public Messenger(Routes routes, String name, byte[] avatar, Sender sender, Listener listener) {
        this.routes = routes;
        this.id = routes.identity();
        this.eph = routes.ephemeral();
        this.name = (name == null || name.isBlank()) ? "anon" : name;
        this.avatar = avatar;
        this.sender = sender;
        this.listener = listener;
    }

    public synchronized void setProfile(String newName, byte[] newAvatar) {
        if (newName != null && !newName.isBlank()) this.name = newName.trim();
        this.avatar = newAvatar;
        announce();
        long now = System.currentTimeMillis();
        for (Peer p : peers.values()) {
            if (!p.provisional && p.viaDirect && now - p.lastSeen < 180_000L) sendProfile(p);
        }
    }

    /** Off by default. When on, older builds can see this phone, at the cost of a key on the air. */
    public synchronized void setLegacyVisible(boolean v) { legacyVisible = v; }

    public synchronized List<Peer> peers() {
        List<Peer> list = new ArrayList<>(peers.values());
        list.sort(Comparator.comparingLong((Peer p) -> p.lastSeen).reversed());
        return list;
    }

    public synchronized void restorePeers(List<Peer> saved) {
        if (saved == null) return;
        boolean changed = false;
        for (Peer p : saved) {
            if (p == null || p.pub == null || p.pub.length != Crypto.PUB_LEN) continue;
            if (Arrays.equals(p.pub, id.pub)) continue;
            Peer cur = peers.get(p.fingerprint);
            if (cur == null) {
                peers.put(p.fingerprint, new Peer(p.pub.clone(), p.name, p.avatar, p.lastSeen));
                changed = true;
            } else {
                if (p.lastSeen > cur.lastSeen) {
                    cur.lastSeen = p.lastSeen;
                    changed = true;
                }
                if ((cur.name == null || cur.name.equals("unknown")) && p.name != null && !p.name.isBlank()) {
                    cur.name = p.name;
                    changed = true;
                }
                if (cur.avatar == null && p.avatar != null) {
                    cur.avatar = p.avatar.clone();
                    changed = true;
                }
            }
        }
        if (changed && listener != null) listener.onPeersChanged();
    }

    public synchronized void announce() {
        pruneProvisional(System.currentTimeMillis());
        long now = System.currentTimeMillis();
        sendSigned(signedV2(T_ANNOUNCE, eph.current(now), now, new byte[0]));
        if (legacyVisible) announceLegacy();
    }

    public void sendPublic(String text) {
        sendPublicReply(text, "", "", "");
    }

    public synchronized void sendPublicReply(String text, String replyToId, String replyToAuthor, String replyToText) {
        if (text == null || text.isBlank()) return;
        byte[] bodyBytes = encodePublicBody(text.trim(), replyToId, replyToAuthor, replyToText);
        if (bodyBytes.length > MAX_BODY) return;
        long now = System.currentTimeMillis();
        sendSigned(signedV2(T_PUBLIC, eph.current(now), now, bodyBytes));
        if (legacyVisible) sendSigned(signedV1(T_PUBLIC, now, bodyBytes));
    }

    public String sendPrivate(Peer to, String text) {
        return sendPrivateReply(to, text, "", "", "");
    }

    public synchronized String sendPrivateReply(Peer to, String text, String replyToId, String replyToAuthor, String replyToText) {
        return sendPrivateReply(to, text, replyToId, replyToAuthor, replyToText, null);
    }

    /**
     * Seals a private message for a peer. Returns the message id, or null if nothing went out.
     * fixedMid reuses a message id, so a queued first-contact message that is sent again cannot
     * arrive twice.
     */
    public synchronized String sendPrivateReply(Peer to, String text, String replyToId, String replyToAuthor,
                                                String replyToText, String fixedMid) {
        if (to == null || to.pub == null || text == null || text.isBlank()) return null;
        byte[] midBytes = midBytes(fixedMid);
        if (midBytes == null) return null;
        String msgId = hex(midBytes);
        byte[] inner = to.provisional
                ? encodeHello(midBytes, text.trim(), replyToId, replyToAuthor, replyToText)
                : encodeInnerPayload(midBytes, text.trim(), replyToId, replyToAuthor, replyToText);
        if (inner.length > (to.provisional ? MAX_PROFILE : MAX_BODY)) return null;
        String pid = sealAndSend(to, inner);
        if (pid == null) return null;
        packetOfMsg.put(msgId, pid);
        msgOfPacket.put(pid, msgId);
        return msgId;
    }

    public String newMessageId() {
        byte[] b = new byte[8];
        rng.nextBytes(b);
        return hex(b);
    }

    /**
     * Seals one chunk of a voice note or video clip for a peer. Every chunk is its own mesh bundle,
     * so a lost frame is retried by the relay layer like any other message. The last chunk's id is
     * the one that earns the arrival tick.
     */
    public synchronized String sendMediaChunk(Peer to, byte[] mediaId, int mediaKind, int durationMs,
                                              int total, int index, String mime, byte[] data) {
        if (to == null || to.pub == null || to.provisional) return null;
        if (mediaId == null || mediaId.length != 8 || data == null) return null;
        if (mediaKind < MEDIA_VOICE || mediaKind > MEDIA_GIF || total < 1 || total > 8192
                || index < 0 || index >= total) return null;
        byte[] mid = new byte[8];
        rng.nextBytes(mid);
        byte[] mb = (mime == null ? "" : mime).getBytes(StandardCharsets.US_ASCII);
        if (mb.length > 24) mb = Arrays.copyOf(mb, 24);
        ByteBuffer inner = ByteBuffer.allocate(8 + 1 + 8 + 1 + 4 + 2 + 2 + 1 + mb.length + data.length);
        inner.put(mid);
        inner.put(KIND_MEDIA);
        inner.put(mediaId);
        inner.put((byte) mediaKind);
        inner.putInt(durationMs);
        inner.putShort((short) total);
        inner.putShort((short) index);
        inner.put((byte) mb.length);
        inner.put(mb);
        inner.put(data);
        String pid = sealAndSend(to, inner.array());
        if (pid == null) return null;
        String msgId = hex(mid);
        packetOfMsg.put(msgId, pid);
        msgOfPacket.put(pid, msgId);
        if (index == total - 1) hops.put(hex(mediaId), relayCount());
        return msgId;
    }

    public synchronized String midForPacket(String packetId) {
        return packetId == null ? null : msgOfPacket.get(packetId);
    }

    public synchronized String packetFor(String msgId) {
        return msgId == null ? null : packetOfMsg.get(msgId);
    }

    /**
     * Ephemeral typing signal. Sent one hop and never stored, so it is not replayed to a peer that
     * reconnects later. preview must be empty unless the sender opted into live typing text.
     */
    public synchronized boolean sendTyping(Peer to, boolean typing, String preview) {
        if (to == null || to.pub == null || to.provisional) return false;
        byte[] midBytes = new byte[8];
        rng.nextBytes(midBytes);
        byte[] pb = (preview == null ? "" : preview).getBytes(StandardCharsets.UTF_8);
        if (pb.length > 80) pb = Arrays.copyOf(pb, 80);
        ByteBuffer inner = ByteBuffer.allocate(8 + 1 + 1 + 2 + pb.length);
        inner.put(midBytes);
        inner.put(KIND_TYPING);
        inner.put((byte) (typing ? 1 : 0));
        inner.putShort((short) pb.length);
        inner.put(pb);
        try {
            byte[] sealed = Crypto.seal(id.priv, id.pub, to.pub, inner.array());
            byte[] toHash = routeFor(to);
            ByteBuffer out = ByteBuffer.allocate(1 + RCPT_LEN + 2 + sealed.length);
            out.put(T_PRIVATE);
            out.put(toHash);
            out.putShort((short) sealed.length);
            out.put(sealed);
            sender.sendEphemeral(toHash, out.array());
            return true;
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /** Relay count for a delivered message: 0 = direct, 1+ = relays. -1 when unknown. */
    public synchronized int hopsFor(String msgId) {
        if (msgId == null) return -1;
        Integer h = hops.get(msgId);
        return h == null ? -1 : h;
    }

    public synchronized void sendReaction(Peer toOrNull, String targetMsgId, String emoji) {
        if (targetMsgId == null || targetMsgId.isBlank() || emoji == null || emoji.isBlank()) return;
        byte[] eb = emoji.trim().getBytes(StandardCharsets.UTF_8);
        byte[] mb = targetMsgId.trim().getBytes(StandardCharsets.UTF_8);
        if (eb.length > 16 || mb.length > 64) return;
        if (toOrNull == null) {
            ByteBuffer payload = ByteBuffer.allocate(1 + mb.length + 1 + eb.length);
            payload.put((byte) mb.length);
            payload.put(mb);
            payload.put((byte) eb.length);
            payload.put(eb);
            byte[] body = payload.array();
            long now = System.currentTimeMillis();
            sendSigned(signedV2(T_REACTION, eph.current(now), now, body));
            if (legacyVisible) sendSigned(signedV1(T_REACTION, now, body));
        } else if (toOrNull.pub != null) {
            byte[] midBytes = new byte[8];
            rng.nextBytes(midBytes);
            ByteBuffer inner = ByteBuffer.allocate(8 + 1 + 1 + mb.length + 1 + eb.length);
            inner.put(midBytes);
            inner.put(KIND_REACTION);
            inner.put((byte) mb.length);
            inner.put(mb);
            inner.put((byte) eb.length);
            inner.put(eb);
            sealAndSend(toOrNull, inner.array());
        }
    }

    public synchronized void onPacket(Packet p, String from) {
        if (p == null || p.payload == null || p.payload.length < 2) return;
        lastTtl = p.ttl;
        byte type = p.payload[0];
        if (type == T_ANNOUNCE || type == T_AVATAR || type == T_PUBLIC || type == T_REACTION) {
            handleSigned(p.payload, type, from);
        } else if (type == T_PRIVATE) {
            handlePrivate(p.payload, from);
        } else if (type == T_DELIVERED) {
            handleDelivered(p.payload);
        }
    }

    private int relayCount() {
        int n = Node.DEFAULT_TTL - lastTtl;
        return n < 0 ? 0 : n;
    }

    private void markLink(Peer p, String from) {
        if (from == null) return;
        p.via = from;
        p.viaDirect = relayCount() == 0;
        if (p.viaDirect) sender.directLink(p.pub, from);
    }

    private void pruneProvisional(long now) {
        Iterator<Map.Entry<String, Peer>> it = peers.entrySet().iterator();
        boolean changed = false;
        while (it.hasNext()) {
            Peer p = it.next().getValue();
            if (p.provisional && now - p.lastSeen > PROVISIONAL_TTL_MS) { it.remove(); changed = true; }
        }
        if (changed && listener != null) listener.onPeersChanged();
    }
    // ---- signed, public envelopes ----

    /** [type][VER][epoch 8][tag 8][short-lived key 65][time 4][body length 2][body] */
    private byte[] signedV2(byte type, Ephemeral.Key k, long now, byte[] body) {
        ByteBuffer buf = ByteBuffer.allocate(1 + 1 + 8 + 8 + Crypto.PUB_LEN + 4 + 2 + body.length);
        buf.put(type);
        buf.put(VER);
        buf.putLong(k.epoch);
        buf.put(Crypto.epochTag(id.pub, k.epoch));
        buf.put(k.pub);
        buf.putInt((int) (now / 1000L));
        buf.putShort((short) body.length);
        buf.put(body);
        return buf.array();
    }

    /** [type][long-term key 65][time 4][body length 2][body]: what older builds expect. */
    private byte[] signedV1(byte type, long now, byte[] body) {
        ByteBuffer buf = ByteBuffer.allocate(1 + Crypto.PUB_LEN + 4 + 2 + body.length);
        buf.put(type);
        buf.put(id.pub);
        buf.putInt((int) (now / 1000L));
        buf.putShort((short) body.length);
        buf.put(body);
        return buf.array();
    }

    private void sendSigned(byte[] unsigned) {
        try {
            byte[] sig = Crypto.sign(id.priv, unsigned);
            sender.send(null, Crypto.concat(unsigned, new byte[]{(byte) sig.length}, sig));
        } catch (GeneralSecurityException ignored) {
        }
    }

    private void announceLegacy() {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        if (nb.length > 64) nb = Arrays.copyOf(nb, 64);
        sendSigned(signedV1(T_ANNOUNCE, System.currentTimeMillis(), Crypto.concat(new byte[]{(byte) nb.length}, nb)));
    }

    private void handleSigned(byte[] raw, byte expectedType, String from) {
        if (raw.length < 2) return;
        if (raw[1] == VER) handleSignedV2(raw, expectedType, from);
        else handleSignedV1(raw, expectedType, from);
    }

    private void handleSignedV2(byte[] raw, byte expectedType, String from) {
        final int head = 2 + 8 + 8 + Crypto.PUB_LEN + 4 + 2;
        if (raw.length < head + 1) return;
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.get(); // type
        b.get(); // version
        long epoch = b.getLong();
        byte[] tag = new byte[8];
        b.get(tag);
        byte[] ephPub = new byte[Crypto.PUB_LEN];
        b.get(ephPub);
        int tsSec = b.getInt();
        int bodyLen = b.getShort() & 0xFFFF;
        int unsignedEnd = head + bodyLen;
        int sigLen = raw[unsignedEnd] & 0xFF;
        if (raw.length != unsignedEnd + 1 + sigLen) return;
        byte[] body = Arrays.copyOfRange(raw, head, unsignedEnd);
        byte[] sig = Arrays.copyOfRange(raw, unsignedEnd + 1, raw.length);

        long now = System.currentTimeMillis();
        long pktTs = (tsSec & 0xFFFFFFFFL) * 1000L;
        if (Math.abs(now - pktTs) > MAX_SKEW_MS) return;
        if (Math.abs(epoch - Crypto.epoch(now)) > 1) return;
        try { Crypto.pubFromBytes(ephPub); } catch (GeneralSecurityException e) { return; }
        if (Arrays.equals(ephPub, id.pub)) return;

        // Only a contact who already holds the long-term key can compute this tag.
        Peer known = null;
        for (Peer p : peers.values()) {
            if (p.provisional || p.pub == null) continue;
            if (Arrays.equals(tag, Crypto.epochTag(p.pub, epoch))) { known = p; break; }
        }
        byte[] unsigned = Arrays.copyOfRange(raw, 0, unsignedEnd);
        if (known != null && !Crypto.verify(known.pub, unsigned, sig)) return;

        String dedupKey = expectedType + ":" + tsSec + ":" + shortDigest(body);
        if (seenIds.containsKey(dedupKey)) return;
        seenIds.put(dedupKey, now);

        Peer peer;
        if (known != null) {
            peer = known;
            peer.lastSeen = Math.max(peer.lastSeen, now);
            markLink(peer, from);
        } else {
            peer = touchProvisional(ephPub, epoch, tag, now);
            markLink(peer, from);
        }

        if (expectedType == T_ANNOUNCE) {
            // They are next to us: tell them our name and picture over the encrypted channel.
            if (known != null && peer.viaDirect && now - peer.profileSentAt > PROFILE_EVERY_MS) sendProfile(peer);
        } else if (expectedType == T_PUBLIC) {
            DecodedChat dc = decodePublicBody(body);
            if (dc != null) hops.put(dc.msgId, relayCount());
            if (dc != null && listener != null) deliverChat(peer, dc, false);
        } else if (expectedType == T_REACTION) {
            String[] rx = decodeReaction(body);
            if (rx != null && listener != null) listener.onReaction(peer, rx[0], rx[1], false);
        }
    }

    private void handleSignedV1(byte[] raw, byte expectedType, String from) {
        final int head = 1 + Crypto.PUB_LEN + 4;
        if (raw.length < head + 2) return;
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.get(); // type
        byte[] pub = new byte[Crypto.PUB_LEN];
        b.get(pub);
        int tsSec = b.getInt();

        int bodyLen = b.getShort() & 0xFFFF;
        int bodyStart = head + 2;
        int unsignedEnd = bodyStart + bodyLen;
        boolean ok = unsignedEnd + 1 <= raw.length && (raw[unsignedEnd] & 0xFF) == raw.length - unsignedEnd - 1;
        if (!ok && expectedType == T_ANNOUNCE) {
            // Older builds wrote the name length as one byte and no body length.
            bodyStart = head;
            unsignedEnd = head + 1 + (raw[head] & 0xFF);
            ok = unsignedEnd + 1 <= raw.length && (raw[unsignedEnd] & 0xFF) == raw.length - unsignedEnd - 1;
        }
        if (!ok) return;
        byte[] body = Arrays.copyOfRange(raw, bodyStart, unsignedEnd);
        byte[] sig = Arrays.copyOfRange(raw, unsignedEnd + 1, raw.length);
        byte[] unsigned = Arrays.copyOfRange(raw, 0, unsignedEnd);
        if (!Crypto.verify(pub, unsigned, sig)) return;
        if (Arrays.equals(pub, id.pub)) return;

        long now = System.currentTimeMillis();
        long pktTs = (tsSec & 0xFFFFFFFFL) * 1000L;
        if (Math.abs(now - pktTs) > MAX_SKEW_MS) return;

        String dedupKey = expectedType + ":" + tsSec + ":" + shortDigest(body);
        if (seenIds.containsKey(dedupKey)) return;
        seenIds.put(dedupKey, now);

        Peer peer = touchPeer(pub, null, null, now);
        peer.legacy = true;
        markLink(peer, from);

        if (expectedType == T_ANNOUNCE) {
            if (body.length >= 1) {
                int nLen = Math.min(body[0] & 0xFF, body.length - 1);
                String n = new String(body, 1, nLen, StandardCharsets.UTF_8).trim();
                if (!n.isEmpty() && !n.equals(peer.name)) {
                    peer.name = n;
                    if (listener != null) listener.onPeersChanged();
                }
            }
        } else if (expectedType == T_AVATAR) {
            if (body.length >= 2) {
                int aLen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                if (aLen > 0 && aLen <= MAX_AVATAR && body.length >= 2 + aLen) {
                    peer.avatar = Arrays.copyOfRange(body, 2, 2 + aLen);
                    if (listener != null) listener.onPeersChanged();
                }
            }
        } else if (expectedType == T_PUBLIC) {
            DecodedChat dc = decodePublicBody(body);
            if (dc != null) hops.put(dc.msgId, relayCount());
            if (dc != null && listener != null) deliverChat(peer, dc, false);
        } else if (expectedType == T_REACTION) {
            String[] rx = decodeReaction(body);
            if (rx != null && listener != null) listener.onReaction(peer, rx[0], rx[1], false);
        }
    }

    private Peer touchProvisional(byte[] ephPub, long epoch, byte[] tag, long now) {
        String fp = Crypto.fingerprint(ephPub);
        Peer p = peers.get(fp);
        if (p == null || !p.provisional) {
            p = new Peer(ephPub.clone(), "Nearby " + tagHex(tag), null, now);
            p.provisional = true;
            peers.put(fp, p);
            if (listener != null) listener.onPeersChanged();
        } else {
            p.lastSeen = Math.max(p.lastSeen, now);
        }
        p.ephEpoch = epoch;
        return p;
    }

    private void deliverChat(Peer peer, DecodedChat dc, boolean isPrivate) {
        if (!dc.replyToText.isEmpty() || !dc.replyToId.isEmpty()) {
            listener.onReply(peer, dc.text, isPrivate, dc.msgId, dc.replyToId, dc.replyToAuthor, dc.replyToText);
        } else {
            listener.onChat(peer, dc.text, isPrivate, dc.msgId);
        }
    }

    private static String[] decodeReaction(byte[] body) {
        if (body.length < 2) return null;
        int mLen = body[0] & 0xFF;
        if (body.length < 1 + mLen + 1) return null;
        int eLen = body[1 + mLen] & 0xFF;
        if (body.length != 1 + mLen + 1 + eLen || mLen == 0 || eLen == 0) return null;
        return new String[]{
            new String(body, 1, mLen, StandardCharsets.UTF_8),
            new String(body, 2 + mLen, eLen, StandardCharsets.UTF_8),
        };
    }
    // ---- sealed, private envelopes ----

    private byte[] routeFor(Peer to) {
        if (to.legacy) return Crypto.hash4(to.pub);
        if (to.provisional) return Crypto.routeId(to.pub, to.ephEpoch);
        return Crypto.routeId(to.pub, Crypto.epoch(System.currentTimeMillis()));
    }

    private String sealAndSend(Peer to, byte[] inner) {
        try {
            byte[] sealed = Crypto.seal(id.priv, id.pub, to.pub, inner);
            byte[] toHash = routeFor(to);
            ByteBuffer out = ByteBuffer.allocate(1 + RCPT_LEN + 2 + sealed.length);
            out.put(T_PRIVATE);
            out.put(toHash);
            out.putShort((short) sealed.length);
            out.put(sealed);
            return sender.send(toHash, out.array());
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    private void handlePrivate(byte[] raw, String from) {
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.get(); // T_PRIVATE
        if (b.remaining() < RCPT_LEN + 2) return;
        byte[] toHash = new byte[RCPT_LEN];
        b.get(toHash);
        int sealedLen = b.getShort() & 0xFFFF;
        if (b.remaining() != sealedLen) return;
        byte[] sealed = new byte[sealedLen];
        b.get(sealed);
        if (!routes.isMine(toHash)) return;

        // Sealed to the long-term key, or (first contact) to one of this phone's short-lived keys.
        Crypto.Opened opened = Crypto.open(id.priv, id.pub, sealed);
        byte[] usedEph = null;
        if (opened == null) {
            for (Ephemeral.Key k : eph.all()) {
                opened = Crypto.open(k.priv, k.pub, sealed);
                if (opened != null) { usedEph = k.pub; break; }
            }
        }
        if (opened == null) return;
        byte[] plain = opened.plaintext;
        if (plain == null || plain.length < 10) return;
        byte[] midBytes = Arrays.copyOfRange(plain, 0, 8);
        String msgId = hex(midBytes);
        byte kind = plain[8];

        if (kind == KIND_TYPING) {
            if (usedEph != null) return; // typing from a phone that has not identified itself
            if (!ephSeen.add(msgId)) return;
            Peer typer = touchPeer(opened.senderPub, null, null, System.currentTimeMillis());
            markLink(typer, from);
            if (plain.length >= 12) {
                boolean on = plain[9] == 1;
                int pLen = ((plain[10] & 0xFF) << 8) | (plain[11] & 0xFF);
                String preview = plain.length >= 12 + pLen
                        ? new String(plain, 12, pLen, StandardCharsets.UTF_8) : "";
                if (listener != null) listener.onTyping(typer, on, preview);
            }
            return; // ephemeral: no arrival ack, no storage
        }

        if (seenIds.containsKey("p:" + msgId)) return;
        seenIds.put("p:" + msgId, System.currentTimeMillis());

        Peer senderPeer = touchPeer(opened.senderPub, null, null, System.currentTimeMillis());
        markLink(senderPeer, from);
        if (usedEph != null) sendHelloAck(senderPeer, usedEph);

        if (kind == KIND_REACTION) {
            if (plain.length >= 11) {
                int mLen = plain[9] & 0xFF;
                if (plain.length >= 10 + mLen + 1) {
                    int eLen = plain[10 + mLen] & 0xFF;
                    if (plain.length == 10 + mLen + 1 + eLen && mLen > 0 && eLen > 0) {
                        String targetId = new String(plain, 10, mLen, StandardCharsets.UTF_8);
                        String emoji = new String(plain, 11 + mLen, eLen, StandardCharsets.UTF_8);
                        if (listener != null) listener.onReaction(senderPeer, targetId, emoji, true);
                    }
                }
            }
            return;
        }
        if (kind == KIND_HELLO_ACK) {
            if (plain.length < 9 + Crypto.PUB_LEN) return;
            byte[] theirEph = Arrays.copyOfRange(plain, 9, 9 + Crypto.PUB_LEN);
            applyProfile(senderPeer, parseProfile(plain, 9 + Crypto.PUB_LEN));
            if (listener != null) listener.onPaired(Crypto.fingerprint(theirEph), senderPeer);
            return;
        }
        if (kind == KIND_PROFILE) {
            applyProfile(senderPeer, parseProfile(plain, 9));
            return;
        }
        if (kind == KIND_MEDIA) {
            if (usedEph != null) return; // media needs a paired identity
            int fixed = 8 + 1 + 8 + 1 + 4 + 2 + 2 + 1;
            if (plain.length < fixed) return;
            ByteBuffer mb = ByteBuffer.wrap(plain);
            mb.position(9);
            byte[] mediaId = new byte[8];
            mb.get(mediaId);
            int mKind = mb.get() & 0xFF;
            int mDur = mb.getInt();
            int mTotal = mb.getShort() & 0xFFFF;
            int mIdx = mb.getShort() & 0xFFFF;
            int mLen = mb.get() & 0xFF;
            if (mb.remaining() < mLen) return;
            byte[] mimeB = new byte[mLen];
            mb.get(mimeB);
            byte[] data = new byte[mb.remaining()];
            mb.get(data);
            if (mKind < MEDIA_VOICE || mKind > MEDIA_GIF || mTotal < 1 || mIdx >= mTotal) return;
            if (listener != null) {
                listener.onMedia(senderPeer, hex(mediaId), mKind, mDur, mTotal, mIdx,
                        new String(mimeB, StandardCharsets.US_ASCII), data, msgId);
            }
            // One receipt for the whole clip, not one per chunk: it lands when the last chunk does.
            if (mIdx == mTotal - 1) sendDeliveredAck(senderPeer, midBytes);
            return;
        }

        int tailOff = 9;
        if (kind == KIND_HELLO) {
            Profile pr = parseProfile(plain, 9);
            if (pr == null) return;
            applyProfile(senderPeer, pr);
            tailOff = pr.end;
        }
        DecodedChat dc = decodeInnerTail(msgId, KIND_REPLY, Arrays.copyOfRange(plain, tailOff, plain.length));
        if (dc != null) hops.put(dc.msgId, relayCount());
        if (dc != null && listener != null) {
            deliverChat(senderPeer, dc, true);
            sendDeliveredAck(senderPeer, midBytes);
        }
    }

    private void sendHelloAck(Peer to, byte[] ephPub) {
        byte[] mid = new byte[8];
        rng.nextBytes(mid);
        byte[] prof = profileBlock();
        ByteBuffer inner = ByteBuffer.allocate(8 + 1 + ephPub.length + prof.length);
        inner.put(mid);
        inner.put(KIND_HELLO_ACK);
        inner.put(ephPub);
        inner.put(prof);
        sealAndSend(to, inner.array());
    }

    /** Name and picture, only ever sent inside a sealed message. */
    public synchronized void sendProfile(Peer to) {
        if (to == null || to.pub == null || to.provisional) return;
        byte[] mid = new byte[8];
        rng.nextBytes(mid);
        byte[] prof = profileBlock();
        ByteBuffer inner = ByteBuffer.allocate(8 + 1 + prof.length);
        inner.put(mid);
        inner.put(KIND_PROFILE);
        inner.put(prof);
        if (sealAndSend(to, inner.array()) != null) to.profileSentAt = System.currentTimeMillis();
    }

    /** An 8-byte arrival receipt: "this message reached me". There is no read receipt anywhere. */
    private void sendDeliveredAck(Peer to, byte[] midBytes) {
        if (to == null || to.pub == null) return;
        try {
            byte[] sealed = Crypto.seal(id.priv, id.pub, to.pub, midBytes);
            byte[] toHash = routeFor(to);
            ByteBuffer out = ByteBuffer.allocate(1 + RCPT_LEN + 2 + sealed.length);
            out.put(T_DELIVERED);
            out.put(toHash);
            out.putShort((short) sealed.length);
            out.put(sealed);
            sender.send(toHash, out.array());
        } catch (GeneralSecurityException e) {
        }
    }

    private void handleDelivered(byte[] raw) {
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.get(); // T_DELIVERED
        if (b.remaining() < RCPT_LEN + 2) return;
        byte[] toHash = new byte[RCPT_LEN];
        b.get(toHash);
        int sealedLen = b.getShort() & 0xFFFF;
        if (b.remaining() != sealedLen) return;
        byte[] sealed = new byte[sealedLen];
        b.get(sealed);
        if (!routes.isMine(toHash)) return;
        Crypto.Opened opened = Crypto.open(id.priv, id.pub, sealed);
        if (opened != null && opened.plaintext != null && opened.plaintext.length == 8 && listener != null) {
            touchPeer(opened.senderPub, null, null, System.currentTimeMillis());
            listener.onDelivered(hex(opened.plaintext));
        }
    }

    private Peer touchPeer(byte[] pub, String n, byte[] av, long seen) {
        String fp = Crypto.fingerprint(pub);
        Peer p = peers.get(fp);
        if (p == null) {
            p = new Peer(pub.clone(), n, av, seen);
            peers.put(fp, p);
            if (listener != null) listener.onPeersChanged();
        } else {
            p.lastSeen = Math.max(p.lastSeen, seen);
        }
        return p;
    }
    // ---- payload encoding ----

    private byte[] profileBlock() {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        if (nb.length > 64) nb = Arrays.copyOf(nb, 64);
        byte[] av = avatar == null ? new byte[0] : avatar;
        if (av.length > 6_000) av = Arrays.copyOf(av, 6_000);
        ByteBuffer b = ByteBuffer.allocate(1 + nb.length + 2 + av.length);
        b.put((byte) nb.length);
        b.put(nb);
        b.putShort((short) av.length);
        b.put(av);
        return b.array();
    }

    private static final class Profile {
        final String name;
        final byte[] avatar;
        final int end;
        Profile(String n, byte[] a, int e) { name = n; avatar = a; end = e; }
    }

    private static Profile parseProfile(byte[] b, int off) {
        if (b.length < off + 1) return null;
        int nLen = b[off] & 0xFF;
        if (b.length < off + 1 + nLen + 2) return null;
        String n = new String(b, off + 1, nLen, StandardCharsets.UTF_8).trim();
        int aLen = ((b[off + 1 + nLen] & 0xFF) << 8) | (b[off + 2 + nLen] & 0xFF);
        int start = off + 3 + nLen;
        if (b.length < start + aLen) return null;
        byte[] av = aLen == 0 ? null : Arrays.copyOfRange(b, start, start + aLen);
        return new Profile(n, av, start + aLen);
    }

    private void applyProfile(Peer p, Profile pr) {
        if (pr == null) return;
        boolean changed = false;
        if (!pr.name.isEmpty() && !pr.name.equals(p.name)) { p.name = pr.name; changed = true; }
        if (pr.avatar != null && !Arrays.equals(pr.avatar, p.avatar)) { p.avatar = pr.avatar; changed = true; }
        if (changed && listener != null) listener.onPeersChanged();
    }

    /** [message id 8][kind][tail]. Older builds wrote the id twice; decodePublicBody accepts both. */
    private byte[] encodePublicBody(String text, String rId, String rAuthor, String rText) {
        byte[] idBytes = new byte[8];
        rng.nextBytes(idBytes);
        byte[] inner = encodeInnerPayload(idBytes, text, rId, rAuthor, rText);
        byte[] out = new byte[inner.length];
        System.arraycopy(inner, 0, out, 0, inner.length);
        return out;
    }

    private byte[] encodeInnerPayload(byte[] mid8, String text, String rId, String rAuthor, String rText) {
        byte[] tail = encodeTail(text, rId, rAuthor, rText);
        boolean hasReply = (rId != null && !rId.isEmpty()) || (rText != null && !rText.isEmpty());
        ByteBuffer buf = ByteBuffer.allocate(mid8.length + 1 + tail.length);
        buf.put(mid8);
        buf.put(hasReply ? KIND_REPLY : KIND_TEXT);
        buf.put(tail);
        return buf.array();
    }

    /** First contact: our identity is inside the ciphertext, together with our name and picture. */
    private byte[] encodeHello(byte[] mid8, String text, String rId, String rAuthor, String rText) {
        byte[] prof = profileBlock();
        byte[] tail = encodeTail(text, rId, rAuthor, rText);
        ByteBuffer buf = ByteBuffer.allocate(mid8.length + 1 + prof.length + tail.length);
        buf.put(mid8);
        buf.put(KIND_HELLO);
        buf.put(prof);
        buf.put(tail);
        return buf.array();
    }

    /** [text length 2][text][reply id length 2][id][author length 2][author][text length 2][text] */
    private byte[] encodeTail(String text, String rId, String rAuthor, String rText) {
        byte[] tb = text.getBytes(StandardCharsets.UTF_8);
        boolean hasReply = (rId != null && !rId.isEmpty()) || (rText != null && !rText.isEmpty());
        byte[] rbId = (rId == null ? "" : rId).getBytes(StandardCharsets.UTF_8);
        byte[] rbAuth = (rAuthor == null ? "" : rAuthor).getBytes(StandardCharsets.UTF_8);
        byte[] rbTxt = (rText == null ? "" : rText).getBytes(StandardCharsets.UTF_8);
        if (rbId.length > 64) rbId = Arrays.copyOf(rbId, 64);
        if (rbAuth.length > 64) rbAuth = Arrays.copyOf(rbAuth, 64);
        if (rbTxt.length > 160) rbTxt = Arrays.copyOf(rbTxt, 160);

        int extra = hasReply ? (2 + rbId.length + 2 + rbAuth.length + 2 + rbTxt.length) : 0;
        ByteBuffer buf = ByteBuffer.allocate(2 + tb.length + extra);
        buf.putShort((short) tb.length);
        buf.put(tb);
        if (hasReply) {
            buf.putShort((short) rbId.length);
            buf.put(rbId);
            buf.putShort((short) rbAuth.length);
            buf.put(rbAuth);
            buf.putShort((short) rbTxt.length);
            buf.put(rbTxt);
        }
        return buf.array();
    }

    private static final class DecodedChat {
        final String msgId, text, replyToId, replyToAuthor, replyToText;
        DecodedChat(String msgId, String text, String rId, String rAuth, String rText) {
            this.msgId = msgId; this.text = text; this.replyToId = rId; this.replyToAuthor = rAuth; this.replyToText = rText;
        }
    }

    private DecodedChat decodePublicBody(byte[] body) {
        if (body.length < 11) return null;
        String msgId = hex(Arrays.copyOfRange(body, 0, 8));
        byte kind = body[8];
        if (kind == KIND_TEXT || kind == KIND_REPLY) {
            DecodedChat dc = decodeInnerTail(msgId, kind, Arrays.copyOfRange(body, 9, body.length));
            if (dc != null) return dc;
        }
        if (body.length >= 19) { // older builds wrote the message id twice
            byte k2 = body[16];
            if (k2 == KIND_TEXT || k2 == KIND_REPLY) {
                return decodeInnerTail(msgId, k2, Arrays.copyOfRange(body, 17, body.length));
            }
        }
        return null;
    }

    private DecodedChat decodeInnerTail(String msgId, byte kind, byte[] tail) {
        if (tail.length < 2) return null;
        int tLen = ((tail[0] & 0xFF) << 8) | (tail[1] & 0xFF);
        if (tLen <= 0 || tail.length < 2 + tLen) return null;
        String text = new String(tail, 2, tLen, StandardCharsets.UTF_8);
        String rId = "", rAuth = "", rTxt = "";
        int pos = 2 + tLen;
        if (kind == KIND_REPLY && tail.length >= pos + 6) {
            int iLen = ((tail[pos] & 0xFF) << 8) | (tail[pos + 1] & 0xFF);
            pos += 2;
            if (tail.length >= pos + iLen + 4) {
                rId = new String(tail, pos, iLen, StandardCharsets.UTF_8);
                pos += iLen;
                int aLen = ((tail[pos] & 0xFF) << 8) | (tail[pos + 1] & 0xFF);
                pos += 2;
                if (tail.length >= pos + aLen + 2) {
                    rAuth = new String(tail, pos, aLen, StandardCharsets.UTF_8);
                    pos += aLen;
                    int xLen = ((tail[pos] & 0xFF) << 8) | (tail[pos + 1] & 0xFF);
                    pos += 2;
                    if (tail.length >= pos + xLen) {
                        rTxt = new String(tail, pos, xLen, StandardCharsets.UTF_8);
                    }
                }
            }
        }
        return new DecodedChat(msgId, text, rId, rAuth, rTxt);
    }

    private byte[] midBytes(String fixedMid) {
        if (fixedMid != null) {
            if (fixedMid.length() != 16) return null;
            try {
                byte[] out = new byte[8];
                for (int i = 0; i < 8; i++) out[i] = (byte) Integer.parseInt(fixedMid.substring(i * 2, i * 2 + 2), 16);
                return out;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        byte[] b = new byte[8];
        rng.nextBytes(b);
        return b;
    }

    private static String shortDigest(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
            return hex(Arrays.copyOf(d, 4));
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(Arrays.hashCode(b));
        }
    }

    private static String tagHex(byte[] tag) {
        StringBuilder sb = new StringBuilder(4);
        for (int i = 0; i < 2; i++) sb.append(String.format("%02X", tag[i]));
        return sb.toString();
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) sb.append(String.format("%02x", v));
        return sb.toString();
    }
}