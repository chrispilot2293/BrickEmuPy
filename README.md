# Emugotchi (BrickEmuPy) Android & Wear OS Signed APKs (v2.1.0)

Signed with the same `brickemupy` release key (`com.brickemupy.android` / `com.brickemupy.watchface`) as all previous BrickEmuPy & Emugotchi releases so **Emugotchi v2.1.0** upgrades cleanly in-place without losing ROMs, saves, or settings.

## Latest Release — v2.1.0 (`versionCode = 16`)

- **[Emugotchi-Android-v2.1.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.1.0-signed.apk)** — Main Android Phone/Tablet APK (includes embedded Wear OS Companion & Watch Face APKs for 1-click Wireless ADB Direct Install).
- **[Emugotchi-WearOS-v2.1.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.1.0-signed.apk)** — Standalone Wear OS Companion APK (`armeabi-v7a` + `arm64-v8a`).
- **[Emugotchi-WatchFace-v2.1.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.1.0-signed.apk)** — Pure Watch Face Format (WFF v2, `hasCode="false"`) Watch Face APK (`Emugotchi Live`, for Google Pixel Watch & Wear OS 4–6).
- **[SHA256SUMS.txt](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/SHA256SUMS.txt)** — SHA-256 verification checksums.

### Highlights in v2.1.0

- **Restored Stable Wear OS Rendering + Live Watch Face Sync (No FPS Tampering)**: Reverted the Wear OS companion runtime and frame cadences back to the rock-solid v1.8.0 (`f1b3700`) pipeline (removing the unstable `WearBackgroundService` & aggressive 20 FPS pushes that caused graphical glitches), while streaming live Watch Face updates cleanly from the Wear OS app (`WearLiveVramCache` + `200×200 RGB_565` interactive & cached ambient frames) with full Color Series (`S1C33`) support.
- **Per-Device LCD Pixel Color Profiles**: Customize active pixel, inactive ghost, screen background, and LCD presets individually per emulated handheld in the **LCD Colors** tab (with a quick scope switcher between the active device and default profile, plus **Use Default** and **Set as Default** actions). Applies across the Play screen, Library previews, and Home Screen Widgets.
- **Collapsible Play UI (3-Section FABs) & Top-Anchored Status Toast**: Tap the collapse button in the Play header (or toggle in Controls) to collapse the header, floating toolbar, and bottom navigation bar into compact edge FABs for **Library**, **LCD Colors**, and **Controls** plus an **Expand** FAB. Moved clock sync and status toasts to the **top of the screen** so they never block emulator controls on launch.
- **Keep Running with Screen Off**: New toggle in **Controls** runs a lightweight foreground keep-alive service (`EmugotchiKeepAliveService`) with a partial wake lock so your virtual pet keeps ticking in real time even when your phone screen turns off.
- **Attention Call Notifications (Phone & Wear OS)**: New toggle in both the phone **Controls** tab and the Wear OS Quick Menu detects when your Tamagotchi or Digimon calls for attention (via the dedicated Attention status icon in VRAM or unsolicited call-beep audio) and fires a high-priority notification on your phone and/or a haptic wrist alert on Wear OS.

---

## Previous Releases

- **v2.0.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.0.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.0.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.0.1-signed.apk)
- **v1.8.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.8.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.8.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.8.0-signed.apk)
- **v1.7.2**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.2-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.2-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.2-signed.apk)
- **v1.7.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.1-signed.apk)
- **v1.7.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.0-signed.apk)
- **v1.6.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.6.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.6.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.6.0-signed.apk)
- **v1.5.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.5.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.5.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.5.1-signed.apk)
