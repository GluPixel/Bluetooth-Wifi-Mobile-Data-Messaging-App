# MeshChat

Offline-first Android messenger over Bluetooth Low Energy. Messages are end-to-end encrypted
(P-256 ECDH + HKDF-SHA256 + AES-256-GCM), relayed phone-to-phone, and queued on the device when no
peer is in range.

## Build

```bash
gradle assembleDebug
```

The GitHub Actions workflow `.github/workflows/build.yml` builds on every push and publishes the APK
as a release tagged `build-<run_number>`. The app checks that release for in-app updates.

## Module map

| Area | Files |
| --- | --- |
| BLE transport | `BleMesh.kt` |
| Mesh relay / framing | `Node.java`, `Fragmenter.java`, `Packet.java` |
| Crypto / identity / protocol | `Crypto.java`, `Identity.java`, `Messenger.java` |
| Persistence + outbox | `Store.kt` |
| Runtime orchestration | `MeshRuntime.kt`, `MeshService.kt` |
| UI (programmatic) | `MainActivity.kt`, `Ui.kt` |
| Key protection / verification | `KeyVault.kt`, `SafetyNumber.kt` |
| Crash reporting | `CrashLog.kt` |
| Updater | `Updater.kt` |

## Security model (this build)

- Identity private key is sealed with an AES-256-GCM key in the Android Keystore. Old plaintext-hex
  keys are migrated once, then erased.
- `allowBackup=false` and explicit backup/data-extraction exclusions, so keys and history never leave
  the device through cloud backup or device transfer.
- Safety number (60 digits, derived from both public keys) on the contact screen; contacts can be
  marked verified only after comparing in person.
- Message content is E2EE. Relays see only a 4-byte routing hash, TTL and ciphertext.

Not yet implemented: per-message forward-secret ratcheting, Noise XX/X (libsodium), sealed-sender
rotating tags for a mailbox relay. See `IMPLEMENTATION_PLAN.md`.
