# BrickEmuPy for Android

Native Android port of [BrickEmuPy](https://github.com/azya52/BrickEmuPy) built with **Kotlin**, **Jetpack Compose**, **Material 3 Expressive**, and **Chaquopy 17 (CPython 3.12)** running all 21 unmodified BrickEmuPy CPU/sound cores and peripherals.

## Features

- **Full Core Compatibility (21 MCU Cores + 74 Handheld Configs)**: Runs BrickEmuPy's exact Python cores (`E0C6200`, `HT943`, `HTG12N0`, `EM73000`, `KS56CX2X`, `KS57C21308`, `KS57C2504`, `M37520`, `MSM50XX`, `SPLB20`, `LC5732`, `T6770S`, `T7741`, `D750X`, `SPL02`, `SPL03`, `SPL81408`, `SPLB32`, `STK55C324`, `GPL191X`, `SPL61X`) and all peripherals (`direct_input`, `matrix_input`, `HT24LCXX` persistent EEPROM saves, `svg_output`, etc.).
- **Material 3 Expressive UI**: Built with `MaterialExpressiveTheme`, `MotionScheme.expressive()` spring physics, `HorizontalFloatingToolbar`, morphing `LoadingIndicator`, Material You dynamic wallpaper colors, and Light/Dark/System themes.
- **System Files Selector (Android SAF)**:
  - Open individual `.brick`, `.svg`, `.bin`, or `.srom` files from device storage (`OpenDocument`).
  - Link an entire system folder (`OpenDocumentTree`) with persisted access to automatically discover `.brick` configs and ROM dumps.
  - Attach ROM files directly to any of the 30 bundled ROM-less handhelds (Tamagotchi, Digimon, Zelda, Super Mario Bros., Pocket Pikachu, etc.).
- **Selectable LCD Pixel Colors & Optics**:
  - 9 curated LCD presets (*Classic Ink*, *DMG Olive*, *Pocket Silver*, *Amber Backlight*, *Indiglo Cyan*, *Night Mint OLED*, *Crimson Virtual*, *Paper e-Ink*, and *Material You*).
  - Full HSV custom color mixer for Active LCD Pixels, LCD Backlight/Reflector Tint, Ghost Segments, and Drop Shadow.
  - Real-time sliders for Motion Blur, Ghost Segment opacity, Pixel Ink Contrast, and Shadow Depth.
- **Fully Configurable Controls**:
  - Multi-touch direct faceplate button tapping with adjustable hitbox padding & optional hitbox outlines.
  - Customizable floating on-screen arcade overlay with **interactive Drag-to-Edit Layout Mode** (drag any button anywhere, resize, toggle visibility, rename labels, choose Circle/Rounded/Pill/Expressive shapes, saved per game).
  - Configurable haptic feedback (*Off / Light / Crisp / Strong*) and slide-across directional buttons.
  - Interactive **Hardware Keyboard & Bluetooth/USB Gamepad Key Mapper** saved per game.
- **Native Low-Latency Audio**: 44.1 kHz Kotlin `AudioTrack` port of BrickEmuPy's piezo synthesizer with cycle-accurate SPLB32/toggle batching, volume control, and quick mute.
- **Android System Clock & Date Alignment**: Automatically synchronizes emulated watch/clock/virtual-pet devices with the Android system time and date on boot and on demand.
- **Full-Screen LCD Mode (Phone & Wear OS)**: Toggle between the full handheld casing SVG and an expanded edge-to-edge LCD view that fills the screen width on both Android phones and Wear OS watches.
- **Interactive Home Screen Widgets**: Choose any loaded/playable ROM from the widget configuration screen to pin its full handheld device SVG UI and live LCD directly onto your Android home screen with quick controls and tap-to-play launch.
- **Integrated Wear OS Companion App (`:wear`)**:
  - Same `applicationId` (`com.brickemupy.android`) and release signing key, packaged both as a standalone Wear OS APK (`armeabi-v7a` + `arm64-v8a`) and embedded inside the phone APK (`res/raw/android_wear_micro_apk.apk`) with Wearable Companion auto-install prompt and Wear APK export/share.
  - Full bidirectional sync over Wearable Data Layer (`ChannelClient` + `MessageClient`): pushes ROM bundles (`.brick`, `.svg`, `.bin`, `.srom`), live compressed CPU+RAM+EEPROM state snapshots, and your active LCD color palette between phone and watch.

## Building from Source

### Linux / macOS
```bash
cd android
./gradlew :wear:assembleRelease :app:assembleRelease
```
- Signed Phone APK (with embedded Wear companion): `android/app/build/outputs/apk/release/app-release.apk`
- Signed Wear OS APK: `android/wear/build/outputs/apk/release/wear-release.apk`

### Windows (One-Click Script)
Double-click `android/build-windows.bat` (or run `powershell -ExecutionPolicy Bypass -File android/build-windows.ps1`). It automatically installs any missing tools (Git, JDK 21, Python 3.12 + 3.10, Android SDK 36), generates a signing keystore if needed, builds and signs both Phone and Wear OS APKs, verifies both signatures, and saves a full build log (`brickemupy_android_build_*.log`).
