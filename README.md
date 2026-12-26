# Emugotchi (BrickEmuPy) Android & Wear OS Signed APKs (v3.0.0)

Signed with the same `brickemupy` release key (`com.brickemupy.android` / `com.brickemupy.watchface`) as all previous BrickEmuPy & Emugotchi releases so **Emugotchi v3.0.0** upgrades cleanly in-place without losing ROMs, saves, or settings.

## Latest Release — v3.0.0 (`versionCode = 18`)

- **[Emugotchi-Android-v3.0.0-signed.apk](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-Android-v3.0.0-signed.apk)** — Main Android Phone/Tablet APK (includes embedded Wear OS Companion & Watch Face APKs for 1-click Wireless ADB Direct Install).
- **[Emugotchi-WearOS-v3.0.0-signed.apk](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WearOS-v3.0.0-signed.apk)** — Standalone Wear OS Companion APK (`armeabi-v7a` + `arm64-v8a`).
- **[Emugotchi-WatchFace-v3.0.0-signed.apk](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WatchFace-v3.0.0-signed.apk)** — Pure Watch Face Format (WFF v2, `hasCode="false"`) Watch Face APK (`Emugotchi Live`, for Google Pixel Watch & Wear OS 4–6).
- **[SHA256SUMS.txt](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/SHA256SUMS.txt)** — SHA-256 verification checksums.

### Highlights in v3.0.0

- **100% Pure-Kotlin (ART) Emulation Cores**: Ported **E0C6200** (all vintage Tamagotchis + Digimon V1–V4), **SPLB32** (Connection V3 & Uratama), **HT943/HT4BIT/HTG12N0** (E23 96-in-1, Keychain 55-in-1, Brick Games), **S1C33** (all 8 Color Series Tamagotchis — removed C++ JNI `libtamaemu.so` completely), **GPBT03 ARM926** (**Tamagotchi ON / Meets**), and **Sonix Cortex-M3** (**Tamagotchi Paradise**) directly to Kotlin ART on both Phone and Wear OS.
- **Tamagotchi ON / Meets & Tamagotchi Paradise**: Added full color emulation for **Tamagotchi ON / Meets** (`oreo-fox/nijiiro-egg` architecture) and **Tamagotchi Paradise** (`infinition/capybara` architecture with interactive side rotary zoom dial, live 44.1 kHz PCM audio synthesis, and UART linking).
- **Dual-Device Concurrent Emulation & Virtual Linking**: Run two emulated handhelds simultaneously in a split-screen Play viewport with live peer-to-peer **IR** (Connection V3 / Uratama / Plus Color / iD / iD L / P's), **NFC** (4U / 4U+), **UART** (Paradise), and **2-Pin** (Digimon) virtual linking.
- **Tamagotchi P's Virtual Deco Pierce (VDP)**: Attach `.vdp` / TAMAGO DLC payloads or raw 256 KiB GD25Q20 SPI Deco Pierce dumps directly from the Play tab upper menu and eject cleanly anytime.
- **76 Built-In Custom Device Shells + Custom SVG Import**: Added the **Shell Switcher** button right in the Play tab's upper menu alongside Watch Sync & Clock Sync to switch between all 76 custom vector shells (or import your own `.svg`) live without resetting emulation.
- **Library Tab ROM File Switcher**: Added a per-device **Change ROM** button on every ROM-bearing card in the Library tab to swap ROM dumps anytime.
- **E23 Plus Mark II 96-in-1 UI Overhaul, Title Rename & Wear OS Mirror Anti-Ghosting Fix**: Renamed *Tamagotchi v3/eu* → **Tamagotchi Connection V3**, disabled drop shadow by default on E23 96-in-1, tightened its LCD reflector to match the pixel grid, removed 165 px of dead grey vertical space between display and buttons, and fixed normal-display pixel ghosting on Wear OS Mirror Mode.

---

## Previous Releases

- **v2.1.1**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-Android-v2.1.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WearOS-v2.1.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WatchFace-v2.1.1-signed.apk)
- **v2.1.0**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-Android-v2.1.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WearOS-v2.1.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WatchFace-v2.1.0-signed.apk)
- **v2.0.1**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-Android-v2.0.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WearOS-v2.0.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WatchFace-v2.0.1-signed.apk)
- **v1.8.0**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-Android-v1.8.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WearOS-v1.8.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WatchFace-v1.8.0-signed.apk)
- **v1.7.2**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-Android-v1.7.2-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WearOS-v1.7.2-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.2-signed.apk)
- **v1.7.1**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-Android-v1.7.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WearOS-v1.7.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.1-signed.apk)
- **v1.7.0**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-Android-v1.7.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WearOS-v1.7.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.0-signed.apk)
- **v1.6.0**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-Android-v1.6.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WearOS-v1.6.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WatchFace-v1.6.0-signed.apk)
- **v1.5.1**: [Android](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-Android-v1.5.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WearOS-v1.5.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/BrickEmuPy-WatchFace-v1.5.1-signed.apk)
