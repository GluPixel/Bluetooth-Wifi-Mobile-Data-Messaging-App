package mesh;

import java.util.*;

/** BLE frames are small. Splits packets into frames (any size per call) and rebuilds them on the other side. */
public final class Fragmenter {
    private static final int HDR = 4; // group(2) idx(1) total(1)
    private static final long STALE_MS = 30_000;
    private static final int MAX_PARTIAL = 64;
    private final int defaultFrame;
    private int nextGroup = new Random().nextInt(65536);

    private static final class Partial {
        final TreeMap<Integer, byte[]> parts = new TreeMap<Integer, byte[]>();
        final int total;
        final long created = System.currentTimeMillis();
        Partial(int total) { this.total = total; }
    }
    private final Map<String, Partial> partial = new LinkedHashMap<String, Partial>();

    public Fragmenter(int frame) {
        if (frame <= HDR) throw new IllegalArgumentException();
        this.defaultFrame = frame;
    }

    public List<byte[]> split(byte[] data) { return split(data, defaultFrame); }

    /** frame = max bytes per BLE write, including our 4-byte header. Receivers don't need to know it. */
    public List<byte[]> split(byte[] data, int frame) {
        if (frame <= HDR) throw new IllegalArgumentException();
        int per = frame - HDR, total = (data.length + per - 1) / per;
        if (total == 0) total = 1;
        if (total > 255) throw new IllegalArgumentException("message too large for one packet");
        int g = nextGroup++ & 0xFFFF;
        List<byte[]> out = new ArrayList<byte[]>();
        for (int i = 0; i < total; i++) {
            int off = i * per, n = Math.min(per, data.length - off);
            byte[] f = new byte[HDR + n];
            f[0] = (byte) (g >> 8); f[1] = (byte) g; f[2] = (byte) i; f[3] = (byte) total;
            System.arraycopy(data, off, f, HDR, n);
            out.add(f);
        }
        return out;
    }

    /** Returns the whole packet bytes once the last piece from this peer arrives, else null. */
    public byte[] add(String peer, byte[] frame) {
        if (frame == null || frame.length <= HDR) return null;
        long now = System.currentTimeMillis();
        purgeStale(now);
        int g = ((frame[0] & 0xFF) << 8) | (frame[1] & 0xFF);
        int idx = frame[2] & 0xFF;
        int total = frame[3] & 0xFF;
        if (total == 0 || idx >= total) return null;
        String key = peer + ":" + g;
        Partial p = partial.get(key);
        if (p == null) {
            if (partial.size() >= MAX_PARTIAL) {
                Iterator> oldest = partial.entrySet().iterator();
                if (oldest.hasNext()) {
                    oldest.next();
                    oldest.remove();
                }
            }
            p = new Partial(total);
            partial.put(key, p);
        } else if (p.total != total) {
            partial.remove(key);
            return null;
        }
        p.parts.put(idx, Arrays.copyOfRange(frame, HDR, frame.length));
        if (p.parts.size() < p.total) return null;
        partial.remove(key);
        int size = 0;
        for (int i = 0; i < p.total; i++) {
            byte[] part = p.parts.get(i);
            if (part == null) return null;
            size += part.length;
        }
        byte[] whole = new byte[size];
        int off = 0;
        for (int i = 0; i < p.total; i++) {
            byte[] part = p.parts.get(i);
            System.arraycopy(part, 0, whole, off, part.length);
            off += part.length;
        }
        return whole;
    }

    /** Half-received messages (a frame got lost) must not pile up or get mixed with later ones. */
    private void purgeStale(long now) {
        if (partial.isEmpty()) return;
        Iterator<Partial> it = partial.values().iterator();
        while (it.hasNext()) {
            if (now - it.next().created > STALE_MS) it.remove();
        }
    }
}