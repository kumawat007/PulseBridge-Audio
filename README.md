# PulseBridge

[![Latest Release](https://img.shields.io/github/v/release/kumawat007/PulseBridge-Audio?style=flat-square&color=059669)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)
[![Windows](https://img.shields.io/badge/Windows-10%20%7C%2011-0078D6?style=flat-square&logo=windows&logoColor=white)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Setup.exe)
[![Android](https://img.shields.io/badge/Android-8.1%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Android.apk)

**Hear your Windows PC sound in your phone's Bluetooth earbuds — wirelessly over Wi-Fi.**  
No ADB. No Developer Mode. No Shizuku. No Mic permission. No web app.

*(Looking for the older v1 Mic/Shizuku build? Download [`v1.0.2`](https://github.com/kumawat007/PulseBridge-Audio/releases/tag/v1.0.2).)*

---

## Download

| File | Best For | Download |
| :--- | :--- | :--- |
| **`PulseBridge-Windows-Setup.exe`** | Windows 10/11 PC (Recommended) | [Download .EXE](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Setup.exe) |
| **`PulseBridge-Android.apk`** | Android 8.1+ Phone | [Download .APK](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Android.apk) |
| **`PulseBridge-Windows-Android.zip`** | Both `.exe` + `.apk` together | [Download .ZIP](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Android.zip) |
| **`PulseBridge-Windows-Android.7z`** | Smallest download | [Download .7Z](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Android.7z) |
| **`PulseBridge-Windows-Portable.zip`** | Windows no-install version | [Download Portable](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/PulseBridge-Windows-Portable.zip) |
| **`SHA256SUMS.txt`** | Check file safety (SHA-256) | [View Checksums](https://github.com/kumawat007/PulseBridge-Audio/releases/latest/download/SHA256SUMS.txt) |

---

## 3 Easy Steps

1. **PC:** Install & open **`PulseBridge-Windows-Setup.exe`** → click **`Start`**. *(Keep "Mute PC speakers" checked if you have free [VB-Audio Virtual Cable](https://vb-audio.com/Cable/) installed.)*
2. **Phone:** Install **`PulseBridge-Android.apk`** → connect your **Bluetooth earbuds** *(keep earbuds paired only to your phone, not the PC)*.
3. **Connect:** Type the **Wi-Fi code** shown on your PC (or tap the found PC) → tap **`Start Listening`**. Done!

---

## Simple & Smooth in v3.0.1

- **Zero-Pause-Crackle Engine (`v3.0.1`):** Keeps Windows WASAPI audio awake silently during pauses/quiet scenes so resuming videos never stutters or swells jitter.

- **Clean, Beginner-Friendly UI:** One big button, one volume slider, and plain status text — all advanced settings tucked neatly inside **More Options**.
- **Fixed `306 ms` Delay & Crackle Bug:** Android now caps large OEM Bluetooth buffers (fixing MediaTek/Infinix `burst×4` delay bloat) and primes safely above each callback size (`Underrun: 0`!).
- **Smoother Wi-Fi Default:** Defaults to **Smooth Earbuds (`20 ms` / `50 pkt/s`)**, cutting 2.4 GHz interference with Bluetooth in half while keeping crisp stereo sound.
- **Built-In Engine Upgrades:** Pure CELT Music Opus, Lossless PCM16 option, Windows `MMCSS "Pro Audio"`, `1 MB` UDP buffers, selective packet resend (`ARQ`), `Auto` jitter, cosine fade anti-pop, and 1-tap `Compatible` crackle-fix mode.

---

## Quick Tips

- **Why do earbuds ask to re-pair?** PulseBridge never touches Bluetooth pairing. If you also paired your earbuds to your PC, click **Forget** on the PC so they stay paired **only** to your phone.
- **Best Sound & Lowest Delay:** Use **5 GHz Wi-Fi** (or USB tethering) and keep Windows **Audio enhancements OFF**.
- **Honest Wireless Delay:** Wi-Fi adds only ~20–45 ms. Earbuds' Bluetooth adds the rest (`LC3 ~40 ms`, `aptX ~100 ms`, `AAC ~150 ms`, `SBC ~200 ms`). Wired/USB headphones into your phone give the fastest ~20–40 ms sync.

---

## Safe & Private

- **100% Local Wi-Fi:** No cloud servers, no accounts, no ads, no tracking.
- **Minimal Permissions:** Zero mic, zero Shizuku, zero Developer Mode, zero ADB. Open Source (MIT).
- Free builds may show a Windows SmartScreen or Android "Unknown source" prompt; verify files with `SHA256SUMS.txt`.

<details>
<summary><b>Build from Source (Developers)</b></summary>

- **Windows:** `cd native/pulsebridge-windows && npm ci && npx tauri build --bundles nsis`
- **Android:** `cd native/pulsebridge-android && gradle assembleRelease`
- **Tests:** `cargo test --lib` and `npm run lint && npm test`

</details>
