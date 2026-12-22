"""Aligns emulated handheld clocks & dates with the Android system clock.

Supported hardware RAM clock layouts:
- SPLB32 (Tamagotchi Connection V3 EU/US & compatible):
    RAM_OFFSET = 0x40 -> index = addr - 0x40
    0x81: seconds ones (0..9)
    0x82: seconds tens (0..5)
    0x83: minutes ones (0..9)
    0x84: minutes tens (0..5)
    0x85: hour 12h (1..12; 0 = clock unset)
    0x86: PM flag (0 = AM, 1 = PM)
    0x13D: day ones (0..9)
    0x13E: day tens (0..3)
    0x13F: month (1..12)
- E0C6200 Tamagotchi (P1, P1J, P2, Angel, Morino, Umino, Genjintch, Yasashii):
    4-bit nibbles at 0x10..0x15
    0x10: seconds ones (0..9)
    0x11: seconds tens (0..5)
    0x12: minutes ones (0..9)
    0x13: minutes tens (0..5)
    0x14: hour24 low nibble (hour & 0xF)
    0x15: hour24 high nibble (hour >> 4)
- E0C6200 Digimon V1-V4 & Tamagotchi Mothra:
    4-bit nibbles at 0x1A..0x1F
    0x1A: seconds ones (0..9)
    0x1B: seconds tens (0..5)
    0x1C: minutes ones (0..9)
    0x1D: minutes tens (0..5)
    0x1E: hour 12h (1..12; 0 = clock unset)
    0x1F: PM flag (0 = AM, 1 = PM)
"""

import time

SPLB32_RAM_OFFSET = 0x40

# Known game IDs from BrickEmuPy assets/*.brick
SPLB32_V3_IDS = {
    "89825286-9f23-4eb8-94c8-8eac22461378",  # Tamagotchi_v3_eu
    "cde2b25c-26ab-4255-af68-8c860d61e17d",  # Tamagotchi_v3_us
}

E0C6200_TAMA_24H_IDS = {
    "49236f71-6338-4284-8aa0-93e250739d38",  # TamagotchiP1
    "5864af73-ddd9-4dcd-a5e7-2fa64a4a6c5a",  # TamagotchiP1J
    "caf3dcea-a286-493e-a7bb-0072c2cbdc26",  # TamagotchiP2
    "d7b4a30e-29a3-4d4b-ab6a-dcdd66fc01e8",  # TamagotchiAngel
    "3a513c02-f598-419e-bd5a-2ff0f6a23f98",  # TamagotchiMorino
    "099fee90-a419-4595-8618-694806fb1721",  # TamagotchiUmino
    "26aef5d0-ed06-4c3e-be88-cfbd62da37b3",  # TamagotchiGenjintch
    "fbdd6952-910b-41fc-b93d-55315ed4aa14",  # TamagotchiYasashii
}

E0C6200_DIGI_12H_IDS = {
    "f2875365-d5e8-499b-8267-a25a505b04bb",  # DigimonV1ES
    "cb3dff80-38c4-40c2-9132-87e16da202b1",  # DigimonV1JA
    "71872598-4762-488e-aea0-300b22861333",  # DigimonV1JB
    "afcccb86-1210-4526-be21-40d4f248717f",  # DigimonV2J
    "b1b9c7c7-c2fb-4a99-8756-d8788f4b7972",  # DigimonV3J
    "39848e41-839f-4d86-838e-6bb2c8680fa0",  # DigimonV4J
    "36991475-506f-4b27-b3e1-f90f4374df75",  # TamagotchiMothra
}

PROFILE_NONE = None
PROFILE_SPLB32_V3 = "splb32_v3"
PROFILE_E0C6200_TAMA_24H = "e0c6200_tama_24h"
PROFILE_E0C6200_DIGI_12H = "e0c6200_digi_12h"


def detect_clock_profile(config: dict):
    core = config.get("core", "")
    game_id = config.get("id", "")
    face = str(config.get("face_path", "")).lower()

    if core == "SPLB32":
        if game_id in SPLB32_V3_IDS or "tamagotchi_v3" in face or "tamagotchiv3" in face:
            return PROFILE_SPLB32_V3
        # Also allow sanity-checked V3 clock detection for compatible SPLB32 dumps
        return PROFILE_SPLB32_V3

    if core == "E0C6200":
        if game_id in E0C6200_DIGI_12H_IDS or "digimon" in face or "mothra" in face:
            return PROFILE_E0C6200_DIGI_12H
        if game_id in E0C6200_TAMA_24H_IDS or "tamagotchi" in face:
            return PROFILE_E0C6200_TAMA_24H

    return PROFILE_NONE


class DeviceClockSynchronizer:
    """Safely detects when a handheld's internal clock is running and aligns it to Android local time."""

    def __init__(self, config: dict, enabled: bool = True):
        self.profile = detect_clock_profile(config)
        self.enabled = bool(enabled)
        self._sample_sec = None
        self._sample_mono = 0.0
        self._clock_confirmed_running = False
        self._last_sync_mono = 0.0

    @property
    def is_supported(self) -> bool:
        return self.profile is not None

    def reset(self):
        self._sample_sec = None
        self._sample_mono = 0.0
        self._clock_confirmed_running = False
        self._last_sync_mono = 0.0

    def _read_seconds(self, cpu):
        ram = getattr(cpu, "_RAM", None)
        if ram is None:
            return None

        if self.profile == PROFILE_SPLB32_V3:
            if len(ram) <= (0x13F - SPLB32_RAM_OFFSET):
                return None
            s1 = ram[0x81 - SPLB32_RAM_OFFSET]
            s10 = ram[0x82 - SPLB32_RAM_OFFSET]
            m1 = ram[0x83 - SPLB32_RAM_OFFSET]
            m10 = ram[0x84 - SPLB32_RAM_OFFSET]
            hr = ram[0x85 - SPLB32_RAM_OFFSET]
            pm = ram[0x86 - SPLB32_RAM_OFFSET]
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or hr < 1 or hr > 12 or pm > 1:
                return None
            return s10 * 10 + s1

        if self.profile == PROFILE_E0C6200_TAMA_24H:
            if len(ram) <= 0x15:
                return None
            s1, s10, m1, m10 = ram[0x10], ram[0x11], ram[0x12], ram[0x13]
            hr = (ram[0x14] & 0xF) | ((ram[0x15] & 0xF) << 4)
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or hr > 23:
                return None
            return s10 * 10 + s1

        if self.profile == PROFILE_E0C6200_DIGI_12H:
            if len(ram) <= 0x1F:
                return None
            s1, s10, m1, m10 = ram[0x1A], ram[0x1B], ram[0x1C], ram[0x1D]
            hr = ram[0x1E]
            pm = ram[0x1F]
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or hr < 1 or hr > 12 or pm > 1:
                return None
            return s10 * 10 + s1

        return None

    def _read_time_of_day_sec(self, cpu):
        ram = getattr(cpu, "_RAM", None)
        if ram is None:
            return None

        if self.profile == PROFILE_SPLB32_V3:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            m = ram[0x83 - SPLB32_RAM_OFFSET] + 10 * ram[0x84 - SPLB32_RAM_OFFSET]
            hr12 = ram[0x85 - SPLB32_RAM_OFFSET]
            pm = ram[0x86 - SPLB32_RAM_OFFSET]
            h24 = (hr12 % 12) + (12 if pm else 0)
            return h24 * 3600 + m * 60 + sec

        if self.profile == PROFILE_E0C6200_TAMA_24H:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            m = ram[0x12] + 10 * ram[0x13]
            h24 = (ram[0x14] & 0xF) | ((ram[0x15] & 0xF) << 4)
            return h24 * 3600 + m * 60 + sec

        if self.profile == PROFILE_E0C6200_DIGI_12H:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            m = ram[0x1C] + 10 * ram[0x1D]
            hr12 = ram[0x1E]
            pm = ram[0x1F]
            h24 = (hr12 % 12) + (12 if pm else 0)
            return h24 * 3600 + m * 60 + sec

        return None

    def write_time(self, cpu, month: int, day: int, hour24: int, minute: int, second: int, force: bool = False):
        """Writes Android system time (and date for SPLB32 V3) into emulated RAM.

        Returns (success: bool, message: str).
        """
        if not self.is_supported:
            return (False, "This handheld does not have a syncable real-time clock")

        ram = getattr(cpu, "_RAM", None)
        if ram is None:
            return (False, "CPU RAM unavailable")

        if not force and not self._clock_confirmed_running:
            if self._read_seconds(cpu) is None:
                return (False, "Start the clock in-game first, then tap Sync again")

        hour24 = int(hour24) % 24
        minute = int(minute) % 60
        second = int(second) % 60
        month = max(1, min(12, int(month)))
        day = max(1, min(31, int(day)))

        hour12 = hour24 % 12
        if hour12 == 0:
            hour12 = 12
        is_pm = 1 if hour24 >= 12 else 0

        if self.profile == PROFILE_SPLB32_V3:
            if len(ram) <= (0x13F - SPLB32_RAM_OFFSET):
                return (False, "SPLB32 RAM size mismatch")
            ram[0x81 - SPLB32_RAM_OFFSET] = second % 10
            ram[0x82 - SPLB32_RAM_OFFSET] = second // 10
            ram[0x83 - SPLB32_RAM_OFFSET] = minute % 10
            ram[0x84 - SPLB32_RAM_OFFSET] = minute // 10
            ram[0x85 - SPLB32_RAM_OFFSET] = hour12
            ram[0x86 - SPLB32_RAM_OFFSET] = is_pm
            ram[0x13D - SPLB32_RAM_OFFSET] = day % 10
            ram[0x13E - SPLB32_RAM_OFFSET] = day // 10
            ram[0x13F - SPLB32_RAM_OFFSET] = month
            ampm = "PM" if is_pm else "AM"
            return (True, f"Synced clock & date to {hour12}:{minute:02d} {ampm} ({month}/{day})")

        if self.profile == PROFILE_E0C6200_TAMA_24H:
            if len(ram) <= 0x15:
                return (False, "E0C6200 RAM size mismatch")
            ram[0x10] = second % 10
            ram[0x11] = second // 10
            ram[0x12] = minute % 10
            ram[0x13] = minute // 10
            ram[0x14] = hour24 & 0xF
            ram[0x15] = (hour24 >> 4) & 0xF
            ampm = "PM" if is_pm else "AM"
            return (True, f"Synced clock to {hour12}:{minute:02d} {ampm}")

        if self.profile == PROFILE_E0C6200_DIGI_12H:
            if len(ram) <= 0x1F:
                return (False, "E0C6200 RAM size mismatch")
            ram[0x1A] = second % 10
            ram[0x1B] = second // 10
            ram[0x1C] = minute % 10
            ram[0x1D] = minute // 10
            ram[0x1E] = hour12
            ram[0x1F] = is_pm
            ampm = "PM" if is_pm else "AM"
            return (True, f"Synced clock to {hour12}:{minute:02d} {ampm}")

        return (False, "Unsupported clock profile")

    def poll_auto_sync(self, cpu, now_mono: float, local_tm=None) -> bool:
        """Called periodically (~1 Hz) from the emulation loop.

        Waits until the toy's clock is confirmed ticking (past initial setup screen),
        then aligns time & date to Android local time and keeps drift <= 2 seconds.
        """
        if not self.enabled or not self.is_supported:
            return False

        sec_now = self._read_seconds(cpu)
        if sec_now is None:
            self._sample_sec = None
            return False

        if not self._clock_confirmed_running:
            if self._sample_sec is None:
                self._sample_sec = sec_now
                self._sample_mono = now_mono
                return False
            if now_mono - self._sample_mono < 1.4:
                return False
            if sec_now != self._sample_sec:
                self._clock_confirmed_running = True
            else:
                # Still standing (user on initial time-setup screen); re-sample later
                self._sample_sec = sec_now
                self._sample_mono = now_mono
                return False

        # Re-check alignment every 8 seconds once confirmed running
        if self._last_sync_mono > 0.0 and (now_mono - self._last_sync_mono) < 8.0:
            return False

        tm = local_tm if local_tm is not None else time.localtime()
        want_tod = tm.tm_hour * 3600 + tm.tm_min * 60 + tm.tm_sec
        cur_tod = self._read_time_of_day_sec(cpu)
        if cur_tod is None:
            return False

        diff = (want_tod - cur_tod + 86400) % 86400
        if diff > 43200:
            diff = 86400 - diff

        date_mismatch = False
        if self.profile == PROFILE_SPLB32_V3:
            ram = getattr(cpu, "_RAM", None)
            if ram is not None and len(ram) > (0x13F - SPLB32_RAM_OFFSET):
                cur_day = ram[0x13D - SPLB32_RAM_OFFSET] + 10 * ram[0x13E - SPLB32_RAM_OFFSET]
                cur_month = ram[0x13F - SPLB32_RAM_OFFSET]
                date_mismatch = (cur_day != tm.tm_mday) or (cur_month != tm.tm_mon)

        self._last_sync_mono = now_mono
        if diff >= 2 or date_mismatch:
            ok, _ = self.write_time(
                cpu,
                month=tm.tm_mon,
                day=tm.tm_mday,
                hour24=tm.tm_hour,
                minute=tm.tm_min,
                second=tm.tm_sec,
                force=True,
            )
            return ok
        return False
