# MeshChat implementation plan

## Research round 2 decisions (Part 1: UI and BLE)

### Typing indicators: opt-in, masked by default, per-chat off switch

- Evidence (CHI 2023, dl.acm.org/doi/full/10.1145/3544548.3581248): live typing cut NASA-TLX 43.45%,
  frustration 77.18%, stress 60.53%, and raised perceived success 44.43%; 20% felt exposed or
  self-censored. Benefit is real but consent is the design constraint.
- Build: off by default; enabling is per conversation. Masked mode sends only "typing…" and is the
  default after enabling; live text is a second, separate opt-in. Clear immediately on send, on empty
  input, and after 3.5 s idle. Signals are one hop and are never stored or replayed to a reconnecting
  peer (same model as MeshTalk, github.com/chartmann1590/bluetooth-chat).
- Chat list: unread badge wording ("3 important, 47 total"), smart mute with snooze, jump-to-recent
  (getstream.io/blog/chat-ux). Only the mute part is wired today; snooze and jump-to-recent are next.

### Store-and-forward UI: sent vs arrived, never read

- Evidence (ACM CSCW 2026, dl.acm.org/doi/full/10.1145/3816955, N=42): a single tick reads as sent and
  a double tick as arrival confirmed, but users misread double ticks as read receipts. Over DTN there
  is no read state to report, so the UI must not imply one. Showing last contact, direct peers and
  hop count improves topology understanding, but does not increase tolerance for delay.
- Build: `◌` sending, `✓` handed to the mesh, `✓✓` peer confirmed arrival (only from a real ACK). No
  read receipt anywhere, and the delivery screen cannot advance past arrived. Received bubbles show
  `direct` or `N relays`; the chat header keeps last-seen and link count. (This corrects the earlier
  brief that asked for read ticks.)

### BLE throughput: target 2M PHY + DLE + MTU 502

- Hard numbers: Qualcomm QCC711 (docs.qualcomm.com/doc/80-Y7085-7) 1M+MTU 517 ~285 kbps, 2M+MTU 517
  385.8, 1M+DLE+MTU 517 759.4, 2M+DLE+MTU 517 1378.4, encrypted 2M+DLE 1332.4. Nordic nRF5340 1373
  kbps. Phones ~600 kbps down, 250-680 up. iOS ~30 ms interval, ATT ~244, ~400-800 kbps. Android 14+
  can be forced to MTU 517, 11.25 ms, ~700-1400 kbps. MTU 502 is exactly two full LL packets
  (244+251); 512 or 517 wastes a third PDU. Request 502 (falling back to whatever is granted), request
  2M PHY with 1M fallback, and ask Android for the 11.25 ms high-priority interval.
- Bench: Google Bumble (`--att-mtu 23..517`, `--extended-data-length`, `--mode gatt/l2cap`) at 2, 5
  and 20 devices, payloads 100 B / 1 KB / 10 KB. Log negotiated MTU, PHY and frame size per link; DLE
  and interval are not exposed by the public Android API, so record what was requested.
- iOS stays the low bench: plan around ~400 kbps until measured, not the Android peak.

## Decisions on the eight questions

1. **Stack: native Android (Kotlin + Java).** The existing code is a complete BLE mesh already; a
   React Native or Flutter rewrite would throw that away and still need a native BLE module. Keep
   native, programmatic UI, no XML layouts.
2. **Backend: none for v1.** No server is needed for nearby phone-to-phone messaging. When a
   ciphertext mailbox is added, it is one small VPS (coturn is unrelated; a tiny HTTP/WebSocket
   service storing opaque blobs, 30 days, 10 MB). **SMS:** Twilio Programmable Messaging when funded,
   after A2P 10DLC registration; budget roughly US$0.008 per segment plus carrier/registration fees.
   Never auto-send SMS.
3. **Markets: Android-first, NZ/ANZ testers now, US later.** iOS is a later native target; iOS
   background BLE advertising is unreliable, so iOS is foreground-first.
4. **E2EE on SMS: required.** The SMS body is only a short link. The key lives in the URL fragment,
   which the browser does not send to the server, so the relay sees ciphertext. The carrier still sees
   the link, metadata and timing. If the fragment is stripped, offer link plus a 6-digit code.
5. **Max media:** 10 MB per file over Wi-Fi Direct / Nearby Connections; inline images thumbnail-first,
   100-300 KB, sent over BLE only when small.
6. **No-app recipient at launch: no.** Launch with share sheet and honest "invite by link" copy.
   SMS/RCS web reader is phase 4. The app cannot make a phone without compatible code forward packets;
   that claim is never made.
7. **Interop: no at launch.** Optional BitChat bridge later, isolated behind an adapter.
8. **Min OS: Android 8.0 (API 26).** Matches the current `minSdk`.

## What this code drop implements

### Security hardening

- `KeyVault.kt`: identity PKCS#8 sealed with an Android Keystore AES-256-GCM key; one-time migration
  from plaintext hex (`MeshRuntime.loadOrCreate`).
- `AndroidManifest.xml`: `allowBackup=false`, `fullBackupContent` + `dataExtractionRules` exclude
  databases, prefs and files.
- `SafetyNumber.kt` + `PeerScreen`: 60-digit safety number from both public keys (sorted, so both
  phones match), with a verify/unverify action stored in `peers.verified`.
- Verified/muted state shown in the chat header.

### BLE fast path

- `BleMesh.kt`: MTU request set to 502 (two full LL packets), frame cap 499, 2M PHY preferred with 1M
  fallback, ~11.25 ms high connection priority, negotiated MTU/PHY logged in the connection log.
- Typing/presence use `Node.sendEphemeral`: TTL 1, one hop, never stored or forwarded.
- Scan duty cycle 3 s on / 15 s off instead of continuous low-latency scanning, for all-day battery.
- Existing fragment pipeline and single-link-per-pair rule kept.

### Typing and DTN UI

- `Messenger` `KIND_TYPING` payload inside the existing E2EE private envelope; no message row, no ACK.
- `MeshRuntime` holds typing in memory only, expires it after 3.5 s, and sends at most one signal per
  1.5 s while the input changes.
- `PeerScreen` toggles typing per chat and live text separately; `ChatScreen` shows "typing…" or the
  live preview above the composer.
- `Store.kt` schema v5 adds `msgs.hops` and peer `typing` / `typing_live`.

### Persistent outbox

- `Store.kt` schema v5: `outbox` table plus `msgs.status`, `msgs.hops`, and peer
  `pin/mute/archived/verified/typing/typing_live`.
- `MeshRuntime.sendPrivate`: if mesh is off or the peer is not known, the message is stored with
  status `sending` and queued instead of failing.
- `MeshRuntime.flushOutbox`: retries every 5 s, backoff 2 s -> 5 min, per-peer cap 100, deletes on
  successful send, records the real message id so delivery receipts still land.
- Bubble ticks: `◌` sending, `✓` sent, `✓✓` arrived (only with a recipient ACK). No read receipts.

### Retention shell

- Home filters: All, Unread, Saved, Nearby, Archived (horizontal scroll).
- Long-press a conversation: pin, mute, archive, save/unsave.
- Pinned chats sort first; muted chats suppress notifications; archived chats leave the main list.
- Queued count shown per conversation and in the header status line.

### Startup crash fix (app closed about 5 s after opening)

- Cause: the 3 s announce is a broadcast, so `MeshRuntime`'s `Messenger.Sender` got a null recipient
  and forced it non-null, which threw on the main thread and closed the app. Clearing the cache
  changed nothing because the fault was in code, not data.
- `Packet.java`: the constructor turns a null or wrong-sized recipient into the all-zero
  `BROADCAST` id, so a broadcast can never crash the sender or be mistaken for a private message.
- `MeshRuntime.kt`: `send` and `sendEphemeral` pass the recipient through unchanged (null stays
  null). This also fixes the public room and public reactions, which used the same path.
- `MeshRuntime.kt`: the 3 s announce, 8 s avatar announce and 5 s outbox retry run on the main
  thread; each is wrapped in try/catch, writes to the connection log, and always re-posts itself.
- `BleMesh.kt`: every GATT, scan and advertise callback and every scheduled task runs through
  `guarded(...)`, so a radio or permission failure shows in the status line instead of closing the app.
- `MeshService.kt`: `onStartCommand` cannot throw, and `startForeground` falls back from the typed
  call to the plain one.
- `CrashLog.kt`: an uncaught exception is written to preferences and shown once on the next start,
  and the full trace stays in Profile > Connection log for that run.
- `MainActivity.kt`: a failure while building the first screen shows an error screen with the cause
  instead of closing the app.
## Next slices, in order

1. **Mailbox relay (store-forward over the internet).** New `Mailbox.kt` (HTTPS/WebSocket client),
   rotating 16-byte recipient tag (HMAC of day bucket + long-term secret), ciphertext only, delete on
   ACK, 30-day TTL, 10 MB cap. Server: small stateless-ish blob store. Tests: offline delivery across
   cities, tag unlinkability.
2. **Noise ratchet.** Replace the hand-built `Crypto.seal` with libsodium Noise XX/X: X25519 +
   ChaCha20-Poly1305 + BLAKE2s, per-message keys, safety numbers from the Noise handshake. Keep the
   current wire envelope version bump (`Packet` version 2).
3. **Media.** Wi-Fi Direct / Nearby Connections for 32 KB+ bytes; thumbnail-first inline images;
   content-addressed blobs; resumable transfer.
4. **No-app fallback.** SMS/RCS link to a minimal web reader; share-sheet invite; never auto-send.
5. **Groups.** <=20 members, TTL flood hop 5, 10-220 ms jitter, sender-key group ratchet.
6. **Cross-device / web client.** QR device pairing, sealed key transfer, browser client over the
   mailbox relay.
7. **Metrics.** Local-only counters for activation, 2-way chat rate, p50/p95 send latency, delivery
   at 1 m / 1 h / 24 h, hops, battery per hour. No analytics SDK.
8. **BLE bench.** Bumble rig at 2/5/20 devices and 100 B/1 KB/10 KB; record MTU, PHY, DLE and interval
   where obtainable; treat iOS as the ~400 kbps low bench until measured.

## Known risks

- iOS background BLE advertising is unreliable; expect foreground-only on iPhone.
- SMS cost, A2P approval and STOP handling.
- E2EE versus reach: no-app recipients break E2EE at the carrier unless the link carries the key.
- Crowd congestion and battery drain with many nearby nodes.
- Store review for BLE background and SMS permissions.

## v6 UI slice (this drop)

- `MainActivity.kt` now carries all five screens in code to the UI Designer's spec v2: Home (status
  strip, search field, filter chips, conversation rows with avatar, preview, time, unread badge,
  nearby dot), Chat (day separators, mine/theirs bubbles, reply quote, reaction pills, delivery
  glyphs, typing line, send button), Nearby (signal bars, distance words, waiting pill, empty
  states), Peer profile (60-digit safety number, verify, saved contact, typing switches) and My
  profile (avatar and photo picker, name editor, own key with copy, mesh on/off, older-build switch,
  connection log, build number).
- Shared controls: 56dp setting rows, accent switches that refresh without re-saving, 44dp buttons,
  8dp radius, 48dp status strip, 80dp empty-state icons.
- `Ui.kt` gains the 12dp delivery glyph (`TickView`: clock, check, double check, failure mark), the
  signal-bars view, the empty-state icon view and rounded avatar view.
- Build fix in this slice: `TickView` stroke width used a deprecated dp helper with a fractional
  value; it now uses display density directly.
- Verified: `gradle --offline assembleDebug` BUILD SUCCESSFUL; mesh core simulator `tools/MeshSim`
  passes all 49 checks (direct, relayed, six-phone chain, pairing, rotating IDs, typing, public
  room, old-build compatibility, buffer caps, forgery rejection, store-and-forward, receipts).
