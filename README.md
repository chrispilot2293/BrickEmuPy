# Emugotchi (BrickEmuPy for Android & Wear OS)

**Emugotchi** is a native Android and Wear OS port of [azya52/BrickEmuPy](https://github.com/azya52/BrickEmuPy) + native C S1C33 Color Tamagotchi support powered by [maragotchi/tamaemu](https://github.com/maragotchi/tamaemu) — an accurate handheld LCD games and virtual pets emulator featuring all 21 BrickEmuPy MCU cores **plus full Color Series Tamagotchi emulation** (*Plus Color*, *Hexagontchi*, *iD*, *iD Melody*, *iD L*, *P's*, *4U*, and *4U+*), reimagined for mobile with a **Material 3 Expressive** interface, **custom vector device shells & app icon**, **live real-time Home Screen Widgets** (including a **Frameless SVG Controls** mode with live audio), an **integrated Wear OS companion app** with persistent background running, and a **high-FPS interactive WFF Watch Face**.

<p align="center">
  <img src="docs/screenshots/tamagotchi-umino.png" width="215" alt="Tamagotchi Umino on Emugotchi Android" />
  <img src="docs/screenshots/tamagotchi-uratama.png" width="215" alt="Tamagotchi Uratama with custom LCD ink and floating controls" />
  <img src="docs/screenshots/tamagotchi-yasashii.png" width="215" alt="Tamagotchi Yasashii on Emugotchi Android" />
  <img src="docs/screenshots/wearos-clock-sync.png" width="215" alt="Device Clock Sync and Wear OS Watch Companion settings" />
</p>

## What This Android Fork Adds (v2.1.0)

- **Emugotchi Rebrand & Custom Artwork**: Renamed to **Emugotchi** (preserving the `com.brickemupy.android` package ID for seamless in-place updates) with a brand-new adaptive spotted-egg launcher icon and custom high-detail vector device shells for **Plus Color**, **Hexagontchi**, **iD**, **iD Melody**, **iD L**, **P's**, **4U**, **4U+**, and **Tamagotchi Mini 2017**.
- **Per-Device LCD Pixel Colors**: Customize pixel ink, backlight/reflector tint, ghost segments, and drop shadows independently for each handheld (with quick Default/Custom scope switching and "Set as Default").
- **Collapsible Play UI (FABs) & Top Status Toasts**: Collapse the Play tab's header, floating toolbar, and bottom nav bar into sleek floating FABs for all 3 menu sections (**Library**, **LCD Colors**, **Controls**) for an unobstructed handheld view, with clock sync & status toasts moved cleanly to the top of the screen.
- **Keep Running with Screen Off & Attention Call Notifications**: Optional foreground runner keeps your virtual pet active with the screen locked, paired with hardware-accurate **Attention Call Notifications** (monitoring VRAM attention icons & unsolicited call beeps) on both Phone and Wear OS.
- **Native Color Series Tamagotchi Support (`maragotchi/tamaemu`, S1C33 C/NDK)**: Full 60 FPS native ARM64/x86_64 emulation of **Tamagotchi Plus Color**, **Plus Color Hexagontchi**, **Tamagotchi iD**, **Tamagotchi iD Melody**, **Tamagotchi iD L**, **Tamagotchi P's**, **Tamagotchi 4U**, and **Tamagotchi 4U+** (including 128×128 pixel-art color LCD, hardware BCD RTC clock sync, 4U/4U+ NFC Touch Spot, persistent NOR flash `.sav` & instant state snapshots, Home Screen Widget support, and Wear OS Live Mirror streaming!).
- **Material 3 Expressive UI**: Dynamic Material You wallpaper theming, expressive spring physics, floating quick-action toolbar, dark/light/system themes, chronological Tamagotchi-first library ordering, and smooth SVG handheld rendering.
- **Real-Time Home Screen Widgets with Live Audio**: Pin any loaded ROM directly to your Android home screen with real-time LCD updates and live 44.1 kHz piezo sound (auto-pauses when the screen turns off or the main app is open). Choose between **Frameless SVG Controls Mode** and **Framed Mode**.
- **Integrated Wear OS Companion App & Live Watch Face**: Built on the rock-solid glitch-free Wear OS rendering pipeline (`armeabi-v7a` & `arm64-v8a`) with a built-in **3-step Wireless ADB Direct Installer**, **Live Phone Mirror** (Bluetooth, Direct Wi-Fi TCP, and Cloud Sync over Wi-Fi/LTE), **Standalone Watch Mode**, **Circular Arc Edge Icons**, **Swipe/Multi-Finger Controls**, **Angel/Umino/Morino Shell-Tap Sensor**, **Watch Attention Alerts**, and the interactive **Emugotchi Live** WFF Watch Face with lightweight `200×200 RGB_565` live updates directly from the Wear OS app and inverted AMOLED AOD.
- **Full-Screen LCD Mode (Phone & Wear OS)**: Expand the LCD display edge-to-edge to fill the screen width instead of keeping it inside the plastic handheld shell.
- **Accurate Android Local Clock & Date Sync**: Uses Android's native timezone/DST calendar to align **Vintage** (P1, P1J, P2, Angel, Morino, Umino, Genjintch, Yasashii, Mothra, Digimon V1–V4), **Connection/Plus** (V3 EU/US & Uratama v16.0), **Mini 2017**, and **Color Series** (S1C33 hardware BCD RTC) clocks and dates automatically.
- **Fully Configurable Controls & SAF Storage Access**: Direct multi-touch faceplate tapping, drag-and-drop overlay layout editor, configurable haptics, hardware keyboard & Bluetooth/USB gamepad key mapping, and Android Storage Access Framework (SAF) file & folder picker.

---

## Installation (APK)

### 1. Install on Android Phone or Tablet
1. Download the latest signed APK:
   - **[Emugotchi-Android-v2.1.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-Android-v2.1.0-signed.apk)** *(includes the embedded Wear OS companion app & Watch Face — installs cleanly over previous releases)*
   - Verification checksums: **[SHA256SUMS.txt](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/SHA256SUMS.txt)**
2. Open the downloaded `.apk` file on your Android device.
3. If prompted, allow **Install unknown apps** for your browser or file manager, then tap **Install**.
4. Open **Emugotchi** — bundled Brick Games and freeware handhelds work immediately out of the box.

### 2. Install the Wear OS Companion App & Watch Face on Your Watch
Because Emugotchi is distributed directly as an APK rather than through Google Play, the phone app includes a built-in **Direct Wireless ADB Installer**:
1. Open **Emugotchi** on your phone and go to the **Controls** tab → **Wear OS Watch Companion**.
2. Tap **Direct Install to Watch (Wireless ADB)** and follow the 3-step on-screen wizard:
   - Connect your watch and phone to the same Wi-Fi network.
   - On your watch, unlock **Developer options** (*Settings → About watch → Software info → tap Build number 7 times*), then enable **ADB debugging** and **Wireless debugging**.
   - Tap **Pair new device** on your watch, enter (or auto-scan) the IP, Pairing Port, and 6-digit Pairing Code, then enter the main Wireless debugging Connection Port to push, install, and launch both the **Emugotchi** Wear OS app and **Emugotchi Live** Watch Face directly on your watch.
3. By default, the watch launches in **Live Phone Mirror** mode, or you can switch to **Standalone Watch** mode in the watch menu to play synced ROMs offline from local watch storage.

*(Prefer manual sideloading? You can also download the standalone **[Emugotchi-WearOS-v2.1.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WearOS-v2.1.0-signed.apk)** and **[Emugotchi-WatchFace-v2.1.0-signed.apk](https://github.com/chrispilot2293/BrickEmuPy-Android/raw/apk-releases/Emugotchi-WatchFace-v2.1.0-signed.apk)** directly.)*

### 3. Add a Live Home Screen Widget
1. Long-press an empty space on your Android home screen and open **Widgets**.
2. Drag **Emugotchi Handheld** onto your home screen.
3. Pick any loaded/playable ROM from the selector, toggle **Frameless SVG Controls** (for direct SVG button taps with no frame) and **Live Widget Sound**, then tap **Place Live Device on Home Screen**.

---

## Loading External ROMs (Tamagotchi & Other Virtual Pets)

Several handhelds (such as Classic & Color Tamagotchi, Digimon, Zelda Game Watch, and Super Mario Bros. Game Watch) are distributed **without** copyrighted ROM dumps.

> **Tip:** Community-preserved ROM dumps for Tamagotchi and other classic LCD handhelds can be found on **[archive.org](https://archive.org)**.

Once you have a ROM file (`.bin` / `.srom`) or custom `.brick` package on your phone:
1. Open the **Library** tab in Emugotchi.
2. Tap any handheld marked **Needs ROM** to attach its `.bin` (and optional `.srom`) file directly via Android's system file selector, **or** tap **Link Folder** to grant access to a whole folder of ROM dumps and `.brick` configs at once.

---

## List of Emulated Handheld Games

* **Tamagotchi (Chronological Order)**
  * Tamagotchi P1 Japanese, 1996 *(distributed without ROM)*
  * Tamagotchi P1, 1997 *(distributed without ROM)*
  * Tamagotchi P2, 1997 *(distributed without ROM)*
  * Tamagotchi Mothra, 1997 *(distributed without ROM)*
  * Tamagotchi Angel, 1997 *(distributed without ROM)*
  * Tamagotchi Genjintch, 1997 *(distributed without ROM)*
  * Tamagotchi Morino, 1998 *(distributed without ROM)*
  * Tamagotchi Umino, 1998 *(distributed without ROM)*
  * Tamagotchi Yasashii, 1998 *(distributed without ROM)*
  * Tamagotchi Connection V3 EU/US, 2006 (SPLB32) *(distributed without ROM)*
  * Tamagotchi Uratama, 2006 (SPLB32) *(distributed without ROM)*
  * **Tamagotchi Plus Color**, 2008 (S1C33 Color) *(distributed without ROM)*
  * **Tamagotchi Plus Color Hexagontchi**, 2009 (S1C33 Color) *(distributed without ROM)*
  * **Tamagotchi iD**, 2009 (S1C33 Color) *(distributed without ROM)*
  * **Tamagotchi iD Melody**, 2010 (S1C33 Color) *(distributed without ROM)*
  * **Tamagotchi iD L**, 2011 (S1C33 Color) *(distributed without ROM)*
  * **Tamagotchi P's**, 2012 (S1C33 Color) *(distributed without ROM)*
  * **Tamagotchi 4U**, 2014 (S1C33 Color + NFC Touch) *(distributed without ROM)*
  * **Tamagotchi 4U+**, 2015 (S1C33 Color + NFC Touch) *(distributed without ROM)*
  * Tamagotchi Mini 2017 (GPL191X) *(distributed without ROM)*
* **Digimon & Other Virtual Pets**
  * Digimon Ver. 1JA / 1JB / 1ES / 2J / 3J / 4J *(distributed without ROM)*
  * D-Power Digivice EU 1.01, 2001 (SPL61X) *(distributed without ROM)*
  * D-Tector Digivice US 2.00, 2002 (GPL191X) *(distributed without ROM)*
  * Nikko virtual pet, Pocket Pikachu *(no ROM)*, Mickey Deluxe, Apollo 2-in-1 / Prince & Princess / 8-in-1, Elfin Twins, Pocket Puppy, Big Cat 9-in-1, Super Gyaoppi 9-in-1, Hitorikko Chicken & Dinosaur, Mini Pets 8-in-1
* **Brick Games & Other Classic LCD Handhelds**
  * Brick Game E-23 PLUS MARK II 96-in-1, E-88, E-S88, E-33, GA888, Stack Challenge, Keychain 55-in-1, GA-878, Micon KC-32, Apollo 126-in-1 / 18-in-1, McDonald's Chicken Nugget *(no ROM)*, Zelda Game Watch *(no ROM)*, Super Mario Bros. Game Watch *(no ROM)*, and 25+ classic 1980s–1990s LCD handhelds.

---

## Credits & Licenses

- Original classic handheld CPU cores, peripherals, and SVG assets: [azya52/BrickEmuPy](https://github.com/azya52/BrickEmuPy).
- Color Series Tamagotchi (S1C33) emulation core: [maragotchi/tamaemu](https://github.com/maragotchi/tamaemu) (licensed under **GPL-3.0**; full license preserved in `android/app/src/main/cpp/tamaemu/LICENSE`).

