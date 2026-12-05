package mesh;

import java.security.SecureRandom;
import java.util.*;

/**
 * The relay brain, with no Bluetooth or Android code in it. A BLE layer feeds it frames via onFrame()
 * and neighborUp()/neighborDown(), and gives it a Link to send frames on.
 *
 * Private bundles use binary spray-and-wait. A bundle starts with a small copy budget; a relay that
 * has no copy gets a share of it and the rest stays here, so copies stay bounded instead of every
 * phone holding every message. Handing a bundle to the destination itself is always free, so a
 * bundle still arrives once it is next to the phone it is for. Public broadcasts (announces, the
 * public room) still flood and are never stored.
 */
public final class Node {
    public static final int DEFAULT_TTL = 7, SEEN_LIMIT = 4096, STORE_LIMIT = 4096;
    /** Copy budget for a new bundle: 8 in a sparse mesh, 4 once several phones are in range. */
    public static final int BUDGET_SPARSE = 8, BUDGET_DENSE = 4, DENSE_NEIGHBORS = 4;
    /**
     * A relay never drops below two copies, so it can still hand one on. Pure spray-and-wait waits
     * at one copy and only delivers to a destination it meets itself, which never reaches the end of
     * a chain of relays; the floor keeps a single hand-over per relay.
     */
    public static final int BUDGET_FLOOR = 2;
    private static final long STORE_TTL_MS = 60L * 60 * 1000;
    /** Relay buffer per phone. Over this, the least likely bundle (fewest copies left, oldest first) goes. */
    public static final long STORE_BYTES = 10L * 1024 * 1024;

    public interface Link { void send(String peer, byte[] frame); }
    public interface Inbox { void onMessage(Packet p, String from); }
    /** Called when a bundle has been handed to more relays, so the UI can say who is carrying it. */
    public interface Spray { void onSpray(String packetId, int couriers); }

    private static final class Stored {
        final Packet p;
        final long t = System.currentTimeMillis();
        final Set<String> given = new HashSet<String>();
        final int bytes;
        int budget, relays;
        Stored(Packet p, int budget) { this.p = p; this.budget = budget; this.bytes = Packet.HEADER + p.payload.length; }
    }

    public volatile int framesIn, packetsOk, packetsBad;

    private final Routes routes;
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
    // Private bundles we hold for other phones, oldest first. Broadcasts are NOT kept: replaying
    // old announces and photos to every newcomer is what made connections slow.
    private final LinkedHashMap<String, Stored> store = new LinkedHashMap<String, Stored>();
    // routing id -> the link that phone is on, learned from verified packets that arrived directly.
    private final Map<String, String> direct = new HashMap<String, String>();
    private final Map<String, List<String>> directKeys = new HashMap<String, List<String>>();
    private long storeBytes;
    private volatile Spray spray;

    public Node(Routes routes, int defaultFrame, Link link, Inbox inbox) {
        this.routes = routes; this.defaultFrame = defaultFrame; this.link = link; this.inbox = inbox;
        this.frag = new Fragmenter(defaultFrame);
    }

    public void setSprayListener(Spray s) { spray = s; }
    public int stored() { return store.size(); }
    public long storedBytes() { return storeBytes; }
    public int budget() { return neighbors.size() >= DENSE_NEIGHBORS ? BUDGET_DENSE : BUDGET_SPARSE; }

    /** payload is whatever the app wants relayed (already encrypted where needed). Returns the packet id. */
    public String send(byte[] recipient, byte[] payload) {
        byte[] id = new byte[Packet.ID_LEN];
        rnd.nextBytes(id);
        send(id, recipient, payload);
        return hex(id);
    }

    /** Same as send(), with a packet id the caller already chose (so it can be returned right away). */
    public void send(byte[] id, byte[] recipient, byte[] payload) {
        Packet p = new Packet(id, DEFAULT_TTL, recipient, payload);
        seen.add(p.idHex());
        if (p.isBroadcast()) {
            for (String n : neighbors) transmit(n, p);
            return;
        }
        purge();
        Stored s = new Stored(p, budget());
        put(p.idHex(), s);
        offer(s);
    }

    /**
     * One-hop signal (typing). Never stored, never forwarded, so it cannot be replayed to a peer that
     * reconnects later. It goes to the phone's own link when that is known, otherwise to direct
     * neighbours only.
     */
    public void sendEphemeral(byte[] recipient, byte[] payload) {
        byte[] id = new byte[Packet.ID_LEN];
        rnd.nextBytes(id);
        Packet p = new Packet(id, 1, recipient, payload);
        seen.add(p.idHex());
        String to = linkFor(p.recipient);
        if (to != null) transmit(to, p);
        else for (String n : neighbors) transmit(n, p);
    }

    public void neighborUp(String peer) { neighborUp(peer, defaultFrame); }

    /** frameSize = largest single BLE write this link allows (negotiated MTU minus 3). */
    public void neighborUp(String peer, int frameSize) {
        frameSizes.put(peer, frameSize);
        if (!neighbors.add(peer)) return;
        purge();
        for (Stored s : new ArrayList<Stored>(store.values())) offer(s);
    }

    public void setFrameSize(String peer, int frameSize) { if (neighbors.contains(peer)) frameSizes.put(peer, frameSize); }

    public void neighborDown(String peer) {
        neighbors.remove(peer);
        frameSizes.remove(peer);
        Iterator<Map.Entry<String, String>> it = direct.entrySet().iterator();
        while (it.hasNext()) if (it.next().getValue().equals(peer)) it.remove();
    }

    /** A verified packet from this key just arrived straight from that link. */
    public void learnDirect(byte[] pub, String link) {
        if (pub == null || link == null || !neighbors.contains(link)) return;
        String pk = hex(Crypto.hash4(pub));
        List<String> old = directKeys.remove(pk);
        if (old != null) for (String k : old) direct.remove(k);
        long e = Crypto.epoch(System.currentTimeMillis());
        List<String> keys = new ArrayList<String>(4);
        keys.add(pk);
        for (long d = -1; d <= 1; d++) keys.add(hex(Crypto.routeId(pub, e + d)));
        for (String k : keys) direct.put(k, link);
        directKeys.put(pk, keys);
        // Anything held for that phone can now be handed over directly.
        for (Stored s : new ArrayList<Stored>(store.values())) if (linkFor(s.p.recipient) != null) offer(s);
    }

    public void onFrame(String from, byte[] frame) {
        framesIn++;
        byte[] whole = frag.add(from, frame);
        if (whole == null) return;
        Packet p = Packet.decode(whole);
        if (p == null) { packetsBad++; return; }
        if (!seen.add(p.idHex())) return; // already handled
        packetsOk++;
        if (p.isBroadcast()) {
            inbox.onMessage(p, from);
            if (p.ttl <= 1) return; // out of hops
            Packet fwd = p.withTtl(p.ttl - 1);
            for (String n : neighbors) if (!n.equals(from)) transmit(n, fwd);
            return;
        }
        if (routes.isMine(p.recipient)) { inbox.onMessage(p, from); return; }
        if (p.ttl <= 1) return; // out of hops
        purge();
        int hops = DEFAULT_TTL - p.ttl;
        int b = budget() >> Math.min(hops, 16);
        if (b < BUDGET_FLOOR) b = BUDGET_FLOOR;
        Stored s = new Stored(p.withTtl(p.ttl - 1), b);
        s.given.add(from);
        put(s.p.idHex(), s);
        offer(s);
    }

    /**
     * Direct delivery first (free), then hand the bundle to relays that have no copy: each one takes
     * floor(budget/2) and this phone keeps ceil(budget/2), until one copy is left.
     */
    private void offer(Stored s) {
        String dest = linkFor(s.p.recipient);
        if (dest != null && s.given.add(dest)) transmit(dest, s.p);
        boolean more = false;
        for (String n : neighbors) {
            if (s.budget <= 1) break;
            if (!s.given.add(n)) continue;
            transmit(n, s.p);
            s.budget = (s.budget + 1) / 2;
            s.relays++;
            more = true;
        }
        if (more) {
            Spray sp = spray;
            if (sp != null) sp.onSpray(s.p.idHex(), s.relays);
        }
    }

    private String linkFor(byte[] rcpt) {
        String l = direct.get(hex(rcpt));
        return l != null && neighbors.contains(l) ? l : null;
    }

    private void put(String id, Stored s) {
        Stored old = store.remove(id);
        if (old != null) storeBytes -= old.bytes;
        store.put(id, s);
        storeBytes += s.bytes;
        while (!store.isEmpty() && (store.size() > STORE_LIMIT || storeBytes > STORE_BYTES)) evict();
    }

    /** Over a limit: drop the bundle with the fewest copies left; among equals, the oldest. */
    private void evict() {
        String victim = null;
        Stored vs = null;
        for (Map.Entry<String, Stored> e : store.entrySet()) {
            Stored c = e.getValue();
            if (vs == null || c.budget < vs.budget) { victim = e.getKey(); vs = c; }
        }
        if (victim == null) return;
        store.remove(victim);
        storeBytes -= vs.bytes;
    }

    private void purge() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Stored>> it = store.entrySet().iterator();
        while (it.hasNext()) {
            Stored s = it.next().getValue();
            if (now - s.t > STORE_TTL_MS) { it.remove(); storeBytes -= s.bytes; }
        }
    }

    private void transmit(String peer, Packet p) {
        Integer size = frameSizes.get(peer);
        for (byte[] f : frag.split(p.encode(), size == null ? defaultFrame : size)) link.send(peer, f);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) sb.append(String.format("%02x", v));
        return sb.toString();
    }
}