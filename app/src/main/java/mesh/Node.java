package mesh;

import java.security.SecureRandom;
import java.util.*;

/**
 * The relay brain, with no Bluetooth or Android code in it. A BLE layer feeds it frames via onFrame()
 * and neighborUp()/neighborDown(), and gives it a Link to send frames on.
 */
public final class Node {
    public static final int DEFAULT_TTL = 7, SEEN_LIMIT = 4096, STORE_LIMIT = 256;
    private static final long STORE_TTL_MS = 60L * 60 * 1000;

    public interface Link { void send(String peer, byte[] frame); }
    public interface Inbox { void onMessage(Packet p); }

    private static final class Stored {
        final Packet p; final long t = System.currentTimeMillis();
        Stored(Packet p) { this.p = p; }
    }

    public volatile int framesIn, packetsOk, packetsBad;

    private final byte[] myHash;
    private final int defaultFrame;
    private final Link link;
    private final Inbox inbox;
    private final Fragmenter frag;
    private final SecureRandom rnd = new SecureRandom();
    private final Set<String> neighbors = new LinkedHashSet<String>();
    private final Map<String, Integer> frameSizes = new HashMap<String, Integer>();
    private final Set<String> seen = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > SEEN_LIMIT; }
    });
    // Private messages we hold for phones we haven't met yet. Broadcasts are NOT kept: replaying
    // old announces and photos to every newcomer is what made connections slow.
    private final Map<String, Stored> store = new LinkedHashMap<String, Stored>() {
        protected boolean removeEldestEntry(Map.Entry<String, Stored> e) { return size() > STORE_LIMIT; }
    };

    public Node(byte[] myHash, int defaultFrame, Link link, Inbox inbox) {
        this.myHash = myHash; this.defaultFrame = defaultFrame; this.link = link; this.inbox = inbox;
        this.frag = new Fragmenter(defaultFrame);
    }

    /** payload is whatever the app wants relayed (already encrypted where needed). */
    public void send(byte[] recipient, byte[] payload) {
        byte[] id = new byte[Packet.ID_LEN]; rnd.nextBytes(id);
        Packet p = new Packet(id, DEFAULT_TTL, recipient, payload);
        seen.add(p.idHex());
        if (!p.isBroadcast()) store.put(p.idHex(), new Stored(p));
        for (String n : neighbors) transmit(n, p);
    }

    /**
     * One-hop signal (typing, presence). Never stored, never forwarded, so it cannot be replayed to a
     * peer that reconnects later. Only direct neighbours see it.
     */
    public void sendEphemeral(byte[] recipient, byte[] payload) {
        byte[] id = new byte[Packet.ID_LEN]; rnd.nextBytes(id);
        Packet p = new Packet(id, 1, recipient, payload);
        seen.add(p.idHex());
        for (String n : neighbors) transmit(n, p);
    }

    public void neighborUp(String peer) { neighborUp(peer, defaultFrame); }

    /** frameSize = largest single BLE write this link allows (negotiated MTU minus 3). */
    public void neighborUp(String peer, int frameSize) {
        frameSizes.put(peer, frameSize);
        if (!neighbors.add(peer)) return;
        long now = System.currentTimeMillis();
        for (Stored s : new ArrayList<Stored>(store.values())) if (now - s.t < STORE_TTL_MS) transmit(peer, s.p);
    }

    public void setFrameSize(String peer, int frameSize) { if (neighbors.contains(peer)) frameSizes.put(peer, frameSize); }

    public void neighborDown(String peer) { neighbors.remove(peer); frameSizes.remove(peer); }

    public void onFrame(String from, byte[] frame) {
        framesIn++;
        byte[] whole = frag.add(from, frame);
        if (whole == null) return;
        Packet p = Packet.decode(whole);
        if (p == null) { packetsBad++; return; }
        if (!seen.add(p.idHex())) return; // already handled
        packetsOk++;
        boolean mine = Arrays.equals(p.recipient, myHash);
        if (mine || p.isBroadcast()) inbox.onMessage(p);
        if (mine || p.ttl <= 1) return; // delivered, or out of hops
        Packet fwd = p.withTtl(p.ttl - 1);
        if (!fwd.isBroadcast()) store.put(fwd.idHex(), new Stored(fwd));
        for (String n : neighbors) if (!n.equals(from)) transmit(n, fwd);
    }

    private void transmit(String peer, Packet p) {
        Integer size = frameSizes.get(peer);
        for (byte[] f : frag.split(p.encode(), size == null ? defaultFrame : size)) link.send(peer, f);
    }
}
