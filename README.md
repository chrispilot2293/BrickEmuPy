# BrickEmuPy for Android & Wear OS

A native Android and Wear OS port of [azya52/BrickEmuPy](https://github.com/azya52/BrickEmuPy) — an accurate handheld LCD games and virtual pets emulator powered by all 21 unmodified BrickEmuPy MCU cores, reimagined for mobile with a **Material 3 Expressive** interface, **live real-time Home Screen Widgets** (including a **Frameless SVG Controls** mode with live audio), and an **integrated Wear OS companion app** with guided Wireless ADB installation and bidirectional ROM & state sync.

<p align="center">
  <img src="docs/screenshots/tamagotchi-umino.png" width="215" alt="Tamagotchi Umino on BrickEmuPy Android" />
  <img src="docs/screenshots/tamagotchi-uratama.png" width="215" alt="Tamagotchi Uratama with custom LCD ink and floating controls" />
  <img src="docs/screenshots/tamagotchi-yasashii.png" width="215" alt="Tamagotchi Yasashii on BrickEmuPy Android" />
  <img src="docs/screenshots/wearos-clock-sync.png" width="215" alt="Device Clock Sync and Wear OS Watch Companion settings" />
</p>

## What This Android Fork Adds

- **Material 3 Expressive UI**: Dynamic Material You wallpaper theming, expressive spring physics, floating quick-action toolbar, dark/light/system themes, and smooth SVG handheld rendering.
- **Real-Time Home Screen Widgets with Live Audio**: Pin any loaded ROM directly to your Android home screen with real-time LCD updates and live 44.1 kHz piezo sound (auto-pauses when the screen turns off or the main app is open). Choose between:
  - **Frameless SVG Controls Mode**: Floats the transparent handheld directly on your wallpaper with zero frame or separate button bar—tap the drawn SVG buttons directly, and tap the LCD screen to open the full app.
  - **Framed Mode**: Includes a live mute/unmute toggle, quick bottom buttons, and optional Full-Screen LCD mode.
- **Integrated Wear OS Companion App (Real-Time Live Mirror + Offline Mode)**: Play on your Wear OS watch (`armeabi-v7a` & `arm64-v8a`) with a built-in **3-step Wireless ADB Direct Installer** right inside the phone app. **Live Phone Mirror** streams real-time 256-byte LCD VRAM frames and instant watch button controls directly to/from your phone (giving zero-lag 4.00 MHz SPLB32 Uratama/Connection V3 play and 100% live Phone ↔ Watch state sync), while **Standalone Watch Mode** runs local ROMs offline from watch flash with state sync back to your phone.
- **Full-Screen LCD Mode (Phone & Wear OS)**: Expand the LCD display edge-to-edge to fill the screen width instead of keeping it inside the plastic handheld shell.
- **Android System Clock & Date Sync**: Automatically keeps supported virtual pet and watch clocks/dates aligned with your Android system clock on launch, resume, and during play.
- **Selectable LCD Pixel Colors & Optics**: 9 curated presets (*Classic Ink*, *DMG Olive*, *Indiglo Cyan*, *Amber Backlight*, *Material You*, etc.) plus a full HSV color mixer for active pixels, backlight/reflector tint, ghost segments, and drop shadows.
- **Fully Configurable Controls & SAF Storage Access**: Direct multi-touch faceplate tapping, drag-and-drop overlay layout editor, configurable haptics, hardware keyboard & Bluetooth/USB gamepad key mapping, and Android Storage Access Framework (SAF) file & folder picker.

---

## Installation (APK)

### 1. Install on Android Phone or Tablet
1. Download the latest signed APK:
   - **[BrickEmuPy-Android-v1.8.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-Android-v1.8.0-signed.apk)** *(includes the embedded Wear OS companion app)*
   - Verification checksums: **[SHA256SUMS.txt](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/SHA256SUMS.txt)**
2. Open the downloaded `.apk` file on your Android device.
3. If prompted, allow **Install unknown apps** for your browser or file manager, then tap **Install**.
4. Open **BrickEmuPy** — bundled Brick Games and freeware handhelds work immediately out of the box.

### 2. Install the Wear OS Companion App on Your Watch
Because BrickEmuPy is distributed directly as an APK rather than through Google Play, the phone app includes a built-in **Direct Wireless ADB Installer**:
1. Open **BrickEmuPy** on your phone and go to the **Controls** tab → **Wear OS Watch Companion**.
2. Tap **Direct Install to Watch (Wireless ADB)** and follow the 3-step on-screen wizard:
   - Connect your watch and phone to the same Wi-Fi network.
   - On your watch, unlock **Developer options** (*Settings → About watch → Software info → tap Build number 7 times*), then enable **ADB debugging** and **Wireless debugging**.
   - Tap **Pair new device** on your watch, enter (or auto-scan) the IP, Pairing Port, and 6-digit Pairing Code, then enter the main Wireless debugging Connection Port to push, install, and launch BrickEmuPy directly on your watch.
3. By default, the watch launches in **Live Phone Mirror** mode for zero-lag real-time synced play (including 4 MHz SPLB32 Tamagotchis!), or you can switch to **Standalone Watch** mode in the watch menu to play synced ROMs offline from local watch storage.

*(Prefer manual sideloading? You can also download the standalone **[BrickEmuPy-WearOS-v1.8.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/BrickEmuPy-WearOS-v1.8.0-signed.apk)** directly.)*

### 3. Add a Live Home Screen Widget
1. Long-press an empty space on your Android home screen and open **Widgets**.
2. Drag **BrickEmuPy Handheld** onto your home screen.
3. Pick any loaded/playable ROM from the selector, toggle **Frameless SVG Controls** (for direct SVG button taps with no frame) and **Live Widget Sound**, then tap **Place Live Device on Home Screen**.

---

## Loading External ROMs (Tamagotchi & Other Virtual Pets)

Several handhelds (such as Tamagotchi, Digimon, Zelda Game Watch, and Super Mario Bros. Game Watch) are distributed **without** copyrighted ROM dumps.

> **Tip:** Community-preserved ROM dumps for Tamagotchi and other classic LCD handhelds can be found on **[archive.org](https://archive.org)**.

Once you have a ROM file (`.bin` / `.srom`) or custom `.brick` package on your phone:
1. Open the **Library** tab in BrickEmuPy.
2. Tap any handheld marked **Needs ROM** to attach its `.bin` (and optional `.srom`) file directly via Android's system file selector, **or** tap **Link Folder** to grant access to a whole folder of ROM dumps and `.brick` configs at once.

---

## List of Emulated Handheld Games

* **Brick Games**
  * Brick Game E-23 PLUS MARK II 96 in 1 (HT-943D0) (An [article](https://habr.com/ru/articles/773040/) describing the reverse engineering.)
  * Brick Game E-88 8 in 1 (HT-943E5)
  * Brick Game E-S88 8 in 1 (EM73)
  * Brick Game E-33 2 in 1 (SC6383)
  * Block Game & Echo Key GA888 (Tetris Jr. clone) (HT-943I0)
  * Radio Shack Stack Challenge (C6246D2E)
  * Keychain 55 in 1 (HT-943I0)
  * Keychain GA-878 (BJ6220A)
  * Micon KC-32 (BJ6220A)
  * Apollo 126 in 1 B0202 (SPL02)
  * Apollo 18 in 1 B0302 (SPL03)
  * McDonald's Chicken Nugget, 2023 (SPL81408) *(distributed without ROM)*
* **Virtual Pets**
  * Tamagotchi P1 *(distributed without ROM)*
  * Tamagotchi P1 Japanese *(distributed without ROM)*
  * Tamagotchi P2 *(distributed without ROM)*
  * Tamagotchi Mothra *(distributed without ROM)*
  * Tamagotchi Angel *(distributed without ROM)*
  * Tamagotchi Umino *(distributed without ROM)*
  * Tamagotchi Morino *(distributed without ROM)*
  * Tamagotchi Genjintch *(distributed without ROM)*
  * Tamagotchi Yasashii *(distributed without ROM)*
  * Tamagotchi Connection V3 (SPLB32) *(distributed without ROM)*
  * Tamagotchi Uratama, 2006 (SPLB32) *(distributed without ROM)*
  * Tamagotchi Mini 2017 (GPL191X) *(distributed without ROM)*
  * Digimon Ver. 1JA *(distributed without ROM)*
  * Digimon Ver. 1JB *(distributed without ROM)*
  * Digimon Ver. 1ES *(distributed without ROM)*
  * Digimon Ver. 2J *(distributed without ROM)*
  * Digimon Ver. 3J *(distributed without ROM)*
  * Digimon Ver. 4J *(distributed without ROM)*
  * D-Power Digivice EU 1.01, 2001 (SPL61X) *(distributed without ROM)*
  * D-Tector Digivice US 2.00, 2002 (SPL191X) *(distributed without ROM)*
  * Nikko virtual pet
  * Pocket Pikachu *(distributed without ROM)*
  * Mickey Deluxe Virtual Game virtual pet (HTGT43N0)
  * Apollo 2 in 1 virtual pet (SPLB20)
  * Apollo Prince & Princess (SPLB20)
  * Apollo 8 in 1 virtual pet (SPLB20)
  * Elfin Twins GM-021
  * Pocket Puppy (KS57C21308)
  * Big Cat 9-in-1 (SPLB20)
  * Super Gyaoppi 9-in-1, 1997 (SPLB20)
  * Hitorikko Chicken, 1997 (EM73362)
  * Hitorikko Dinosaur, 1997 (EM73362)
  * Mini Pets 8-in-1 (EM73362)
* **Other LCD Games**
  * Epoch Chibi Pachi Alien Fever
  * Formel 1 (Hartung Spiele Berlin/Epoch)
  * The Legend of Zelda Game Watch *(distributed without ROM)*
  * Super Mario Bros. Game Watch *(distributed without ROM)*
  * Space Intruder TK-150I (HTB943R0)
  * Mame Game Tamagotch (HTGL43Q0) *(distributed without ROM)*
  * Mame Galaxian (HTB943R0) *(distributed without ROM)*
  * Keychain Pin Ball (HT-943I0)
  * Hiro Pocket Boy No.2, 1993 (Sanyo LC5732)
  * Gundam Space Combat 3 in 1 (Toshiba 6770S)
  * Epoch Monster Panic
  * Bandai Pengo (Toshiba 6941)
  * Gakken Jumping Boy / Pyonkichi / Lansay La Traversée (Toshiba T6813)
  * Bandai Power Fishing, 1984 (Toshiba 7790)
  * Gakken Soccer LCD Card Game, 1981 (Toshiba 6814)
  * Popy (Bandai) Animest Dorayaki House DO-01, 1983 (Toshiba 6922)
  * Popy (Bandai) Animest Parman Dai-Pinch PA-01, 1983 (Toshiba 6923)
  * Popy (Bandai) Animest Isoge! Doraemon DO-02, 1983 (Toshiba 6981)
  * Popy (Bandai) Animest Dr. Slump Arale Ncha! Bycha AR-03, 1982 (Toshiba 6815)
  * Popy (Bandai) Animest Space Cobra Professional CO-02, 1982 (Toshiba 6850)
  * Gakken Tom & Jerry Prank, 1983 (Toshiba 6909)
  * Koto Laboratory & HIRO Kunekunetchyo, 1997 (Samsung KS57C2504)
  * Spica D'Artagnan SH-002B (Toshiba T7717S)
  * Edla Game Space Rescue, 1989? (Sanyo LC5732)
  * Bandai SD Gundam Gaiden II, 1985 (Toshiba 7704)
  * Mini Classics Soccer, 1998/2004 (STK55C324) *(distributed without ROM)*
  * Puyolin (ぷよりん), 1997 (HT-943Q0)

---

## Credits

All original CPU cores, peripherals, and handheld SVG assets are from [azya52/BrickEmuPy](https://github.com/azya52/BrickEmuPy).
