# SpicePatch

SpicePatch is a no-root, on-device Android APK patcher and live Spotify Ad Guard built with Kotlin and Jetpack Compose. It lets you inspect, patch, zip-align, sign, and install split or standalone APKs directly on your phone using modular extensions.

> **Note:** This repository contains only the patcher source code and rule schemas. No modified or copyrighted APKs are hosted or distributed here.

---

## Features

### 1. Universal Target & Split APK Support
- **Installed Apps Picker:** Lists user-installed apps directly from the device (with `com.spotify.music` pinned at the top) and automatically detects `base.apk` along with all Play Store `split_*.apk` files.
- **Storage APK Picker:** Select any standalone `.apk` from device storage via Android's Storage Access Framework (`OpenDocument`).

### 2. Dynamic Extension Manager
- Import custom patch extensions from **local storage** (`.json`, `.zip` with `manifest.json`, `.dex`, `.jar`) or directly via **HTTP/HTTPS URL / GitHub Raw links**.
- Persistent extension registry (`registry.json`) with per-target package compatibility checks (`"*"` for universal or specific package IDs).
- Built-in `Spotify Safe AdBlock` ruleset with automatic schema upgrades.

### 3. On-Device Patching, Alignment & Signing Engine
- **DEX Bytecode Patching (`smali-dexlib2`):** Rewrites string constants in instructions (`Instruction21c`/`Instruction31c`), annotations, and static fields (`StringEncodedValue`), plus obfuscated method return overrides (`return-void` / `return false`).
- **Native `.so` Binary Patching:** Low-RAM streaming (256 KB sliding-window) equal-length UTF-8 byte replacement across both `base.apk` and split APKs so ELF offsets never shift.
- **Android 11+ Alignment & Signing (`apksig` + BouncyCastle):** Preserves uncompressed `resources.arsc` (4-byte aligned) and `.so` libraries (16 KB aligned), and signs all splits with a local 2048-bit RSA PKCS12 keystore (V1/V2/V3).
- **Split APK Installer:** Installs all signed APKs together via Android's `PackageInstaller.Session`.
- **On-Device Ad-String Scanner:** Scans target DEX files and native `.so` binaries to generate a copyable debug report of ad-related strings.

### 4. Live Spotify Ad Guard
- **Instant Auto-Mute:** Uses `NotificationListenerService` + `MediaSessionManager` with 3-signal ad detection (`ADVERTISEMENT` metadata flag, `spotify:ad:` URI, and word-boundary text checks) to mute `STREAM_MUSIC` during ads and restore the exact volume when music resumes, backed by a 45-second failsafe watchdog.
- **2-Second Auto-Skip (Optional via Shizuku):** Uses a Shizuku `UserService` AIDL shell bridge to automatically skip ad breaks with a 12-second cooldown.

---

## Custom Extension JSON Format

Create your own `.json` extension and import it via **+ Import File** or **+ Import URL**:

```json
{
  "id": "custom_example",
  "name": "Example Patch",
  "description": "Custom string and method patch rules",
  "targetPackage": "*",
  "rules": [
    {
      "type": "replace_string",
      "find": "ads.example.com",
      "replace": "127.0.0.1"
    },
    {
      "type": "replace_native_string",
      "soName": "libexample.so",
      "find": "ad-logic/prefetch",
      "replace": "no-logic/prefetch"
    },
    {
      "type": "method_return_void",
      "classContains": "com/google/android/gms/ads/",
      "methodName": "loadAd"
    },
    {
      "type": "method_with_string_return_false",
      "containsString": "is_ad_enabled"
    }
  ]
}
```

> **Safety rule for `replace_native_string`:** `find` and `replace` must have the exact same UTF-8 byte length; mismatched rules are automatically skipped to prevent `.so` corruption.

---

## Tech Stack & Requirements

- **Min SDK:** API 26 (Android 8.0+)
- **Language & UI:** Kotlin 2.2, Jetpack Compose (Material 3)
- **Core Libraries:**
    - `com.android.tools.smali:smali-dexlib2:3.0.10`
    - `com.android.tools.build:apksig:9.5.1`
    - `org.bouncycastle:bcprov-jdk18on:1.87` & `bcpkix-jdk18on:1.87`
    - `dev.rikka.shizuku:api:13.1.5` & `provider:13.1.5` (AIDL `UserService`)

---

## Build from Source

1. Clone the repository:
   ```bash
   git clone [https://github.com/nyb0406/spicepatch.git](https://github.com/nyb0406/spicepatch.git)
   cd spicepatch
   ```
2. Open the project in Android Studio, or build from the command line:
   ```bash
   ./gradlew assembleDebug
   ```
3. The debug APK will be generated at:
   `app/build/outputs/apk/debug/app-debug.apk`

---

## License

Licensed under the **GNU General Public License v3.0 (GPLv3)**. See the `LICENSE` file for details.