# Emugotchi (BrickEmuPy for Android & Wear OS)

**Emugotchi** is a native Android and Wear OS handheld LCD & virtual pet emulator powered by **100% pure-Kotlin (ART)** emulation cores ported from [azya52/BrickEmuPy](https://github.com/azya52/BrickEmuPy), [maragotchi/tamaemu](https://github.com/maragotchi/tamaemu) (`S1C33`), [oreo-fox/nijiiro-egg](https://github.com/oreo-fox/nijiiro-egg) (`GPBT03` ARM926 — Tamagotchi ON / Meets), and [infinition/capybara](https://github.com/infinition/capybara) (`SONIX_CM3` Cortex-M3 — Tamagotchi Paradise). Built with a **Material 3 Expressive** interface, **76+ switchable vector device shells**, **Dual-Device Concurrent Emulation & Virtual Linking**, **Tamagotchi P's Virtual Deco Pierce (VDP)**, **real-time Home Screen Widgets** (including **Frameless SVG Controls** with live audio), an **integrated Wear OS companion app**, and a **live interactive WFF Watch Face**.

<p align="center">
  <img src="docs/screenshots/tamagotchi-umino.png" width="215" alt="Tamagotchi Umino on Emugotchi Android" />
  <img src="docs/screenshots/tamagotchi-uratama.png" width="215" alt="Tamagotchi Uratama with custom LCD ink and floating controls" />
  <img src="docs/screenshots/tamagotchi-yasashii.png" width="215" alt="Tamagotchi Yasashii on Emugotchi Android" />
  <img src="docs/screenshots/wearos-clock-sync.png" width="215" alt="Device Clock Sync and Wear OS Watch Companion settings" />
</p>

## What This Android Fork Adds (v3.0.0)

- **100% Pure-Kotlin (ART) Emulation Cores**: Ported **E0C6200** (all vintage Tamagotchis + Digimon V1–V4), **SPLB32** (Connection V3 & Uratama), **HT943/HT4BIT/HTG12N0** (E23 96-in-1, Keychain 55-in-1, Brick Games), **S1C33** (all 8 Color Series Tamagotchis), **GPBT03 ARM926** (**Tamagotchi ON / Meets**), and **Sonix Cortex-M3** (**Tamagotchi Paradise** with rotary zoom dial & 44.1 kHz PCM audio) directly to Kotlin ART — zero Python GIL or C++ JNI overhead on both Phone and Wear OS! *(Python fallback retained for remaining obscure legacy brick-game MCUs.)*
- **Tamagotchi ON / Meets & Tamagotchi Paradise Support**: Full color emulation of **Tamagotchi ON / Meets** (Fairy, Magic, Wonder Garden, Pastel, Sanrio, Sweets, Fantasy) and **Tamagotchi Paradise** (Land, Water, Sky, Earth, Jade Forest + interactive side rotary zoom dial and live PCM synthesis).
- **Dual-Device Concurrent Emulation & Virtual Linking**: Run two emulated handhelds side-by-side right in the Play tab with live peer-to-peer **IR** (Connection V3 / Uratama / iD / iD L / P's / Plus Color), **NFC** (4U / 4U+), **UART** (Paradise), and **2-Pin** (Digimon) virtual linking.
- **Tamagotchi P's Virtual Deco Pierce (VDP)**: Attach `.vdp`, JPEG-wrapped TAMAGO DLC, or raw 256 KiB physical Deco Pierce SPI flash dumps directly from the Play tab header and eject anytime with clean NOR flash restoration.
- **76 Built-In Custom Device Shells + Custom SVG Import**: Switch shells live from the **Play tab's upper menu** (right alongside Watch Sync & Clock Sync) without resetting your pet, or import your own `.svg` shells.
- **Library Tab ROM File Switcher**: Swap or replace the attached `.bin` ROM file for any device directly from its Library card.
- **E23 Plus Mark II 96-in-1 UI Overhaul & Wear OS Anti-Ghosting Fix**: Tightened the E23 LCD alignment, disabled drop shadow by default, removed excess dead grey space between the display and buttons, renamed *Tamagotchi Connection V3*, and eliminated normal-display pixel ghosting on Wear OS mirror mode.
- **Per-Device LCD Pixel Colors, Collapsible FAB UI & Screen-Off Alerts**: Per-device LCD pixel/reflector styling, collapsible Play UI FABs, top-anchored status toasts, screen-off foreground keep-alive, and hardware-accurate Attention Call notifications on Phone & Wear OS.
- **Real-Time Home Screen Widgets & Integrated Wear OS Companion + Watch Face**: Live 44.1 kHz widget audio, Frameless SVG & Framed widget modes, built-in **3-step Wireless ADB Direct Installer**, Bluetooth/Wi-Fi/Cloud Live Mirror, Circular Arc Edge Icons, Swipe & Shell-Tap controls, and the **Emugotchi Live** WFF Watch Face.

---

## Installation (APK)

### 1. Install on Android Phone or Tablet
1. Download the latest signed APK:
   - **[Emugotchi-Android-v3.0.0-signed.apk](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-Android-v3.0.0-signed.apk)** *(includes the embedded Wear OS companion app & Watch Face — installs cleanly over previous releases)*
   - Verification checksums: **[SHA256SUMS.txt](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/SHA256SUMS.txt)**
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

*(Prefer manual sideloading? You can also download the standalone **[Emugotchi-WearOS-v3.0.0-signed.apk](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WearOS-v3.0.0-signed.apk)** and **[Emugotchi-WatchFace-v3.0.0-signed.apk](https://github.com/chrispilot2293/Emugotchi/raw/apk-releases/Emugotchi-WatchFace-v3.0.0-signed.apk)** directly.)*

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
2. Tap any handheld marked **Needs ROM** (or tap the **Change ROM** button on any playable card) to attach or swap its `.bin` file directly via Android's system file selector, **or** tap **Link Folder** to grant access to a whole folder of ROM dumps and `.brick` configs at once.

---

## List of Emulated Handheld Games

* **Tamagotchi (Chronological Order)**
  * Tamagotchi P1 Japanese, 1996 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi P1, 1997 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi P2, 1997 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Mothra, 1997 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Angel, 1997 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Genjintch, 1997 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Morino, 1998 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Umino, 1998 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Yasashii, 1998 (Kotlin E0C6200) *(distributed without ROM)*
  * Tamagotchi Connection V3 / Connection V3 (US), 2006 (Kotlin SPLB32 + IR Link) *(distributed without ROM)*
  * Tamagotchi Uratama, 2006 (Kotlin SPLB32 + IR Link) *(distributed without ROM)*
  * **Tamagotchi Plus Color**, 2008 (Kotlin S1C33 Color + IR Link) *(distributed without ROM)*
  * **Tamagotchi Plus Color Hexagontchi**, 2009 (Kotlin S1C33 Color + IR Link) *(distributed without ROM)*
  * **Tamagotchi iD**, 2009 (Kotlin S1C33 Color + IR Link) *(distributed without ROM)*
  * **Tamagotchi iD Melody**, 2010 (Kotlin S1C33 Color + IR Link) *(distributed without ROM)*
  * **Tamagotchi iD L**, 2011 (Kotlin S1C33 Color + IR Link) *(distributed without ROM)*
  * **Tamagotchi P's**, 2012 (Kotlin S1C33 Color + VDP + IR Link) *(distributed without ROM)*
  * **Tamagotchi 4U**, 2014 (Kotlin S1C33 Color + NFC Link) *(distributed without ROM)*
  * **Tamagotchi 4U+**, 2015 (Kotlin S1C33 Color + NFC Link) *(distributed without ROM)*
  * Tamagotchi Mini 2017 (GPL191X) *(distributed without ROM)*
  * **Tamagotchi ON / Meets**, 2018 (Kotlin GPBT03 ARM926 Color) *(distributed without ROM)*
  * **Tamagotchi Paradise**, 2025 (Kotlin Sonix Cortex-M3 Color + Rotary Dial + UART Link) *(distributed without ROM)*
* **Digimon & Other Virtual Pets**
  * Digimon Ver. 1JA / 1JB / 1ES / 2J / 3J / 4J (Kotlin E0C6200 + 2-Pin Link) *(distributed without ROM)*
  * D-Power Digivice EU 1.01, 2001 (SPL61X) *(distributed without ROM)*
  * D-Tector Digivice US 2.00, 2002 (GPL191X) *(distributed without ROM)*
  * Nikko virtual pet, Pocket Pikachu *(no ROM)*, Mickey Deluxe, Apollo 2-in-1 / Prince & Princess / 8-in-1, Elfin Twins, Pocket Puppy, Big Cat 9-in-1, Super Gyaoppi 9-in-1, Hitorikko Chicken & Dinosaur, Mini Pets 8-in-1
* **Brick Games & Other Classic LCD Handhelds**
  * Brick Game E-23 PLUS MARK II 96-in-1 (Kotlin HT943), E-88, E-S88, E-33, GA888, Stack Challenge, Keychain 55-in-1 (Kotlin HT943), GA-878, Micon KC-32, Apollo 126-in-1 / 18-in-1, McDonald's Chicken Nugget *(no ROM)*, Zelda Game Watch *(no ROM)*, Super Mario Bros. Game Watch *(no ROM)*, and 25+ classic 1980s–1990s LCD handhelds.

---

## Credits & Licenses

- Original classic handheld CPU cores, peripherals, and SVG assets: [azya52/BrickEmuPy](https://github.com/azya52/BrickEmuPy).
- Color Series Tamagotchi (S1C33) emulation architecture: [maragotchi/tamaemu](https://github.com/maragotchi/tamaemu) (GPL-3.0).
- Tamagotchi ON / Meets (GPBT03 / ARM926) emulation architecture: [oreo-fox/nijiiro-egg](https://github.com/oreo-fox/nijiiro-egg).
- Tamagotchi Paradise (Sonix SNC73410 Cortex-M3) emulation architecture: [infinition/capybara](https://github.com/infinition/capybara).
