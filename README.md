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

## Why v2.1.0 Sounds Studio-Clean (Zero-Noise Engine)

- **Pure CELT Music Opus (`510 kbps` VBR) + Lossless PCM16:** Fixed `libopus` `FEC=1` forcing music down into speech-mode SILK/LBRR distortion — now pure 20 kHz stereo CELT with complexity 10 and zero metallic warble.
- **Click-Free Hermite DSP & Gentle Clock-Drift Lock:** Replaced linear resampling and sudden step-jumps with **4-point Hermite cubic interpolation**, **±15 ms deadband**, **±1 cent smoothed drift**, **1.33 ms cosine fade-out/in** on underruns/trims, and **Windows 1 ms timer pacing** (`timeBeginPeriod(1)`) + **continuous-phase PC resampler** + **soft-limiter** before encoding.
- **AudioRelay-Inspired Bluetooth Safe Output:** Auto-uses `AAudio` safe buffer (`burst×4`, `≥40ms` floor) on Bluetooth TWS instead of glitchy low-latency fast-paths, plus a 1-tap **`Safe (OpenSL ES)`** toggle to kill OEM crackle/static on Xiaomi, Infinix, and Samsung phones.
- **Best-Effort DSCP EF (`0xB8`) + Strict CSP & Private Wi-Fi Lock:** Zero inline JS/CSS in Windows UI (`script-src 'self'; style-src 'self'`), scoped firewall (`Private/Domain` + UDP `59150,5353` only on `Public`), LAN/Tailscale session IP lock, and Android `allowBackup="false"`.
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
