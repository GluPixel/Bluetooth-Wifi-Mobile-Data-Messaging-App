package mesh;

import java.util.*;

/** BLE writes/notifications are small (often ~20-180 bytes). Splits packets into frames and rebuilds them. */
public final class Fragmenter {
    private static final int HDR = 4; // group(2) idx(1) total(1)
    private final int mtu;
    private int nextGroup = new Random().nextInt(65536);
    private static final class Assembly {
        final int total;
        final TreeMap<Integer, byte[]> parts = new TreeMap<>();
        Assembly(int total) { this.total = total; }
    }
    private final Map<String, Assembly> partial = new LinkedHashMap<>();

    public Fragmenter(int mtu) { if (mtu <= HDR) throw new IllegalArgumentException(); this.mtu = mtu; }

    public List<byte[]> split(byte[] data) {
        int per = mtu - HDR, total = (data.length + per - 1) / per;
        if (total == 0) total = 1;
        if (total > 255) throw new IllegalArgumentException("message too large for one packet");
        int g = nextGroup++ & 0xFFFF;
        List<byte[]> out = new ArrayList<>();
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
        if (frame == null || frame.length < HDR || frame.length > mtu) return null;
        int g = ((frame[0] & 0xFF) << 8) | (frame[1] & 0xFF), idx = frame[2] & 0xFF, total = frame[3] & 0xFF;
        if (total == 0 || idx >= total) return null;
        String key = peer + ":" + g;
        Assembly assembly = partial.get(key);
        if (assembly == null) {
            // Bound incomplete assemblies so a noisy or malicious neighbour cannot grow memory forever.
            if (partial.size() >= 128) partial.remove(partial.keySet().iterator().next());
            assembly = new Assembly(total);
            partial.put(key, assembly);
        } else if (assembly.total != total) {
            partial.remove(key);
            return null;
        }
        TreeMap<Integer, byte[]> parts = assembly.parts;
        parts.put(idx, Arrays.copyOfRange(frame, HDR, frame.length));
        if (parts.size() < total) return null;
        partial.remove(key);
        int size = 0; for (byte[] p : parts.values()) size += p.length;
        byte[] whole = new byte[size]; int off = 0;
        for (int i = 0; i < total; i++) {
            byte[] p = parts.get(i);
            if (p == null) return null;
            System.arraycopy(p, 0, whole, off, p.length); off += p.length;
        }
        return whole;
    }
}
