# MeshChat implementation plan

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

- `BleMesh.kt`: MTU request raised to 517, frame cap 509, 2M PHY preferred with 1M fallback, high
  connection priority, PHY result logged.
- Scan duty cycle 3 s on / 15 s off instead of continuous low-latency scanning, for all-day battery.
- Existing fragment pipeline and single-link-per-pair rule kept.

### Persistent outbox

- `Store.kt` schema v4: `outbox` table plus `msgs.status` and peer `pin/mute/archived/verified`.
- `MeshRuntime.sendPrivate`: if mesh is off or the peer is not known, the message is stored with
  status `sending` and queued instead of failing.
- `MeshRuntime.flushOutbox`: retries every 5 s, backoff 2 s -> 5 min, per-peer cap 100, deletes on
  successful send, records the real message id so delivery receipts still land.
- Bubble ticks: `◌` sending, `✓` relayed, `✓✓` delivered (only with a recipient ACK).

### Retention shell

- Home filters: All, Unread, Saved, Nearby, Archived (horizontal scroll).
- Long-press a conversation: pin, mute, archive, save/unsave.
- Pinned chats sort first; muted chats suppress notifications; archived chats leave the main list.
- Queued count shown per conversation and in the header status line.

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

## Known risks

- iOS background BLE advertising is unreliable; expect foreground-only on iPhone.
- SMS cost, A2P approval and STOP handling.
- E2EE versus reach: no-app recipients break E2EE at the carrier unless the link carries the key.
- Crowd congestion and battery drain with many nearby nodes.
- Store review for BLE background and SMS permissions.
