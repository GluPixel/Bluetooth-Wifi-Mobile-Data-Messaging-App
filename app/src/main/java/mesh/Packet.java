package mesh;

import java.nio.ByteBuffer;

/** One mesh message. payload is already end-to-end encrypted by the app; relays never read it. */
public final class Packet {
    public static final int ID_LEN = 8, RCPT_LEN = 4, HEADER = 1 + 1 + ID_LEN + RCPT_LEN + 2;
    public static final byte[] BROADCAST = new byte[RCPT_LEN];

    public final byte[] id;
    public final int ttl;
    public final byte[] recipient; // short hash of recipient's public key; all zeros = everyone nearby
    public final byte[] payload;

    public Packet(byte[] id, int ttl, byte[] recipient, byte[] payload) {
        this.id = id; this.ttl = ttl; this.payload = payload;
        // null (or a wrong-sized) recipient means "everyone nearby". Normalising here means a
        // broadcast can never crash the sender or be mistaken for a private message.
        this.recipient = (recipient == null || recipient.length != RCPT_LEN) ? BROADCAST.clone() : recipient;
    }

    public String idHex() {
        StringBuilder s = new StringBuilder();
        for (byte x : id) s.append(String.format("%02x", x));
        return s.toString();
    }
    public boolean isBroadcast() { return java.util.Arrays.equals(recipient, BROADCAST); }
    public Packet withTtl(int t) { return new Packet(id, t, recipient, payload); }

    public byte[] encode() {
        ByteBuffer b = ByteBuffer.allocate(HEADER + payload.length);
        b.put((byte) 1).put((byte) ttl).put(id).put(recipient).putShort((short) payload.length).put(payload);
        return b.array();
    }

    public static Packet decode(byte[] raw) {
        if (raw.length < HEADER || raw[0] != 1) return null; // unknown version: ignore
        ByteBuffer b = ByteBuffer.wrap(raw);
        b.get();
        int ttl = b.get() & 0xFF;
        byte[] id = new byte[ID_LEN]; b.get(id);
        byte[] rc = new byte[RCPT_LEN]; b.get(rc);
        int len = b.getShort() & 0xFFFF;
        if (b.remaining() != len) return null; // truncated or corrupt
        byte[] pl = new byte[len]; b.get(pl);
        return new Packet(id, ttl, rc, pl);
    }
}
