# MeshChat 0.2

MeshChat is an Android Bluetooth LE mesh messenger. Devices advertise and scan for the same BLE service, relay packets, and use the existing end-to-end encrypted private-message format.

## What's changed

- Rebuilt the main screen with a dark, responsive native Android layout.
- Added a profile-photo picker. The chosen photo is cropped/scaled to a small JPEG and shared with nearby MeshChat peers over the mesh.
- Added custom device names; the new name is announced without changing the device's cryptographic identity.
- Added persistent saved contacts keyed by the peer's cryptographic fingerprint. Contacts can be renamed or removed and remain listed while offline.
- Added contact avatars when the peer has shared a profile photo.
- Improved BLE startup so advertising begins after the GATT service has registered.
- Added handling for GATT setup failures and descriptor notification enablement.
- Bounded incomplete BLE fragment assemblies and reject inconsistent/oversized frames.
- Bound message sizes to the supported BLE fragmentation capacity.
- Kept the project dependency-free beyond its existing Android/Kotlin build plugins.

## Build

Open the `MeshChat` folder in Android Studio and let Gradle sync. Then run the `app` configuration on an Android phone with Bluetooth LE support.

Or build from a machine with JDK 17, Android SDK 34, and Gradle 8.7 installed:

```bash
gradle assembleDebug
```

The debug APK is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

The GitHub Actions workflow in `.github/workflows/build.yml` also builds the debug APK on push or manual dispatch.

## Important notes

- Bluetooth mesh messaging requires both devices to have MeshChat installed, Bluetooth enabled, and the requested Android permissions granted.
- Public messages are broadcast and are not authenticated. Use private messaging for end-to-end encrypted messages.
- The cryptographic construction in the original project is not independently audited; do not treat this app as a security-audited messenger.
- Profile pictures are shared as small JPEGs (up to 3 KB) over the mesh. They are profile decoration, not identity proof. A peer's fingerprint remains the stable contact identifier.
