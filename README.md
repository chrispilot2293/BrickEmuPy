# Emugotchi (BrickEmuPy) Android & Wear OS Signed APKs (v2.0.1)

Signed with the same `brickemupy` release key (`com.brickemupy.android` / `com.brickemupy.watchface`) as all previous BrickEmuPy releases so **Emugotchi v2.0.1** upgrades cleanly in-place without losing ROMs, saves, or settings.

## Latest Release — v2.0.1 (`versionCode = 15`)

- **[Emugotchi-Android-v2.0.1-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.0.1-signed.apk)** — Main Android Phone/Tablet APK (includes embedded Wear OS Companion & Watch Face APKs for 1-click Wireless ADB Direct Install).
- **[Emugotchi-WearOS-v2.0.1-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.0.1-signed.apk)** — Standalone Wear OS Companion APK (`armeabi-v7a` + `arm64-v8a`).
- **[Emugotchi-WatchFace-v2.0.1-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.0.1-signed.apk)** — Pure Watch Face Format (WFF v2, `hasCode="false"`) Watch Face APK (`Emugotchi Live`, for Google Pixel Watch & Wear OS 4–6).
- **[SHA256SUMS.txt](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/SHA256SUMS.txt)** — SHA-256 verification checksums.

### Highlights in v2.0.1 (including all v1.6.0–v2.0.0 upgrades)

- **Emugotchi Rebrand & Custom Artwork**: Renamed display name to **Emugotchi** / **Emugotchi Live** (keeping package IDs unchanged for seamless updates), new spotted-egg adaptive Material You icon, and custom vector device shells for **Plus Color**, **Hexagontchi**, **iD**, **iD Melody**, **iD L**, **P's**, **4U**, **4U+**, and **Tamagotchi Mini 2017** (with all 256 LCD dot-matrix segments).
- **Wear OS Watch App Glitch & Control Fixes**: Fixed recycled-bitmap canvas glitches and concurrent VRAM thread contention via a single main-thread conflated renderer, removed the startup notification popup, prevented transient disconnects from overwriting Live Mirror mode, and added automatic mirror session wake/re-discovery on resume and button presses.
- **Native Color Series Tamagotchi Support (`maragotchi/tamaemu`, S1C33 C/NDK)**: Full 60 FPS native ARM64/x86_64 emulation of *Plus Color*, *Hexagontchi*, *iD*, *iD Melody*, *iD L*, *P's*, *4U*, and *4U+* (128×128 color LCD, hardware BCD RTC clock sync, 4U/4U+ NFC Touch Spot, persistent `.sav`, Home Screen Widget, and Wear OS Live Mirror).
- **High-FPS Watch Face & Persistent Watch Background Service**: Compact `200×200 RGB_565` interactive complication frames, cached ambient bitmap, Circular Arc Edge Icons, Swipe/Multi-Finger Controls, Angel/Umino/Morino Shell-Tap Sensor (pinch gesture, rapid center tap, or mic), and instant reopen (`< 20 ms`).
- **Fixed Local Clock & Date Sync**: Uses Android's native local timezone/DST calendar across Vintage (P1/P1J/P2/Angel/Morino/Umino/Genjintch/Yasashii/Mothra/Digimon), Connection/Plus (V3 & Uratama v16.0), Mini 2017, and Color Series devices.
- **Home Screen Widgets & Library Improvements**: Frameless SVG Controls mode with aligned button hitboxes, live audio, Wi-Fi/Mobile Cloud mirror fallback when Bluetooth is off, Stop ROM control, and chronological Tamagotchi-first library ordering.

---

## Previous Releases

- **v1.8.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.8.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.8.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.8.0-signed.apk)
- **v1.7.2**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.2-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.2-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.2-signed.apk)
- **v1.7.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.1-signed.apk)
- **v1.7.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.0-signed.apk)
- **v1.6.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.6.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.6.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.6.0-signed.apk)
- **v1.5.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.5.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.5.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.5.1-signed.apk)
