import mesh.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.*;

/**
 * Runs the mesh core (no Android, no Bluetooth) as a small network of phones in memory and checks
 * the behaviour the app relies on: direct and relayed private messages, spray-and-wait budgets,
 * first-contact pairing, rotating routing ids, typing signals, the public room and the old protocol.
 *
 *   javac -d out tools/MeshSim.java app/src/main/java/mesh/*.java
 *   java -cp out MeshSim
 */
public class MeshSim {
    static final Deque<Runnable> queue = new ArrayDeque<Runnable>();
    static int failures = 0, checks = 0;

    static void drain() { while (!queue.isEmpty()) queue.poll().run(); }

    static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    static final class Phone {
        final String label, name;
        final Identity id;
        final Routes routes;
        final Node node;
        final Messenger msg;
        final Map<String, Phone> links = new LinkedHashMap<String, Phone>();
        final List<String> chat = new ArrayList<String>();      // fp|text|private|mid
        final List<String> replies = new ArrayList<String>();   // fp|replyToId|replyToAuthor|replyToText|text
        final List<String> reactions = new ArrayList<String>();
        final List<String> delivered = new ArrayList<String>();
        final List<String> typing = new ArrayList<String>();
        final List<String> paired = new ArrayList<String>();    // provisionalFp -> contactFp
        final Map<String, Integer> couriers = new HashMap<String, Integer>();
        final List<byte[]> framesOut = new ArrayList<byte[]>();
        final List<Packet> rawIn = new ArrayList<Packet>();
        boolean rawInbox;

        Phone(String label, String name) throws Exception {
            this.label = label;
            this.name = name;
            id = Identity.generate();
            routes = new Routes(id);
            node = new Node(routes, 20, new Node.Link() {
                public void send(String peer, byte[] frame) {
                    final Phone to = links.get(peer);
                    if (to == null) throw new IllegalStateException(label + " has no link " + peer);
                    framesOut.add(frame);
                    final String from = "c:" + label;
                    queue.add(new Runnable() { public void run() { to.node.onFrame(from, frame); } });
                }
            }, new Node.Inbox() {
                public void onMessage(Packet p, String from) {
                    if (rawInbox) rawIn.add(p);
                    else msg.onPacket(p, from);
                }
            });
            node.setSprayListener(new Node.Spray() {
                public void onSpray(String packetId, int n) { couriers.put(packetId, n); }
            });
            msg = new Messenger(routes, name, null, new Messenger.Sender() {
                public String send(byte[] recipient, byte[] payload) { return node.send(recipient, payload); }
                public void sendEphemeral(byte[] recipient, byte[] payload) { node.sendEphemeral(recipient, payload); }
                public void directLink(byte[] pub, String link) { node.learnDirect(pub, link); }
            }, new Messenger.Listener() {
                public void onPeersChanged() {}
                public void onChat(Messenger.Peer from, String text, boolean isPrivate, String msgId) {
                    chat.add(from.fingerprint + "|" + text + "|" + isPrivate + "|" + msgId);
                }
                public void onReply(Messenger.Peer from, String text, boolean isPrivate, String msgId,
                                    String replyToId, String replyToAuthor, String replyToText) {
                    replies.add(from.fingerprint + "|" + replyToId + "|" + replyToAuthor + "|" + replyToText + "|" + text);
                }
                public void onDelivered(String msgId) { delivered.add(msgId); }
                public void onReaction(Messenger.Peer from, String targetMsgId, String emoji, boolean isPrivate) {
                    reactions.add(from.fingerprint + "|" + targetMsgId + "|" + emoji + "|" + isPrivate);
                }
                public void onTyping(Messenger.Peer from, boolean typing, String preview) {
                    Phone.this.typing.add(from.fingerprint + "|" + typing + "|" + preview);
                }
                public void onPaired(String provisionalFp, Messenger.Peer contact) {
                    paired.add(provisionalFp + "->" + contact.fingerprint);
                }
            });
        }

        Messenger.Peer peer(String fp) {
            for (Messenger.Peer p : msg.peers()) if (p.fingerprint.equals(fp)) return p;
            return null;
        }

        String nameOf(String fp) {
            Messenger.Peer p = peer(fp);
            return p == null ? null : p.name;
        }

        boolean sawChat(String text) {
            for (String c : chat) if (c.contains("|" + text + "|")) return true;
            return false;
        }

        void announce() { msg.announce(); drain(); }
    }

    static void connect(Phone a, Phone b) {
        a.links.put("c:" + b.label, b);
        b.links.put("c:" + a.label, a);
        a.node.neighborUp("c:" + b.label, 20);
        b.node.neighborUp("c:" + a.label, 20);
        drain();
        a.announce();
        b.announce();
    }

    static void know(Phone a, Phone b) {
        a.msg.restorePeers(Collections.singletonList(new Messenger.Peer(b.id.pub, "unknown", null, 0L)));
    }

    static String send(Phone a, String toFp, String text) {
        Messenger.Peer p = a.peer(toFp);
        if (p == null) throw new IllegalStateException(a.label + " does not know " + toFp);
        String mid = a.msg.sendPrivateReply(p, text, "", "", "");
        drain();
        return mid;
    }

    static int idSeq = 100;
    static byte[] newId() {
        byte[] id = new byte[8];
        new Random(idSeq++).nextBytes(id);
        return id;
    }

    static byte[] textInner(byte[] mid8, String text) {
        byte[] tb = text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(8 + 1 + 2 + tb.length);
        b.put(mid8); b.put((byte) 1); b.putShort((short) tb.length); b.put(tb);
        return b.array();
    }

    static byte[] privatePayload(Identity from, byte[] toPub, byte[] toHash, byte[] inner) throws Exception {
        byte[] sealed = Crypto.seal(from.priv, from.pub, toPub, inner);
        ByteBuffer out = ByteBuffer.allocate(1 + 4 + 2 + sealed.length);
        out.put((byte) 3); out.put(toHash); out.putShort((short) sealed.length); out.put(sealed);
        return out.array();
    }

    static byte[] v1Signed(byte type, Identity signer, byte[] body, boolean twoByteLen) throws Exception {
        ByteBuffer b;
        if (twoByteLen) {
            b = ByteBuffer.allocate(1 + 65 + 4 + 2 + body.length);
            b.put(type); b.put(signer.pub); b.putInt((int) (System.currentTimeMillis() / 1000L));
            b.putShort((short) body.length); b.put(body);
        } else {
            b = ByteBuffer.allocate(1 + 65 + 4 + body.length);
            b.put(type); b.put(signer.pub); b.putInt((int) (System.currentTimeMillis() / 1000L));
            b.put(body);
        }
        byte[] unsigned = b.array();
        byte[] sig = Crypto.sign(signer.priv, unsigned);
        return Crypto.concat(unsigned, new byte[]{(byte) sig.length}, sig);
    }

    static byte[] nameBody(String name) {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        return Crypto.concat(new byte[]{(byte) nb.length}, nb);
    }
    static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }

    /** Everything a phone put on the air, with the 4-byte fragment headers taken out. */
    static byte[] allBytes(Phone p) {
        int n = 0;
        for (byte[] f : p.framesOut) n += f.length - 4;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] f : p.framesOut) { System.arraycopy(f, 4, out, o, f.length - 4); o += f.length - 4; }
        return out;
    }

    static int maxCouriers(Phone p) {
        int m = 0;
        for (Integer v : p.couriers.values()) if (v > m) m = v;
        return m;
    }

    static Messenger.Peer provisional(Phone p) {
        for (Messenger.Peer q : p.msg.peers()) if (q.provisional) return q;
        return null;
    }

    static void direct() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob");
        know(a, b); know(b, a);
        connect(a, b);
        String mid = send(a, b.id.fingerprint(), "hello Bob");
        check("direct: B received the message", b.sawChat("hello Bob"));
        check("direct: A got the arrival receipt", a.delivered.contains(mid));
        check("direct: B sees 0 relays", b.msg.hopsFor(mid) == 0);
    }

    static void relayed() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob"), c = new Phone("C", "Cy");
        know(a, c); know(c, a);
        connect(a, b); connect(b, c);
        String mid = send(a, c.id.fingerprint(), "through B");
        check("relayed: C received the message", c.sawChat("through B"));
        check("relayed: C sees 1 relay", c.msg.hopsFor(mid) == 1);
        check("relayed: A got the arrival receipt", a.delivered.contains(mid));
        check("relayed: A handed the bundle to 1 courier", maxCouriers(a) == 1);
    }

    static void spray() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob"), c = new Phone("C", "Cy"),
              d = new Phone("D", "Dee"), e = new Phone("E", "Eve");
        know(a, e); know(e, a);
        connect(a, b); connect(a, c); connect(a, d); connect(d, e);
        String mid = send(a, e.id.fingerprint(), "sprayed");
        check("spray: E received the message", e.sawChat("sprayed"));
        check("spray: A handed copies to 3 couriers", maxCouriers(a) == 3);
        check("spray: A got the arrival receipt back through D", a.delivered.contains(mid));
    }

    static void chain() throws Exception {
        Phone[] p = new Phone[6];
        String[] names = {"Ada", "Bob", "Cy", "Dee", "Eve", "Fay"};
        for (int i = 0; i < 6; i++) p[i] = new Phone("P" + i, names[i]);
        know(p[0], p[5]); know(p[5], p[0]);
        for (int i = 0; i < 5; i++) connect(p[i], p[i + 1]);
        String mid = send(p[0], p[5].id.fingerprint(), "down the chain");
        check("chain: F received the message", p[5].sawChat("down the chain"));
        check("chain: F sees 4 relays", p[5].msg.hopsFor(mid) == 4);
    }

    static void typing() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob"), c = new Phone("C", "Cy");
        know(a, b); know(b, a);
        connect(a, b); connect(a, c);
        int held = c.node.stored();
        a.msg.sendTyping(a.peer(b.id.fingerprint()), true, "");
        drain();
        check("typing: B saw the masked signal", b.typing.size() == 1 && b.typing.get(0).endsWith("|true|"));
        check("typing: C, one hop away, saw nothing", c.typing.isEmpty());
        check("typing: nothing was stored for replay", c.node.stored() == held);
        check("typing: no arrival receipt for a typing signal", a.delivered.isEmpty());
        a.msg.sendTyping(a.peer(b.id.fingerprint()), true, "hel");
        drain();
        check("typing: live preview arrives when the sender opts in", b.typing.get(1).endsWith("|hel"));
        a.msg.sendTyping(a.peer(b.id.fingerprint()), false, "");
        drain();
        check("typing: stop signal arrives", b.typing.get(2).endsWith("|false|"));
    }

    static void pairing() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob");
        connect(a, b);
        Messenger.Peer prov = provisional(a);
        check("pairing: A sees B as an unknown nearby phone", prov != null && prov.name.startsWith("Nearby "));
        check("pairing: B's long-term key is not known to A yet", a.peer(b.id.fingerprint()) == null);
        a.msg.sendPrivateReply(prov, "hi there", "", "", "");
        drain();
        check("pairing: B received the first message", b.sawChat("hi there"));
        check("pairing: B learned A's name from the sealed message", "Ada".equals(b.nameOf(a.id.fingerprint())));
        check("pairing: A was told which identity answered",
                a.paired.size() == 1 && a.paired.get(0).equals(prov.fingerprint + "->" + b.id.fingerprint()));
        check("pairing: A learned B's name", "Bob".equals(a.nameOf(b.id.fingerprint())));
        String mid2 = send(a, b.id.fingerprint(), "now as a contact");
        check("pairing: a normal private message follows", b.sawChat("now as a contact"));
        String mid3 = send(b, a.id.fingerprint(), "reply from B");
        check("pairing: the reply arrives", a.sawChat("reply from B"));
        check("pairing: arrival receipts both ways", a.delivered.contains(mid2) && b.delivered.contains(mid3));
        boolean leaked = contains(allBytes(a), a.id.pub) || contains(allBytes(a), "Ada".getBytes(StandardCharsets.UTF_8))
                || contains(allBytes(b), b.id.pub) || contains(allBytes(b), "Bob".getBytes(StandardCharsets.UTF_8));
        check("privacy: no long-term key and no nickname went out in cleartext", !leaked);
    }

    static void routing() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob");
        know(a, b); know(b, a);
        connect(a, b);
        a.framesOut.clear();
        send(a, b.id.fingerprint(), "rotating");
        byte[] first = a.framesOut.get(0);
        byte[] rcpt = Arrays.copyOfRange(first, 4 + 1 + 1 + 8, 4 + 1 + 1 + 8 + 4);
        long e = Crypto.epoch(System.currentTimeMillis());
        check("routing: the recipient id is the rotating one", Arrays.equals(rcpt, Crypto.routeId(b.id.pub, e)));
        check("routing: the recipient id is not the static hash", !Arrays.equals(rcpt, Crypto.hash4(b.id.pub)));

        byte[] mid8 = new byte[8];
        new Random(1).nextBytes(mid8);
        a.node.send(newId(), Crypto.routeId(b.id.pub, e - 1),
                privatePayload(a.id, b.id.pub, Crypto.routeId(b.id.pub, e - 1), textInner(mid8, "previous epoch")));
        drain();
        check("routing: the previous epoch's id still arrives (clock tolerance)", b.sawChat("previous epoch"));

        byte[] mid9 = new byte[8];
        new Random(2).nextBytes(mid9);
        a.node.send(newId(), Crypto.routeId(b.id.pub, e - 5),
                privatePayload(a.id, b.id.pub, Crypto.routeId(b.id.pub, e - 5), textInner(mid9, "stale id")));
        drain();
        check("routing: an id five epochs old is dropped", !b.sawChat("stale id"));
    }

    static void legacy() throws Exception {
        Phone n = new Phone("N", "New"), l = new Phone("L", "Old");
        l.rawInbox = true;
        connect(n, l);
        byte[] oldAnnounce = v1Signed((byte) 1, l.id, nameBody("OldPhone"), false);
        l.node.send(newId(), null, oldAnnounce);
        drain();
        check("legacy: N lists the old phone with its name", "OldPhone".equals(n.nameOf(l.id.fingerprint())));
        Messenger.Peer lp = n.peer(l.id.fingerprint());
        check("legacy: the old phone is flagged", lp != null && lp.legacy);

        byte[] mid8 = new byte[8];
        new Random(3).nextBytes(mid8);
        l.node.send(newId(), Crypto.hash4(n.id.pub),
                privatePayload(l.id, n.id.pub, Crypto.hash4(n.id.pub), textInner(mid8, "from the old build")));
        drain();
        check("legacy: N received a private message on the static id", n.sawChat("from the old build"));

        l.rawIn.clear();
        send(n, l.id.fingerprint(), "back to the old build");
        boolean got = false;
        for (Packet p : l.rawIn) {
            if (!Arrays.equals(p.recipient, Crypto.hash4(l.id.pub))) continue;
            byte[] sealed = Arrays.copyOfRange(p.payload, 1 + 4 + 2, p.payload.length);
            Crypto.Opened o = Crypto.open(l.id.priv, l.id.pub, sealed);
            if (o != null) {
                String t = new String(o.plaintext, 11, o.plaintext.length - 11, StandardCharsets.UTF_8);
                if (t.equals("back to the old build")) got = true;
            }
        }
        check("legacy: N's reply uses the static id and opens on the old phone", got);

        n.msg.setLegacyVisible(true);
        n.framesOut.clear();
        n.announce();
        check("legacy: with the setting on, the announce carries the key for old builds", contains(allBytes(n), n.id.pub));
    }

    static void buffer() throws Exception {
        Node.Link sink = new Node.Link() { public void send(String peer, byte[] frame) {} };
        Node.Inbox drop = new Node.Inbox() { public void onMessage(Packet p, String from) {} };
        Node n = new Node(new Routes(Identity.generate()), 20, sink, drop);
        for (int i = 0; i < 5000; i++) n.send(new byte[4], new byte[300]);
        check("buffer: at most " + Node.STORE_LIMIT + " bundles are held", n.stored() <= Node.STORE_LIMIT);
        Node big = new Node(new Routes(Identity.generate()), 20, sink, drop);
        for (int i = 0; i < 4096; i++) big.send(new byte[4], new byte[3000]);
        check("buffer: the relay buffer stays under 10 MB", big.storedBytes() <= Node.STORE_BYTES && big.stored() < 4096);
    }

    static void publicRoom() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob");
        connect(a, b);
        a.msg.sendPublicReply("hello room", "", "", "");
        drain();
        check("public: B sees it from an unknown nearby phone",
                b.chat.size() == 1 && b.chat.get(0).contains("|hello room|false|"));
        Messenger.Peer prov = provisional(a);
        a.msg.sendPrivateReply(prov, "pair me", "", "", "");
        drain();
        a.msg.sendPublicReply("second", "", "", "");
        drain();
        boolean named = false;
        for (String c : b.chat) if (c.startsWith(a.id.fingerprint() + "|second|false|")) named = true;
        check("public: after pairing B sees the contact's name", named);
        String pubMid = b.chat.get(1).split("\\|")[3];
        a.msg.sendReaction(null, pubMid, "\uD83D\uDC4D");
        drain();
        check("public: the reaction arrives", b.reactions.size() == 1 && b.reactions.get(0).contains("\uD83D\uDC4D"));
        String fixed = a.msg.newMessageId();
        a.msg.sendPrivateReply(prov, "only once", "", "", "", fixed);
        drain();
        a.msg.sendPrivateReply(prov, "only once", "", "", "", fixed);
        drain();
        int count = 0;
        for (String c : b.chat) if (c.contains("|only once|")) count++;
        check("retry: the same message id is delivered once", count == 1);
    }

    static void forgery() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob");
        know(b, a);
        connect(a, b);
        long before = b.peer(a.id.fingerprint()).lastSeen;
        KeyPair kp = Crypto.newKeyPair();
        Identity attacker = Identity.generate();
        long e = Crypto.epoch(System.currentTimeMillis());
        ByteBuffer buf = ByteBuffer.allocate(1 + 1 + 8 + 8 + 65 + 4 + 2);
        buf.put((byte) 1); buf.put((byte) 2); buf.putLong(e);
        buf.put(Crypto.epochTag(a.id.pub, e));
        buf.put(Crypto.pubBytes(kp.getPublic()));
        buf.putInt((int) (System.currentTimeMillis() / 1000L));
        buf.putShort((short) 0);
        byte[] unsigned = buf.array();
        byte[] sig = Crypto.sign(attacker.priv, unsigned);
        a.node.send(newId(), null, Crypto.concat(unsigned, new byte[]{(byte) sig.length}, sig));
        drain();
        check("forgery: an announce with a contact's tag but the wrong signature is dropped",
                b.peer(a.id.fingerprint()).lastSeen == before);
    }

    static void profile() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob");
        know(a, b); know(b, a);
        connect(a, b);
        check("profile: B learned A's name over the sealed channel", "Ada".equals(b.nameOf(a.id.fingerprint())));
        a.msg.setProfile("Ada L.", null);
        drain();
        check("profile: a rename reaches the contact next to us", "Ada L.".equals(b.nameOf(a.id.fingerprint())));
    }

    static void storeAndForward() throws Exception {
        Phone a = new Phone("A", "Ada"), b = new Phone("B", "Bob"), c = new Phone("C", "Cy");
        know(a, c); know(c, a);
        connect(a, b);
        String mid = send(a, c.id.fingerprint(), "wait for me");
        check("store: C has not received it yet", !c.sawChat("wait for me"));
        connect(b, c);
        check("store: C receives it once it joins the mesh", c.sawChat("wait for me"));
        check("store: the arrival receipt reaches A", a.delivered.contains(mid));
    }

    interface Test { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        Test[] tests = {
            MeshSim::direct, MeshSim::relayed, MeshSim::spray, MeshSim::chain, MeshSim::typing,
            MeshSim::pairing, MeshSim::routing, MeshSim::legacy, MeshSim::buffer, MeshSim::publicRoom,
            MeshSim::forgery, MeshSim::profile, MeshSim::storeAndForward,
        };
        for (Test t : tests) {
            try {
                t.run();
            } catch (Throwable e) {
                failures++;
                System.out.println("FAIL  " + e);
                e.printStackTrace(System.out);
            }
        }
        System.out.println((failures == 0 ? "ALL PASS" : failures + " FAILED") + " (" + checks + " checks)");
        System.exit(failures == 0 ? 0 : 1);
    }
}