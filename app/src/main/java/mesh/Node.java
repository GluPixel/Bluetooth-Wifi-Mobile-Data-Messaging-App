package mesh;

import java.security.SecureRandom;
import java.util.*;

/**
 * The relay brain, with no Bluetooth or Android code in it. A BLE layer feeds it frames via onFrame()
 * and neighborUp()/neighborDown(), and gives it a Link to send frames on.
 */
public final class Node {
    public static final int DEFAULT_TTL = 7, SEEN_LIMIT = 4096, STORE_LIMIT = 512;

    public interface Link { void send(String peer, byte[] frame); }
    public interface Inbox { void onMessage(Packet p); }

    private final byte[] myHash;
    private final Link link;
    private final Inbox inbox;
    private final Fragmenter frag;
    private final SecureRandom rnd = new SecureRandom();
    private final Set<String> neighbors = new LinkedHashSet<>();
    private final Set<String> seen = Collections.newSetFromMap(new LinkedHashMap<>() {
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > SEEN_LIMIT; }
    });
    // Packets we would forward to anyone new we meet (store-and-forward), oldest dropped first.
    private final Map<String, Packet> store = new LinkedHashMap<>() {
        protected boolean removeEldestEntry(Map.Entry<String, Packet> e) { return size() > STORE_LIMIT; }
    };

    public Node(byte[] myHash, int mtu, Link link, Inbox inbox) {
        this.myHash = myHash; this.link = link; this.inbox = inbox; this.frag = new Fragmenter(mtu);
    }

    /** payload must already be encrypted for the recipient. */
    public void send(byte[] recipient, byte[] payload) {
        byte[] id = new byte[Packet.ID_LEN]; rnd.nextBytes(id);
        Packet p = new Packet(id, DEFAULT_TTL, recipient, payload);
        seen.add(p.idHex());
        store.put(p.idHex(), p);
        for (String n : neighbors) transmit(n, p);
    }

    public void neighborUp(String peer) {
        if (!neighbors.add(peer)) return;
        for (Packet p : new ArrayList<>(store.values())) transmit(peer, p);
    }

    public void neighborDown(String peer) { neighbors.remove(peer); }

    public void onFrame(String from, byte[] frame) {
        byte[] whole = frag.add(from, frame);
        if (whole == null) return;
        Packet p = Packet.decode(whole);
        if (p == null || !seen.add(p.idHex())) return; // junk or already handled
        boolean mine = Arrays.equals(p.recipient, myHash);
        if (mine || p.isBroadcast()) inbox.onMessage(p);
        if (mine || p.ttl <= 1) return; // delivered, or out of hops
        Packet fwd = p.withTtl(p.ttl - 1);
        store.put(fwd.idHex(), fwd);
        for (String n : neighbors) if (!n.equals(from)) transmit(n, fwd);
    }

    private void transmit(String peer, Packet p) {
        for (byte[] f : frag.split(p.encode())) link.send(peer, f);
    }
}
