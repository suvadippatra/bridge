# Open-Source Libraries Ledger

This document lists every active open-source library and Gradle plugin declared in `gradle/libs.versions.toml`, `app/build.gradle.kts`, and `core-protocol/build.gradle.kts`, along with its version, license, and purpose in Bridge.

## Gradle Plugins

| Plugin ID | Version | License | Purpose |
| --- | --- | --- | --- |
| `com.android.application` | `9.1.1` | Apache-2.0 | Android Gradle Plugin for building and packaging the application |
| `org.jetbrains.kotlin.jvm` | `2.2.10` | Apache-2.0 | Kotlin JVM plugin for the pure-Kotlin `:core-protocol` module |
| `org.jetbrains.kotlin.plugin.compose` | `2.2.10` | Apache-2.0 | Kotlin Compose compiler plugin |
| `org.jetbrains.kotlin.plugin.serialization` | `2.2.10` | Apache-2.0 | Kotlin compiler plugin for `kotlinx.serialization` |

## Runtime & Desugaring Dependencies

| Group & Artifact | Version | License | Purpose |
| --- | --- | --- | --- |
| `com.android.tools:desugar_jdk_libs` | `2.0.4` | GPL-2.0-with-classpath-exception | Java 8+ API desugaring support on older Android API levels (`minSdk 26`) |
| `androidx.core:core-ktx` | `1.18.0` | Apache-2.0 | Kotlin extensions for Android core framework APIs |
| `androidx.lifecycle:lifecycle-runtime-ktx` | `2.8.7` | Apache-2.0 | Lifecycle-aware coroutine scopes and runtime utilities |
| `androidx.lifecycle:lifecycle-runtime-compose` | `2.8.7` | Apache-2.0 | Compose integration for `Lifecycle` and `StateFlow` (`collectAsStateWithLifecycle`) |
| `androidx.lifecycle:lifecycle-viewmodel-compose` | `2.8.7` | Apache-2.0 | `ViewModel` integration for Jetpack Compose |
| `androidx.activity:activity-compose` | `1.10.1` | Apache-2.0 | Compose `ComponentActivity` host, edge-to-edge, and back-handler integration |

## Jetpack Compose & Material 3

| Group & Artifact | Version | License | Purpose |
| --- | --- | --- | --- |
| `androidx.compose:compose-bom` | `2024.09.00` | Apache-2.0 | Bill of Materials aligning Compose library versions |
| `androidx.compose.ui:ui` | BOM (`2024.09.00`) | Apache-2.0 | Core Jetpack Compose UI runtime and layout primitives |
| `androidx.compose.ui:ui-graphics` | BOM (`2024.09.00`) | Apache-2.0 | Compose graphics, color, and canvas drawing primitives |
| `androidx.compose.ui:ui-tooling-preview` | BOM (`2024.09.00`) | Apache-2.0 | `@Preview` annotations for Compose UI |
| `androidx.compose.material3:material3` | BOM (`2024.09.00`) | Apache-2.0 | Material 3 components, theming, and color system |
| `androidx.compose.material3:material3-window-size-class` | BOM (`2024.09.00`) | Apache-2.0 | Adaptive window size classes for phone/tablet/desktop layouts |
| `androidx.compose.material:material-icons-core` | BOM (`2024.09.00`) | Apache-2.0 | Core Material vector icons (supplemented by bundled static vector drawables) |

## Kotlinx Serialization & Coroutines

| Group & Artifact | Version | License | Purpose |
| --- | --- | --- | --- |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | `1.8.1` | Apache-2.0 | JSON serialization for P2P control messages, metadata, and persistence |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core` | `1.10.2` | Apache-2.0 | Structured concurrency, `Flow`, and channels |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | `1.10.2` | Apache-2.0 | Android `Dispatchers.Main` coroutine dispatcher |

## Networking, Media, QR & Cryptography

| Group & Artifact | Version | License | Purpose |
| --- | --- | --- | --- |
| `org.nanohttpd:nanohttpd` | `2.3.1` | BSD-3-Clause | Embedded local HTTPS/HTTP server for file sharing, Quick Drop, and byte-range video streaming |
| `androidx.media3:media3-exoplayer` | `1.6.1` | Apache-2.0 | Media3 ExoPlayer engine for audio/video playback |
| `androidx.media3:media3-ui` | `1.6.1` | Apache-2.0 | Media3 player UI components |
| `androidx.media3:media3-session` | `1.6.1` | Apache-2.0 | Media3 `MediaSession` integration for media controls |
| `androidx.media3:media3-common` | `1.6.1` | Apache-2.0 | Shared Media3 interfaces and data models |
| `com.google.zxing:core` | `3.5.3` | Apache-2.0 | Offline QR code generation and barcode decoding for device pairing |
| `org.java-websocket:Java-WebSocket` | `1.5.7` | MIT | Low-latency WebSocket server/client for AnyScreen WebClient and remote viewer |
| `com.google.crypto.tink:tink-android` | `1.15.0` | Apache-2.0 | Zero-trust Android cryptography (`AndroidKeysetManager`, X25519, Ed25519, HKDF, ChaCha20-Poly1305) |
| `com.google.crypto.tink:tink` | `1.15.0` | Apache-2.0 | Pure-JVM Tink cryptography in `:core-protocol` (excluded from `:app` classpath in favor of `tink-android`) |

## Debug & Testing Dependencies

| Group & Artifact | Version | License | Scope | Purpose |
| --- | --- | --- | --- | --- |
| `androidx.compose.ui:ui-tooling` | BOM (`2024.09.00`) | Apache-2.0 | `debugImplementation` | Compose UI inspector and preview rendering tooling |
| `androidx.compose.ui:ui-test-manifest` | BOM (`2024.09.00`) | Apache-2.0 | `debugImplementation` | Empty manifest activity for Compose UI tests |
| `junit:junit` | `4.13.2` | EPL-1.0 | `testImplementation` | JUnit 4 unit testing framework |
| `androidx.test:core` | `1.6.1` | Apache-2.0 | `testImplementation` | AndroidX Test core utilities (`ApplicationProvider`) |
| `androidx.test.ext:junit` | `1.3.0` | Apache-2.0 | `testImplementation`, `androidTestImplementation` | AndroidJUnit4 runner and JUnit extensions |
| `org.jetbrains.kotlinx:kotlinx-coroutines-test` | `1.10.2` | Apache-2.0 | `testImplementation` | `runTest` and `TestDispatcher` for coroutine unit tests |
| `org.robolectric:robolectric` | `4.16.1` | MIT | `testImplementation` | JVM-based Android framework shadow environment for unit tests |
| `androidx.compose.ui:ui-test-junit4` | BOM (`2024.09.00`) | Apache-2.0 | `testImplementation`, `androidTestImplementation` | Compose UI test rules and semantic assertions |
| `androidx.test.espresso:espresso-core` | `3.7.0` | Apache-2.0 | `androidTestImplementation` | Android instrumentation UI testing |
