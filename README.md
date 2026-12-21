# PulseBridge Audio

[![Latest Release](https://img.shields.io/github/v/release/kumawat007/PulseBridge-Audio?style=flat-square&color=059669)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)
[![Windows](https://img.shields.io/badge/Windows-10%20%7C%2011%20(64--bit)-0078D6?style=flat-square&logo=windows&logoColor=white)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Setup.exe)
[![Android](https://img.shields.io/badge/Android-8.1%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Android.apk)

**Listen to your Windows PC audio on your phone's Bluetooth TWS earbuds or wired 3.5mm headphones over Wi-Fi — crystal-clear HD stereo, zero lag, no browser or web app needed.**

---

## Download

Get the latest files from the [Releases Page](https://github.com/kumawat007/PulseBridge-Audio/releases/latest):

| File | Best For | Download |
| :--- | :--- | :--- |
| **`PulseBridge-Windows-Setup.exe`** | Windows 10/11 PC (recommended installer, auto-adds Firewall rule) | [Download .EXE](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Setup.exe) |
| **`PulseBridge-Android.apk`** | Android 8.1+ Phone (ARM64 + ARMv7 release app) | [Download .APK](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Android.apk) |
| **`PulseBridge-v1.0.0-Windows-Android.zip`** | Both `.exe` + `.apk` + guide in one `.zip` | [Download .ZIP](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-v1.0.0-Windows-Android.zip) |
| **`PulseBridge-v1.0.0-Windows-Android.7z`** | Smallest download (`.exe` + `.apk` + guide in `.7z`) | [Download .7Z](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-v1.0.0-Windows-Android.7z) |
| **`PulseBridge-Windows-Portable.zip`** | Windows no-install portable version | [Download Portable](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Portable.zip) |
| **`SHA256SUMS.txt`** | Verify file integrity | [View Checksums](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/SHA256SUMS.txt) |

---

## Quick Setup (3 Steps)

1. **On Windows PC**
   - Install and open **`PulseBridge-Windows-Setup.exe`**.
   - Keep **Mode** = `PC -> Headphones` and **Quality** = `HD+ Studio (510 kbps)`.
   - Keep **`Silence PC Monitor Speakers`** checked *(requires free [VB-Audio Virtual Cable](https://vb-audio.com/Cable/) to mute monitor/laptop speakers while streaming; automatically restores them on Stop)*.
   - Click **`Start Audio`**.

2. **On Android Phone**
   - Install **`PulseBridge-Android.apk`** and connect your **Bluetooth TWS** (or plug in **3.5mm AUX**).
   - Tap **`Fix Background Run (Allow Unrestricted Battery)`** -> **Allow** so audio keeps playing with the screen off.
   - Tap your PC's Wi-Fi IP (shown in the Windows app) -> Tap **`Connect & Start`**.

3. **Done!**
   - Use **`PC Audio Volume` (0–200%)**, **`Windows PC Bridge Vol`**, and **`Phone Apps Vol`** independently right inside the phone app.
   - **TWS Earbud Tips:** Earbud touch Pause/Play pauses & resumes without disconnecting, and putting earbuds back in the case briefly auto-recovers audio when reconnected.

> **Optional — YouTube on Phone Speaker while PC plays on Bluetooth TWS:**
> Start [Shizuku](https://shizuku.rikka.app/), turn ON **`Isolate YouTube/Phone -> Speaker (Shizuku)`** in PulseBridge, and grant permission (disable other 3rd-party SeparateAppSound apps). *Note: 3.5mm wired AUX jacks on most MediaTek phones share one hardware path with the phone speaker, so use Bluetooth TWS for Speaker split or tap **`Mute Apps`** on AUX.*

---

## What Makes It Great

- **HD+ Stereo Sound** — 48 kHz stereo Opus (`510 kbps`) keeps Bluetooth TWS in true stereo mode (not low-quality call audio).
- **Auto-Recovery & Background Survival** — Stays alive in the background/lockscreen and auto-recovers if TWS reconnects.
- **Independent Volume Mixer** — Control PC audio, Windows bridge level, and phone apps separately (even switch hardware volume buttons between PC and Phone).
- **Zero Monitor Speaker Leakage** — Automatically switches Windows audio through VB-Cable while streaming and restores your speakers when you press Stop.

---

## Safety & Privacy

- **100% Local Network (Offline Ready):** Audio streams directly between your PC and phone over your own Wi-Fi or hotspot. No cloud servers, no accounts, no ads, and no tracking.
- **Open Source (MIT):** All source code is public in this repository and builds are verifiable via `SHA256SUMS.txt`.
- **SmartScreen / Play Protect Note:** Because the installer and APK are free, independent, self-signed builds without paid store certificates, Windows SmartScreen or Android may show an "Unknown publisher / Unknown source" warning. Verify the SHA-256 hash below if unsure:
  - **Windows (PowerShell):** `Get-FileHash .\PulseBridge-Windows-Setup.exe -Algorithm SHA256`
  - **Linux / macOS / Termux:** `sha256sum PulseBridge-Android.apk`

---

## Simple Troubleshooting

- **Phone can't find PC:** Make sure both PC and phone are on the same Wi-Fi or mobile hotspot, and avoid VPN/VirtualBox IPs. Re-run the installer if Windows Firewall blocked UDP audio.
- **Audio stops when phone screen locks:** Tap **`Fix Background Run`** in PulseBridge and enable **Auto-start** in your phone's battery manager (e.g., Infinix Phone Master).
- **3.5mm AUX has no sound:** Select **`3.5mm AUX`**, tap **`Reset Locks`**, then **`Connect & Start`**.

---

<details>
<summary><b>For Developers: Build from Source</b></summary>

- **Windows (`.exe`):** `cd native/pulsebridge-windows && npm install && npx tauri build --bundles nsis` *(on paths with spaces, map a virtual drive like `subst P: .` first; requires Rust, MinGW/MSVC, and CMake).*
- **Android (`.apk`):** `cd native/pulsebridge-android && gradle assembleRelease` *(requires JDK 17, Gradle 8.11.1, Android SDK 35, NDK 27.1.12297006, CMake 3.22.1).*
- **Optional Web Companion:** `npm install && npm run build && npm run start` *(includes WebRTC pairing companion and `/api/native-artifacts` installer portal).*
- **Tests:** `npm run lint && npm test` and `cargo test --lib` (in `native/pulsebridge-windows/src-tauri`).

</details>
