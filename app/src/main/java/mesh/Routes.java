package mesh;

import java.util.Arrays;

/**
 * Who this phone is on the wire. Routing ids rotate every 15 minutes, so packets cannot be tied to
 * one phone by their address. The ids of the previous and the next epoch are accepted too, which
 * covers two phones whose clocks differ by up to 15 minutes. Older builds route on the static
 * 4-byte hash; that stays valid so they can still be reached.
 */
public final class Routes {
    private final Identity id;
    private final Ephemeral eph;

    public Routes(Identity id) { this(id, new Ephemeral()); }
    public Routes(Identity id, Ephemeral eph) { this.id = id; this.eph = eph; }

    public Identity identity() { return id; }
    public Ephemeral ephemeral() { return eph; }

    public boolean isMine(byte[] rcpt) {
        if (rcpt == null || rcpt.length != Packet.RCPT_LEN) return false;
        if (Arrays.equals(rcpt, id.hash)) return true;
        long e = Crypto.epoch(System.currentTimeMillis());
        for (long d = -1; d <= 1; d++) {
            if (Arrays.equals(rcpt, Crypto.routeId(id.pub, e + d))) return true;
        }
        for (Ephemeral.Key k : eph.all()) {
            if (Arrays.equals(rcpt, Crypto.routeId(k.pub, k.epoch))) return true;
        }
        return false;
    }
}