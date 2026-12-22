# PulseBridge Audio v2

[![Latest Release](https://img.shields.io/github/v/release/kumawat007/PulseBridge-Audio?style=flat-square&color=059669)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)
[![Windows](https://img.shields.io/badge/Windows-10%20%7C%2011%20(64--bit)-0078D6?style=flat-square&logo=windows&logoColor=white)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Setup.exe)
[![Android](https://img.shields.io/badge/Android-8.1%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Android.apk)

**Pure Windows PC → Bluetooth TWS / Headphones audio over Wi-Fi. Crystal-clear 48 kHz stereo, lowest real-time latency, NO Shizuku, NO Developer Mode, NO mic permission, NO web app.**

*(Need the older Mic / Shizuku / Separate App Sound version? Download [`v1.0.2`](https://github.com/kumawat007/PulseBridge-Audio/releases/tag/v1.0.2).)*

---

## Download

| File | Best For | Download |
| :--- | :--- | :--- |
| **`PulseBridge-Windows-Setup.exe`** | Windows 10/11 PC (recommended installer, auto-adds Firewall rule) | [Download .EXE](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Setup.exe) |
| **`PulseBridge-Android.apk`** | Android 8.1+ Phone (ARM64 + ARMv7 release app) | [Download .APK](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Android.apk) |
| **`PulseBridge-Windows-Android.zip`** | Both `.exe` + `.apk` + guide in one `.zip` | [Download .ZIP](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Android.zip) |
| **`PulseBridge-Windows-Android.7z`** | Smallest download (`.exe` + `.apk` + guide in `.7z`) | [Download .7Z](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Android.7z) |
| **`PulseBridge-Windows-Portable.zip`** | Windows no-install portable version | [Download Portable](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Portable.zip) |
| **`SHA256SUMS.txt`** | Verify file integrity (SHA-256) | [View Checksums](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/SHA256SUMS.txt) |

---

## Setup in 3 Easy Steps

1. **Windows PC:** Install & open **`PulseBridge-Windows-Setup.exe`** *(works on Home Wi-Fi automatically — scoped firewall allows only PulseBridge's LAN-locked UDP `59150/5353` on Public profile and full access on Private)*. Keep **Quality** = `HD+ Opus Studio (510 kbps)` *(or `Lossless PCM16` on strong 5GHz Wi-Fi / USB tethering)*. Keep **`Silence PC Monitor Speakers`** checked *(uses free [VB-Audio Virtual Cable](https://vb-audio.com/Cable/) to mute monitor/laptop speakers while streaming, auto-restores on Stop)*. Click **`Start Audio`**.
2. **Android Phone:** Install **`PulseBridge-Android.apk`** and connect your **Bluetooth TWS** (or wired/USB headphones). Tap **`Fix Background Run`** → **Allow** so audio keeps playing with the screen off.
3. **Connect:** Tap your PC's Wi-Fi IP (auto-discovered) → **`Connect & Start`**. No Shizuku, no Developer Options, no USB cable needed!

---

## Why v2.2.0 Is the Final Studio Engine

- **Pure CELT Music Opus (`510 kbps` VBR) + Lossless PCM16:** Full 20 kHz stereo bandwidth, complexity 10, zero speech-mode FEC distortion, and soft-limiter headroom up to `200%`.
- **Windows `MMCSS "Pro Audio"` + `1 ms` Pacing + `1 MB` UDP Buffers:** Elevates the Windows encoder thread above browser/game CPU spikes, smooths packet rhythm, and absorbs Wi-Fi bursts cleanly.
- **Selective UDP `ARQ` Retransmission (`NACK`) + 32-Slot Reorder:** Rescues dropped Wi-Fi packets in real time over LAN before packet-loss concealment ever fires (`ARQ` counter shown live on Android).
- **SonoBus-Style `Auto-Full` Adaptive Jitter + Snapcast Median Drift Lock:** Automatically widens on real drops (`+10 ms`), locks floor on repeat drops, tightens cleanly after `10 s` silent-clean, and uses a 9-sample median filter with `±500 ppm` (`±0.86 cents`) Hermite cubic drift + cosine fade-out/in.
- **AudioRelay-Style Bluetooth Output Safety:** **`Auto BT Safe`** (`burst×4`, `≥40 ms` floor on TWS) + 1-tap **`Safe OpenSL ES`** to fix OEM static/crackle on Xiaomi, Infinix, and Samsung phones.
- **Hardened & Minimal:** Strict Tauri CSP (zero inline JS/CSS), scoped firewall (`Private/Domain` + UDP `59150,5353` only on `Public`), LAN/Tailscale IP lock, Android `allowBackup="false"`, zero Shizuku / Developer Mode / mic permission.
- **TWS Earbud Polish** — Always stays in **HD Stereo A2DP / LE Audio** (zero mic permission), auto-recovers after earbud disconnect/reconnect, supports earbud touch Pause/Play without dropping the stream, and soft-limits volume up to `200%`.

---

## Honest Bluetooth Latency Truth

PulseBridge Wi-Fi adds only **~15–25 ms**. Total wireless delay depends on the codec your earbuds & phone negotiate automatically (no Developer Mode required):

| Earbud Codec | Typical Real-World Delay |
| :--- | :--- |
| **LC3 (Bluetooth LE Audio)** | ~30–50 ms |
| **aptX Adaptive / aptX** | ~50–130 ms |
| **AAC (Android TWS)** | ~130–200 ms |
| **SBC (Standard BT)** | ~150–250 ms |

*(For near-instant ~20–40 ms latency, plug wired/USB-C headphones into your phone with `20ms Ultra-Low` preset + `Low-Lat Wired` output + `Lossless PCM16` on 5GHz Wi-Fi or USB tethering.)*

---

## Safety & Privacy

- **100% Local Private Wi-Fi Only:** Zero cloud servers, zero accounts, zero ads, zero tracking. Designed for **home/private Wi-Fi** (audio is low-latency unencrypted UDP locked to your paired LAN IP — do not use on untrusted public cafe/hotel Wi-Fi).
- **Minimal Permissions & Hardening:** No Microphone permission, no Shizuku, no hidden APIs, no Developer Mode, Android `allowBackup="false"`, strict Tauri CSP, and Windows Firewall scoped to `Private`/`Domain`.
- **Open Source (MIT):** Verify downloads with `SHA256SUMS.txt` (`Get-FileHash <file> -Algorithm SHA256` on Windows or `sha256sum <file>` on Linux/Termux). Unsigned/debug-signed free builds may show a SmartScreen or Play Protect notice; maintainers can enable persistent release signing via GitHub Actions Secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`).

---

<details>
<summary><b>For Developers: Build from Source</b></summary>

- **Windows (`.exe`):** `cd native/pulsebridge-windows && npm ci && npx tauri build --bundles nsis` *(set `CMAKE_POLICY_VERSION_MINIMUM=3.5`; use `subst P: .` on paths with spaces).*
- **Android (`.apk`):** `cd native/pulsebridge-android && gradle assembleRelease` *(JDK 17, Gradle 8.11.1, Android SDK 35, NDK 27.1.12297006, CMake 3.22.1).*
- **Tests:** `cargo test --lib` (in `native/pulsebridge-windows/src-tauri`) and `npm run lint && npm test`.

</details>
