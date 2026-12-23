# Emugotchi (BrickEmuPy) Android & Wear OS Signed APKs (v2.1.1)

Signed with the same `brickemupy` release key (`com.brickemupy.android` / `com.brickemupy.watchface`) as all previous BrickEmuPy & Emugotchi releases so **Emugotchi v2.1.1** upgrades cleanly in-place without losing ROMs, saves, or settings.

## Latest Release — v2.1.1 (`versionCode = 17`)

- **[Emugotchi-Android-v2.1.1-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.1.1-signed.apk)** — Main Android Phone/Tablet APK (includes embedded Wear OS Companion & Watch Face APKs for 1-click Wireless ADB Direct Install).
- **[Emugotchi-WearOS-v2.1.1-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.1.1-signed.apk)** — Standalone Wear OS Companion APK (`armeabi-v7a` + `arm64-v8a`).
- **[Emugotchi-WatchFace-v2.1.1-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.1.1-signed.apk)** — Pure Watch Face Format (WFF v2, `hasCode="false"`) Watch Face APK (`Emugotchi Live`, for Google Pixel Watch & Wear OS 4–6).
- **[SHA256SUMS.txt](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/SHA256SUMS.txt)** — SHA-256 verification checksums.

### Highlights in v2.1.1

- **Wear OS AOD Pixel Ghosting & Dropout Fix (Mirror Mode)**: Dedicated non-anti-aliased AOD paints (`aodFillPaint`/`aodStrokePaint`), integer burn-in pixel snapping, sub-pixel dot dropout guard, explicit opaque black native canvas clears, OLED-matched 1 Hz AOD redraw cadence, stable non-blank VRAM hold buffer, instant wake redraw on `onExitAmbient`, and bumped Watch Face ambient bitmap resolution to `260×260`.
- **Manual Wear OS Mirror Link Selector**: Added **Mirror Link** toggle in the Wear OS Quick Menu to manually choose **Auto (BT → Wi-Fi)**, **Bluetooth**, or **Wi-Fi / Mobile Data** for Live Phone Mirror mode with instant reconnect.
- **25% Larger Wear OS Arc Icons**: Scaled circular edge arc icons up by 25% (`0.085×` diameter, clamped `19–43 px`) with widened arc spacing for crisp readability around round watch bezels.
- **Icon-Only Tamagotchi Attention Notifications**: Removed audio-based triggers completely so push notifications fire **only** when the dedicated Tamagotchi/Digimon Attention icon in VRAM is illuminated (with a 1.5 s continuous-lit confirmation, LCD self-test guard, and one-shot firing per illumination).
- **Self-Healing Live Home Screen Widget**: Fixed stuck `mainAppForeground` / `wearMirrorActive` flags (including when **Keep Running with Screen Off** is enabled), added passive live frame mirroring + direct button forwarding when an external phone engine is active, added a 5-second watchdog (`PowerManager.isInteractive`, stalled-thread auto-recovery, wake-lock renewal, and 30 s full `updateAppWidget()` re-bind), and wake-on-tap recovery.

---

## Previous Releases

- **v2.1.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.1.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.1.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.1.0-signed.apk)
- **v2.0.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.0.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.0.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.0.1-signed.apk)
- **v1.8.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.8.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.8.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.8.0-signed.apk)
- **v1.7.2**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.2-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.2-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.2-signed.apk)
- **v1.7.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.1-signed.apk)
- **v1.7.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.7.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.7.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.7.0-signed.apk)
- **v1.6.0**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.6.0-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.6.0-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.6.0-signed.apk)
- **v1.5.1**: [Android](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.5.1-signed.apk) · [Wear OS](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.5.1-signed.apk) · [Watch Face](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WatchFace-v1.5.1-signed.apk)
