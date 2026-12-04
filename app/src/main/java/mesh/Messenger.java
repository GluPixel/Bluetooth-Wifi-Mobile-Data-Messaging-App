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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Signed public broadcasts, ECDH-sealed private chats, delivery receipts,
 * reply metadata, and emoji reactions over mesh packets.
 */
public final class Messenger {
    public static final class Peer {
        public final byte[] pub;
        public final String fingerprint;
        public String name;
        public byte[] avatar;
        public long lastSeen;

        public Peer(byte[] pub, String name, byte[] avatar, long lastSeen) {
            this.pub = pub;
            this.fingerprint = Crypto.fingerprint(pub);
            this.name = (name == null || name.isBlank()) ? "unknown" : name;
            this.avatar = avatar;
            this.lastSeen = lastSeen;
        }
    }

    public interface Sender {
        void send(byte[] recipient, byte[] payload);

        /** Typing/presence: one hop, never stored. Falls back to a normal send if unsupported. */
        default void sendEphemeral(byte[] recipient, byte[] payload) {
            send(recipient, payload);
        }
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

    private static final int RCPT_LEN = Packet.RCPT_LEN;
    private static final int MAX_BODY = 900;
    private static final int MAX_AVATAR = 12_000;
    private static final int MAX_SEEN = 2048;
    private static final long MAX_SKEW_MS = 10 * 60_000L;

    private final Identity id;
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
    private int lastTtl = Node.DEFAULT_TTL;
    private final Map<String, Long> seenIds = new LinkedHashMap<>(MAX_SEEN, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_SEEN;
        }
    };

    public Messenger(Identity id, String name, byte[] avatar, Sender sender, Listener listener) {
        this.id = id;
        this.name = (name == null || name.isBlank()) ? "anon" : name;
        this.avatar = avatar;
        this.sender = sender;
        this.listener = listener;
    }

    public synchronized void setProfile(String newName, byte[] newAvatar) {
        if (newName != null && !newName.isBlank()) this.name = newName.trim();
        this.avatar = newAvatar;
        announce();
        announceAvatar();
    }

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
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        if (nb.length > 64) nb = Arrays.copyOf(nb, 64);
        int tsSec = (int) (System.currentTimeMillis() / 1000L);
        ByteBuffer buf = ByteBuffer.allocate(1 + Crypto.PUB_LEN + 4 + 1 + nb.length);
        buf.put(T_ANNOUNCE);
        buf.put(id.pub);
        buf.putInt(tsSec);
        buf.put((byte) nb.length);
        buf.put(nb);
        byte[] unsigned = buf.array();
        try {
            byte[] sig = Crypto.sign(id.priv, unsigned);
            byte[] out = new byte[unsigned.length + 1 + sig.length];
            System.arraycopy(unsigned, 0, out, 0, unsigned.length);
            out[unsigned.length] = (byte) sig.length;
            System.arraycopy(sig, 0, out, unsigned.length + 1, sig.length);
            sender.send(null, out);
        } catch (GeneralSecurityException ignored) {
        }
    }

    public synchronized void announceAvatar() {
        if (avatar == null || avatar.length == 0 || avatar.length > MAX_AVATAR) return;
        int tsSec = (int) (System.currentTimeMillis() / 1000L);
        ByteBuffer buf = ByteBuffer.allocate(1 + Crypto.PUB_LEN + 4 + 2 + avatar.length);
        buf.put(T_AVATAR);
        buf.put(id.pub);
        buf.putInt(tsSec);
        buf.putShort((short) avatar.length);
        buf.put(avatar);
        byte[] unsigned = buf.array();
        try {
            byte[] sig = Crypto.sign(id.priv, unsigned);
            byte[] out = new byte[unsigned.length + 1 + sig.length];
            System.arraycopy(unsigned, 0, out, 0, unsigned.length);
            out[unsigned.length] = (byte) sig.length;
            System.arraycopy(sig, 0, out, unsigned.length + 1, sig.length);
            sender.send(null, out);
        } catch (GeneralSecurityException ignored) {
        }
    }

    public void sendPublic(String text) {
        sendPublicReply(text, "", "", "");
    }

    public synchronized void sendPublicReply(String text, String replyToId, String replyToAuthor, String replyToText) {
        if (text == null || text.isBlank()) return;
        byte[] bodyBytes = encodePublicBody(text.trim(), replyToId, replyToAuthor, replyToText);
        if (bodyBytes.length > MAX_BODY) return;
        int tsSec = (int) (System.currentTimeMillis() / 1000L);
        ByteBuffer buf = ByteBuffer.allocate(1 + Crypto.PUB_LEN + 4 + 2 + bodyBytes.length);
        buf.put(T_PUBLIC);
        buf.put(id.pub);
        buf.putInt(tsSec);
        buf.putShort((short) bodyBytes.length);
        buf.put(bodyBytes);
        byte[] unsigned = buf.array();
        try {
            byte[] sig = Crypto.sign(id.priv, unsigned);
            byte[] out = new byte[unsigned.length + 1 + sig.length];
            System.arraycopy(unsigned, 0, out, 0, unsigned.length);
            out[unsigned.length] = (byte) sig.length;
            System.arraycopy(sig, 0, out, unsigned.length + 1, sig.length);
            sender.send(null, out);
        } catch (GeneralSecurityException ignored) {
        }
    }

    public String sendPrivate(Peer to, String text) {
        return sendPrivateReply(to, text, "", "", "");
    }

    public synchronized String sendPrivateReply(Peer to, String text, String replyToId, String replyToAuthor, String replyToText) {
        if (to == null || to.pub == null || text == null || text.isBlank()) return null;
        byte[] midBytes = new byte[8];
        rng.nextBytes(midBytes);
        String msgId = hex(midBytes);
        byte[] inner = encodeInnerPayload(midBytes, text.trim(), replyToId, replyToAuthor, replyToText);
        if (inner.length > MAX_BODY) return null;
        try {
            byte[] sealed = Crypto.seal(id.priv, id.pub, to.pub, inner);
            byte[] toHash = Crypto.hash4(to.pub);
            ByteBuffer out = ByteBuffer.allocate(1 + RCPT_LEN + 2 + sealed.length);
            out.put(T_PRIVATE);
            out.put(toHash);
            out.putShort((short) sealed.length);
            out.put(sealed);
            sender.send(toHash, out.array());
            return msgId;
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    /**
     * Ephemeral typing signal. Sent one hop and never stored, so it is not replayed to a peer that
     * reconnects later. preview must be empty unless the sender opted into live typing text.
     */
    public synchronized boolean sendTyping(Peer to, boolean typing, String preview) {
        if (to == null || to.pub == null) return false;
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
            byte[] toHash = Crypto.hash4(to.pub);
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
            int tsSec = (int) (System.currentTimeMillis() / 1000L);
            ByteBuffer payload = ByteBuffer.allocate(1 + mb.length + 1 + eb.length);
            payload.put((byte) mb.length);
            payload.put(mb);
            payload.put((byte) eb.length);
            payload.put(eb);
            byte[] pBytes = payload.array();
            ByteBuffer buf = ByteBuffer.allocate(1 + Crypto.PUB_LEN + 4 + 2 + pBytes.length);
            buf.put(T_REACTION);
            buf.put(id.pub);
            buf.putInt(tsSec);
            buf.putShort((short) pBytes.length);
            buf.put(pBytes);
            byte[] unsigned = buf.array();
            try {
                byte[] sig = Crypto.sign(id.priv, unsigned);
                byte[] out = new byte[unsigned.length + 1 + sig.length];
                System.arraycopy(unsigned, 0, out, 0, unsigned.length);
                out[unsigned.length] = (byte) sig.length;
                System.arraycopy(sig, 0, out, unsigned.length + 1, sig.length);
                sender.send(null, out);
            } catch (GeneralSecurityException ignored) {
            }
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
            try {
                byte[] sealed = Crypto.seal(id.priv, id.pub, toOrNull.pub, inner.array());
                byte[] toHash = Crypto.hash4(toOrNull.pub);
                ByteBuffer out = ByteBuffer.allocate(1 + RCPT_LEN + 2 + sealed.length);
                out.put(T_PRIVATE);
                out.put(toHash);
                out.putShort((short) sealed.length);
                out.put(sealed);
                sender.send(toHash, out.array());
            } catch (GeneralSecurityException ignored) {
            }
        }
    }

    public synchronized void onPacket(Packet p) {
        if (p == null || p.payload == null || p.payload.length < 2) return;
        lastTtl = p.ttl;
        byte type = p.payload[0];
        if (type == T_ANNOUNCE) {
            handleSigned(p.payload, T_ANNOUNCE);
        } else if (type == T_AVATAR) {
            handleSigned(p.payload, T_AVATAR);
        } else if (type == T_PUBLIC) {
            handleSigned(p.payload, T_PUBLIC);
        } else if (type == T_REACTION) {
            handleSigned(p.payload, T_REACTION);
        } else if (type == T_PRIVATE) {
            handlePrivate(p.payload);
        } else if (type == T_DELIVERED) {
            handleDelivered(p.payload);
        }
    }

    private int relayCount() {
        int n = Node.DEFAULT_TTL - lastTtl;
        return n < 0 ? 0 : n;
    }

    private void handleSigned(byte[] raw, byte expectedType) {
        ByteBuffer b = ByteBuffer.wrap(raw);
        byte type = b.get();
        if (type != expectedType || b.remaining() < Crypto.PUB_LEN + 4 + 2) return;
        byte[] pub = new byte[Crypto.PUB_LEN];
        b.get(pub);
        int tsSec = b.getInt();
        int bodyLen = b.getShort() & 0xFFFF;
        if (b.remaining() < bodyLen + 1) return;
        byte[] body = new byte[bodyLen];
        b.get(body);
        int sigLen = b.get() & 0xFF;
        if (b.remaining() != sigLen) return;
        byte[] sig = new byte[sigLen];
        b.get(sig);

        int unsignedEnd = 1 + Crypto.PUB_LEN + 4 + 2 + bodyLen;
        byte[] unsigned = Arrays.copyOfRange(raw, 0, unsignedEnd);
        if (!Crypto.verify(pub, unsigned, sig)) return;
        if (Arrays.equals(pub, id.pub)) return;

        long now = System.currentTimeMillis();
        long pktTs = (tsSec & 0xFFFFFFFFL) * 1000L;
        if (Math.abs(now - pktTs) > MAX_SKEW_MS) return;

        String dedupKey = type + ":" + Crypto.fingerprint(pub) + ":" + tsSec + ":" + shortDigest(body);
        if (seenIds.containsKey(dedupKey)) return;
        seenIds.put(dedupKey, now);

        Peer peer = touchPeer(pub, null, null, now);
        if (type == T_ANNOUNCE) {
            if (body.length >= 1) {
                int nLen = Math.min(body[0] & 0xFF, body.length - 1);
                String n = new String(body, 1, nLen, StandardCharsets.UTF_8).trim();
                if (!n.isEmpty()) {
                    peer.name = n;
                    if (listener != null) listener.onPeersChanged();
                }
            }
        } else if (type == T_AVATAR) {
            if (body.length >= 2) {
                int aLen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                if (aLen > 0 && aLen <= MAX_AVATAR && body.length >= 2 + aLen) {
                    peer.avatar = Arrays.copyOfRange(body, 2, 2 + aLen);
                    if (listener != null) listener.onPeersChanged();
                }
            }
        } else if (type == T_PUBLIC) {
            DecodedChat dc = decodePublicBody(body);
            if (dc != null) hops.put(dc.msgId, relayCount());
            if (dc != null && listener != null) {
                if (!dc.replyToText.isEmpty() || !dc.replyToId.isEmpty()) {
                    listener.onReply(peer, dc.text, false, dc.msgId, dc.replyToId, dc.replyToAuthor, dc.replyToText);
                } else {
                    listener.onChat(peer, dc.text, false, dc.msgId);
                }
            }
        } else if (type == T_REACTION) {
            if (body.length >= 2) {
                int mLen = body[0] & 0xFF;
                if (body.length >= 1 + mLen + 1) {
                    int eLen = body[1 + mLen] & 0xFF;
                    if (body.length == 1 + mLen + 1 + eLen && mLen > 0 && eLen > 0) {
                        String targetId = new String(body, 1, mLen, StandardCharsets.UTF_8);
                        String emoji = new String(body, 2 + mLen, eLen, StandardCharsets.UTF_8);
                        if (listener != null) listener.onReaction(peer, targetId, emoji, false);
                    }
                }
            }
        }
    }

    private void handlePrivate(byte[] raw) {
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.get(); // T_PRIVATE
        if (b.remaining() < RCPT_LEN + 2) return;
        byte[] toHash = new byte[RCPT_LEN];
        b.get(toHash);
        int sealedLen = b.getShort() & 0xFFFF;
        if (b.remaining() != sealedLen) return;
        byte[] sealed = new byte[sealedLen];
        b.get(sealed);

        if (!Arrays.equals(toHash, id.hash)) return;
        Crypto.Opened opened = Crypto.open(id.priv, id.pub, sealed);
        if (opened == null) return;
        byte[] plain = opened.plaintext;
        if (plain == null || plain.length < 10) return;
        byte[] midBytes = Arrays.copyOfRange(plain, 0, 8);
        String msgId = hex(midBytes);
        if (seenIds.containsKey("p:" + msgId)) return;
        seenIds.put("p:" + msgId, System.currentTimeMillis());

        byte kind = plain[8];
        Peer senderPeer = touchPeer(opened.senderPub, null, null, System.currentTimeMillis());

        if (kind == KIND_TYPING) {
            if (plain.length >= 12) {
                boolean on = plain[9] == 1;
                int pLen = ((plain[10] & 0xFF) << 8) | (plain[11] & 0xFF);
                String preview = plain.length >= 12 + pLen
                        ? new String(plain, 12, pLen, StandardCharsets.UTF_8) : "";
                if (listener != null) listener.onTyping(senderPeer, on, preview);
            }
            return; // ephemeral: no delivered ack, no storage
        }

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

        DecodedChat dc = decodeInnerTail(msgId, kind, Arrays.copyOfRange(plain, 9, plain.length));
        if (dc != null) hops.put(dc.msgId, relayCount());
        if (dc != null && listener != null) {
            if (!dc.replyToText.isEmpty() || !dc.replyToId.isEmpty()) {
                listener.onReply(senderPeer, dc.text, true, dc.msgId, dc.replyToId, dc.replyToAuthor, dc.replyToText);
            } else {
                listener.onChat(senderPeer, dc.text, true, dc.msgId);
            }
            sendDeliveredAck(senderPeer, midBytes);
        }
    }

    private void sendDeliveredAck(Peer to, byte[] midBytes) {
        if (to == null || to.pub == null) return;
        try {
            byte[] sealed = Crypto.seal(id.priv, id.pub, to.pub, midBytes);
            byte[] toHash = Crypto.hash4(to.pub);
            ByteBuffer out = ByteBuffer.allocate(1 + RCPT_LEN + 2 + sealed.length);
            out.put(T_DELIVERED);
            out.put(toHash);
            out.putShort((short) sealed.length);
            out.put(sealed);
            sender.send(toHash, out.array());
        } catch (GeneralSecurityException ignored) {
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
        if (!Arrays.equals(toHash, id.hash)) return;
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

    private byte[] encodePublicBody(String text, String rId, String rAuthor, String rText) {
        byte[] idBytes = new byte[8];
        rng.nextBytes(idBytes);
        byte[] inner = encodeInnerPayload(idBytes, text, rId, rAuthor, rText);
        byte[] out = new byte[8 + inner.length];
        System.arraycopy(idBytes, 0, out, 0, 8);
        System.arraycopy(inner, 0, out, 8, inner.length);
        return out;
    }

    private byte[] encodeInnerPayload(byte[] mid8, String text, String rId, String rAuthor, String rText) {
        byte[] tb = text.getBytes(StandardCharsets.UTF_8);
        boolean hasReply = (rId != null && !rId.isEmpty()) || (rText != null && !rText.isEmpty());
        byte kind = hasReply ? KIND_REPLY : KIND_TEXT;
        byte[] rbId = (rId == null ? "" : rId).getBytes(StandardCharsets.UTF_8);
        byte[] rbAuth = (rAuthor == null ? "" : rAuthor).getBytes(StandardCharsets.UTF_8);
        byte[] rbTxt = (rText == null ? "" : rText).getBytes(StandardCharsets.UTF_8);
        if (rbId.length > 64) rbId = Arrays.copyOf(rbId, 64);
        if (rbAuth.length > 64) rbAuth = Arrays.copyOf(rbAuth, 64);
        if (rbTxt.length > 160) rbTxt = Arrays.copyOf(rbTxt, 160);

        int extra = hasReply ? (2 + rbId.length + 2 + rbAuth.length + 2 + rbTxt.length) : 0;
        ByteBuffer buf = ByteBuffer.allocate(mid8.length + 1 + 2 + tb.length + extra);
        buf.put(mid8);
        buf.put(kind);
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
        return decodeInnerTail(msgId, kind, Arrays.copyOfRange(body, 9, body.length));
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

    private static String shortDigest(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
            return hex(Arrays.copyOf(d, 4));
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(Arrays.hashCode(b));
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) sb.append(String.format("%02x", v));
        return sb.toString();
    }
}