# Bridge

[![ARM64 build](https://img.shields.io/github/actions/workflow/status/suvadippatra/bridge/release-apk.yml?label=ARM64%20build)](https://github.com/suvadippatra/bridge/actions/workflow/release-apk.yml)
[![minSdk 26](https://img.shields.io/badge/minSdk-26%20(Android%208.0)-blue.svg)](https://developer.android.com/about/versions/oreo)
[![targetSdk 36](https://img.shields.io/badge/targetSdk-36%20(Android%2016)-green.svg)](https://developer.android.com)
[![Architecture](https://img.shields.io/badge/Architecture-Pure%20Kotlin%20Core%20%7C%20Zero%20Cloud-orange.svg)](#architecture)

**Bridge** is a private, zero-cloud peer-to-peer device bridge for **Android 8.0–16+** (`minSdk 26` → `targetSdk 36`). It unites phone calls, SMS/OTP sync, app notifications, high-speed file & 20 GB+ USB transfers, synchronized audio watch-parties, campus Circle walkie-talkie, remote screen casting, real multi-touch trackpad control, remote camera, and encrypted internet sharing—without cloud servers or accounts.

---

## Key Features

### 1. Zero-Trust P2P Security & 4-Pillar Banking Guard
- **Mandatory Authenticated Channels:** Mutual TLS 1.3/1.2 (`strictPinning = true`), `SB2|` offline QR pairing, `HardenedPakeAuth` (`PBKDF2-HMAC-SHA256` + X25519), and `LinkSeal` (`XChaCha20-Poly1305` / `AES-256-GCM` with directional nonces and `ReplayWindow`).
- **Encrypted Keystore:** `TinkEncryptedPrefs` (`AndroidKeysetManager` + `AES256_GCM`) replaces plaintext trust storage with backup exclusions.
- **4-Pillar Banking & UPI Shield:** `BankingAppPauseGuard` detects banking apps, UPI PIN screens, payment SDKs, and browser banking/checkout URLs—immediately pausing accessibility input, blanking screen casts, muting system audio capture, and hiding overlays.

### 2. Low-Power Auto-Connect, Mutual Stop-Signaling & Android 8–16+ Negotiation
- **Bluetooth-First Idle & Mutual Goodbye:** Idle links stay on passive Bluetooth RFCOMM blocking `read()` (zero idle `WakeLock`/`WiFiLock`). Stopping the service flushes `PeerLifecycleSignal.PEER_SERVICE_STOPPED` + a brief BLE tombstone so peers halt reconnect polling immediately.
- **Connection-Time `CapabilityMatrixPacket`:** Paired devices negotiate OS compromises (`AudioPlaybackCapture` on API 29+, `MediaProjection` re-consent on API 34+, 2.4 GHz vs 5 GHz, BLE L2CAP/NAN, single-radio STA/AP concurrency) right after authentication.

### 3. Fast File Drop, Web Drop, FTPS & 20 GB+ USB Transfer
- **Instant Drop & Share-Sheet Inbox:** Receive shared files from any app to **Save to Downloads** (`MediaStore.Downloads`), **Send to My Devices**, or **Share in My Circle**, with duplicate-safe renaming and zero-dependency `PdfRenderer` page-1 previews.
- **On-Demand Encrypted Web Drop & Explicit FTPS:** HTTPS + client-side `#k=` WebCrypto portal (plus PIN-locked Basic Browser compatibility mode), receive-only `/dropbox/upload` Assignment Drop-Box, and Explicit FTPS (`AUTH TLS` → `PROT P`) with 5-minute idle auto-stop.
- **Wired USB & 20 GB+ Engine:** Dual-mode `WiredUsbRoleAdapter` (USB NCM Ethernet + Host↔Accessory AOA handshake for reversed OTG cables) with 1–4 MB streaming, 64 MB checkpoint resume, and 1-second live speed/ETA telemetry.

### 4. Touchless Encrypted Internet Tethering (USB, Bluetooth & Hotspot)
- **3-Path Encrypted Sharing:** Share internet over **USB NCM / AOA**, **Bluetooth PAN / RFCOMM tunnel**, or **Wi-Fi Hotspot** (with `:45458` byte-accurate HTTP `CONNECT` + `:45460` UDP DNS relay, post-DNS/IPv4-mapped SSRF blocking, and socket-scoped `Network` binding).
- **3-Minute Auto-Off Watchdog:** Automatically tears down Host Hotspot/PAN/Proxy and Receiver VPN/Wi-Fi requests after 3 minutes of idle time or on peer disconnect.

### 5. Precise Calls, Remote Trackpad, Cast Receiver, Circle & Student Tools
- **Host-Confirmed Conference & Hold Calls:** `BridgeInCallService` tracks calls via `IdentityHashMap` UUIDs for real-time Hold, Swap, Merge, Split, Disconnect Participant, and Dual-SIM routing with zero 1Hz UI-thread lag.
- **Dedicated Real Cursor & Multi-Touch Trackpad:** On-screen `TYPE_ACCESSIBILITY_OVERLAY` cursor supporting 1-finger move/click/drag, 2-finger smooth scroll/right-click/pinch, and 3-finger navigation gestures.
- **Chromecast & Miracast Receiver:** Dual-port (`:23456` / `:19000`) hardware-accelerated decoder with explicit **all-sides consent** and symmetric **any-side initiation** over mTLS.
- **Campus Circle, Find My, Lecture Capture & Remote Camera2:** `PeerTrustTier` (`OWNER_TRUSTED` vs `GROUP_PEER`) isolation, 60s rotating `BlindTagGenerator` discovery + Ring/Flash, `GroupPttFloorArbitrator` Walkie-Talkie, `LECTURE_CAPTURE` with local encrypted backfill, and on-demand `Camera2` remote viewfinder/shutter.

### 6. Pixel Material 3 Adaptive UI
- **Minimalist Design System:** 0dp tonal surfaces, semantic status colors, 3 bundled fonts (`Plus Jakarta Sans`, `Outfit`, `Space Grotesk`) + `JetBrains Mono` telemetry, unified `BackgroundStatusPill`, and `ConnectionMethodMonitorState` (`Casual` pill vs `Pro Tools` 5-chip matrix).
- **Adaptive Form Factors:** `WindowSizeClass`-driven layouts across **Mobile**, **Unfolded Foldables**, **Tablets**, and **Android DeX** (hover cursors, `Ctrl+F`/`Esc` shortcuts, interactive `ExternalDesktopCanvasView`).

---

## Architecture

```text
Bridge/
├── core-protocol/          # Pure Kotlin/JVM module (0 android.* imports)
│   └── src/main/kotlin/    # ProtocolModels, LinkSeal, SPAKE2, MeshRouter, Vocabulary, FeatureModuleRegistry
├── app/                    # Native Android engine + Material 3 Compose UI
│   └── src/main/java/      # Transports, USB/Tethering, Telephony, Cast, Camera2, Audio, Compose UI
└── docs/
    └── OPEN_SOURCE_LIBRARIES.md
```

---

## Building in Android Studio & CLI

1. Open the extracted `Bridge` folder in **Android Studio** (JDK 17+ / Android Gradle Plugin `9.1.1` / `compileSdk 36.1`).
2. Let Gradle sync `:core-protocol` and `:app`.
3. Build or run tests from CLI:

```bash
# Compile core-protocol, app, and unit tests
./gradlew :core-protocol:compileKotlin :app:compileDebugKotlin :app:compileDebugUnitTestKotlin

# Run local JVM & Robolectric unit tests (x86_64/macOS/Windows)
./gradlew :core-protocol:test :app:testDebugUnitTest

# Build R8-shrunk release APK
./gradlew assembleRelease
```

---

## Open-Source Dependencies & License

See [docs/OPEN_SOURCE_LIBRARIES.md](docs/OPEN_SOURCE_LIBRARIES.md) for the complete dependency ledger.  
Bridge is released under the [Apache 2.0 License](LICENSE).
