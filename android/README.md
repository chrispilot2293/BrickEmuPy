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
- **Real-Time Live Home Screen Widgets with Audio & Frameless SVG Controls**:
  - Choose any loaded/playable ROM from the widget selector to run live in real time on your home screen with 44.1 kHz piezo audio (automatically pauses when the screen turns off or when the main app is open).
  - **Frameless SVG Controls Mode**: Float the handheld directly on your wallpaper with zero frame or separate button bar—every drawn button on the SVG casing is mapped 1:1 to a live touch hitbox, and tapping the LCD screen launches the full app.
  - **Framed Mode**: Includes a live audio mute/unmute pill, refresh button, optional Full-Screen LCD mode, and quick bottom controls.
- **Integrated Wear OS Companion App (`:wear`) & Direct Wireless ADB Installer**:
  - Same `applicationId` (`com.brickemupy.android`) and release signing key, packaged both as a standalone Wear OS APK (`armeabi-v7a` + `arm64-v8a`) and embedded inside the phone APK (`res/raw/android_wear_micro_apk.apk`).
  - **Built-In 3-Step Wireless ADB Installer**: Guides you through enabling Wireless Debugging on your watch, auto-scans Wi-Fi via mDNS, pairs via Android 11+ TLS 1.3 + SPAKE2 using the 6-digit pairing code, pushes and installs the embedded Watch APK directly over Wi-Fi, and launches BrickEmuPy on the watch—no PC or Google Play required.
  - **Fast Local Watch Internal Storage Playback**: Pushes ROMs (`.brick`, `.svg`, `.bin`, `.srom`), compressed CPU+RAM+EEPROM state snapshots, and your LCD color palette directly into watch internal flash (zero streaming during play) with 24 FPS low-power watch rendering, cached ghost-segment layers, and a batched Python hot loop.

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
