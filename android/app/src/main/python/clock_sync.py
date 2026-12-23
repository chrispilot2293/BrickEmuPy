"""Aligns emulated handheld clocks & dates with the Android local system clock.

Uses Android's java.util.Calendar.getInstance() when running under Chaquopy so
local timezone & DST are ALWAYS accurate (CPython's time.localtime() on Android
defaults to UTC because Android omits /etc/localtime and POSIX TZ!).

Hardware-verified RAM clock layouts:
- SPLB32 Connection V3 (EU/US):
    RAM_OFFSET = 0x40 -> index = addr - 0x40
    0x81: seconds ones (0..9), 0x82: seconds tens (0..5)
    0x83: minutes ones (0..9), 0x84: minutes tens (0..5)
    0x85: hour 12h (1..12; 0 = unset), 0x86: PM flag (0 = AM, 1 = PM)
    0x13D: day ones (0..9), 0x13E: day tens (0..3), 0x13F: month (1..12)
- SPLB32 Uratama (v16.0):
    RAM_OFFSET = 0x40 -> index = addr - 0x40
    0x80: seconds ones (0..9), 0x81: seconds tens (0..5)
    0x82: minutes ones (0..9), 0x83: minutes tens (0..5)
    0x84: hour 12h (1..12; 0 = unset), 0x85: PM flag (0 = AM, 1 = PM)
    0x140: day ones (0..9), 0x141: day tens (0..3), 0x142: month (1..12)
- E0C6200 Vintage 24h (Tamagotchi P1, P1J, P2, Angel, Morino):
    4-bit nibbles at 0x10..0x15
    0x10: sec ones (0..9), 0x11: sec tens (0..5)
    0x12: min ones (0..9), 0x13: min tens (0..5)
    0x14: hour24 low nibble (h & 0xF), 0x15: hour24 high nibble (h >> 4; 2 = unset)
- E0C6200 Vintage Umino / Ocean (Tamagotchi Umino):
    4-bit nibbles at 0x10..0x18
    0x10: PM flag (0 = AM, 1 = PM)
    0x11: sec ones (0..9), 0x12: sec tens (0..5)
    0x13: min ones (0..9), 0x14: min tens (0..5)
    0x15: hour12 ones (1..12), 0x16: hour12 tens (0..1)
    0x17: hour24 ones (0..9), 0x18: hour24 tens (0..2)
- E0C6200 Vintage 12h (Digimon V1-V4, Tamagotchi Mothra, Genjintch, Yasashii):
    4-bit nibbles at 0x1A..0x1F
    0x1A: sec ones (0..9), 0x1B: sec tens (0..5)
    0x1C: min ones (0..9), 0x1D: min tens (0..5)
    0x1E: hour 12h (1..12; 0 = unset), 0x1F: PM flag (0 = AM, 1 = PM)
- GPL191X Tamagotchi Mini 2017:
    cpu._mem[0x97]: half-seconds (0..119)
    cpu._mem[0x98]: minutes (0..59)
    cpu._mem[0x99]: hours 24h (0..23)
"""

import time
from types import SimpleNamespace

SPLB32_RAM_OFFSET = 0x40

# Known game IDs from BrickEmuPy assets/*.brick
SPLB32_V3_IDS = {
    "89825286-9f23-4eb8-94c8-8eac22461378",  # Tamagotchi_v3_eu
    "cde2b25c-26ab-4255-af68-8c860d61e17d",  # Tamagotchi_v3_us
}

SPLB32_URATAMA_IDS = {
    "89fe2277-319d-41a1-b7c7-b568a8e64727",  # TamagotchiUratama_v16.0
}

E0C6200_TAMA_24H_IDS = {
    "49236f71-6338-4284-8aa0-93e250739d38",  # TamagotchiP1
    "5864af73-ddd9-4dcd-a5e7-2fa64a4a6c5a",  # TamagotchiP1J
    "caf3dcea-a286-493e-a7bb-0072c2cbdc26",  # TamagotchiP2
    "d7b4a30e-29a3-4d4b-ab6a-dcdd66fc01e8",  # TamagotchiAngel
    "3a513c02-f598-419e-bd5a-2ff0f6a23f98",  # TamagotchiMorino
}

E0C6200_UMINO_IDS = {
    "099fee90-a419-4595-8618-694806fb1721",  # TamagotchiUmino
}

E0C6200_12H_IDS = {
    "f2875365-d5e8-499b-8267-a25a505b04bb",  # DigimonV1ES
    "cb3dff80-38c4-40c2-9132-87e16da202b1",  # DigimonV1JA
    "71872598-4762-488e-aea0-300b22861333",  # DigimonV1JB
    "afcccb86-1210-4526-be21-40d4f248717f",  # DigimonV2J
    "b1b9c7c7-c2fb-4a99-8756-d8788f4b7972",  # DigimonV3J
    "39848e41-839f-4d86-838e-6bb2c8680fa0",  # DigimonV4J
    "36991475-506f-4b27-b3e1-f90f4374df75",  # TamagotchiMothra
    "26aef5d0-ed06-4c3e-be88-cfbd62da37b3",  # TamagotchiGenjintch
    "fbdd6952-910b-41fc-b93d-55315ed4aa14",  # TamagotchiYasashii
}

GPL191X_MINI_IDS = {
    "b72ad273-191f-4dec-893c-ef9f7ca14679",  # TamagotchiMini2017
}

PROFILE_NONE = None
PROFILE_SPLB32_V3 = "splb32_v3"
PROFILE_SPLB32_URATAMA = "splb32_uratama"
PROFILE_E0C6200_TAMA_24H = "e0c6200_tama_24h"
PROFILE_E0C6200_UMINO = "e0c6200_umino"
PROFILE_E0C6200_12H = "e0c6200_12h"
PROFILE_GPL191X_MINI = "gpl191x_mini"


def get_system_local_time():
    """Returns local (tm_year, tm_mon, tm_mday, tm_hour, tm_min, tm_sec) using Android's
    java.util.Calendar when available so timezone & DST match the device clock exactly."""
    try:
        from java.util import Calendar
        cal = Calendar.getInstance()
        return SimpleNamespace(
            tm_year=int(cal.get(Calendar.YEAR)),
            tm_mon=int(cal.get(Calendar.MONTH)) + 1,
            tm_mday=int(cal.get(Calendar.DAY_OF_MONTH)),
            tm_hour=int(cal.get(Calendar.HOUR_OF_DAY)),
            tm_min=int(cal.get(Calendar.MINUTE)),
            tm_sec=int(cal.get(Calendar.SECOND)),
        )
    except Exception:
        return time.localtime()


def detect_clock_profile(config: dict):
    core = config.get("core", "")
    game_id = config.get("id", "")
    face = str(config.get("face_path", "")).lower()

    if core == "SPLB32":
        if game_id in SPLB32_URATAMA_IDS or "uratama" in face or "entama" in face:
            return PROFILE_SPLB32_URATAMA
        if game_id in SPLB32_V3_IDS or "tamagotchi_v3" in face or "tamagotchiv3" in face:
            return PROFILE_SPLB32_V3
        return PROFILE_SPLB32_V3

    if core == "E0C6200":
        if game_id in E0C6200_UMINO_IDS or "umino" in face or "ocean" in face:
            return PROFILE_E0C6200_UMINO
        if (
            game_id in E0C6200_12H_IDS
            or "digimon" in face
            or "mothra" in face
            or "genjin" in face
            or "yasashii" in face
        ):
            return PROFILE_E0C6200_12H
        if game_id in E0C6200_TAMA_24H_IDS or "tamagotchi" in face:
            return PROFILE_E0C6200_TAMA_24H

    if core == "GPL191X":
        if game_id in GPL191X_MINI_IDS or "mini2017" in face or "tamagotchimini" in face:
            return PROFILE_GPL191X_MINI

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

    def trigger_recheck(self):
        """Call after resuming or importing saved state so drift is corrected promptly."""
        self._last_sync_mono = 0.0

    def _splb32_addrs(self):
        if self.profile == PROFILE_SPLB32_URATAMA:
            # Uratama: time 1 byte lower (0x80..0x85), date 3 bytes higher (0x140..0x142)
            return (0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x140, 0x141, 0x142)
        # Connection V3 EU/US
        return (0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x13D, 0x13E, 0x13F)

    def _read_seconds(self, cpu):
        if self.profile == PROFILE_GPL191X_MINI:
            mem = getattr(cpu, "_mem", None)
            if mem is None or len(mem) <= 0x99:
                return None
            hs = mem[0x97] & 0xFF
            m = mem[0x98] & 0xFF
            h = mem[0x99] & 0xFF
            if hs > 119 or m > 59 or h > 23:
                return None
            return hs // 2

        ram = getattr(cpu, "_RAM", None)
        if ram is None:
            return None

        if self.profile in (PROFILE_SPLB32_V3, PROFILE_SPLB32_URATAMA):
            a_s1, a_s10, a_m1, a_m10, a_hr, a_pm, _, _, a_mo = self._splb32_addrs()
            if len(ram) <= (a_mo - SPLB32_RAM_OFFSET):
                return None
            s1 = ram[a_s1 - SPLB32_RAM_OFFSET]
            s10 = ram[a_s10 - SPLB32_RAM_OFFSET]
            m1 = ram[a_m1 - SPLB32_RAM_OFFSET]
            m10 = ram[a_m10 - SPLB32_RAM_OFFSET]
            hr = ram[a_hr - SPLB32_RAM_OFFSET]
            pm = ram[a_pm - SPLB32_RAM_OFFSET]
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or hr < 1 or hr > 12 or pm > 1:
                return None
            return s10 * 10 + s1

        if self.profile == PROFILE_E0C6200_TAMA_24H:
            if len(ram) <= 0x15:
                return None
            s1, s10, m1, m10 = ram[0x10] & 0xF, ram[0x11] & 0xF, ram[0x12] & 0xF, ram[0x13] & 0xF
            h_lo = ram[0x14] & 0xF
            h_hi = ram[0x15] & 0xF
            if h_hi > 1:  # 2 = clock not set yet on P1/P2/Angel/Morino
                return None
            hr = h_lo + (h_hi << 4)
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or hr > 23:
                return None
            return s10 * 10 + s1

        if self.profile == PROFILE_E0C6200_UMINO:
            if len(ram) <= 0x18:
                return None
            pm = ram[0x10] & 0xF
            s1, s10, m1, m10 = ram[0x11] & 0xF, ram[0x12] & 0xF, ram[0x13] & 0xF, ram[0x14] & 0xF
            h12_1, h12_10 = ram[0x15] & 0xF, ram[0x16] & 0xF
            h24_1, h24_10 = ram[0x17] & 0xF, ram[0x18] & 0xF
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or pm > 1:
                return None
            if h12_1 > 9 or h12_10 > 1 or h24_1 > 9 or h24_10 > 2:
                return None
            h12 = h12_1 + 10 * h12_10
            h24 = h24_1 + 10 * h24_10
            if h24 > 23 or h12 < 1 or h12 > 12 or (h12 % 12) != (h24 % 12) or pm != (1 if h24 >= 12 else 0):
                return None
            return s10 * 10 + s1

        if self.profile == PROFILE_E0C6200_12H:
            if len(ram) <= 0x1F:
                return None
            s1, s10, m1, m10 = ram[0x1A] & 0xF, ram[0x1B] & 0xF, ram[0x1C] & 0xF, ram[0x1D] & 0xF
            hr = ram[0x1E] & 0xF
            pm = ram[0x1F] & 0xF
            if s1 > 9 or s10 > 5 or m1 > 9 or m10 > 5 or hr < 1 or hr > 12 or pm > 1:
                return None
            return s10 * 10 + s1

        return None

    def _read_time_of_day_sec(self, cpu):
        if self.profile == PROFILE_GPL191X_MINI:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            mem = cpu._mem
            return (mem[0x99] & 0xFF) * 3600 + (mem[0x98] & 0xFF) * 60 + sec

        ram = getattr(cpu, "_RAM", None)
        if ram is None:
            return None

        if self.profile in (PROFILE_SPLB32_V3, PROFILE_SPLB32_URATAMA):
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            _, _, a_m1, a_m10, a_hr, a_pm, _, _, _ = self._splb32_addrs()
            m = ram[a_m1 - SPLB32_RAM_OFFSET] + 10 * ram[a_m10 - SPLB32_RAM_OFFSET]
            hr12 = ram[a_hr - SPLB32_RAM_OFFSET]
            pm = ram[a_pm - SPLB32_RAM_OFFSET]
            h24 = (hr12 % 12) + (12 if pm else 0)
            return h24 * 3600 + m * 60 + sec

        if self.profile == PROFILE_E0C6200_TAMA_24H:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            m = (ram[0x12] & 0xF) + 10 * (ram[0x13] & 0xF)
            h24 = (ram[0x14] & 0xF) + ((ram[0x15] & 0xF) << 4)
            return h24 * 3600 + m * 60 + sec

        if self.profile == PROFILE_E0C6200_UMINO:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            m = (ram[0x13] & 0xF) + 10 * (ram[0x14] & 0xF)
            h24 = (ram[0x17] & 0xF) + 10 * (ram[0x18] & 0xF)
            return h24 * 3600 + m * 60 + sec

        if self.profile == PROFILE_E0C6200_12H:
            sec = self._read_seconds(cpu)
            if sec is None:
                return None
            m = (ram[0x1C] & 0xF) + 10 * (ram[0x1D] & 0xF)
            hr12 = ram[0x1E] & 0xF
            pm = ram[0x1F] & 0xF
            h24 = (hr12 % 12) + (12 if pm else 0)
            return h24 * 3600 + m * 60 + sec

        return None

    def write_time(self, cpu, month: int, day: int, hour24: int, minute: int, second: int, force: bool = False):
        """Writes Android system local time (and date for SPLB32 V3 / Uratama) into emulated RAM.

        Returns (success: bool, message: str).
        """
        if not self.is_supported:
            return (False, "This handheld does not have a syncable real-time clock")

        if self.profile == PROFILE_GPL191X_MINI:
            mem = getattr(cpu, "_mem", None)
            if mem is None or len(mem) <= 0x99:
                return (False, "GPL191X RAM unavailable")
            if not force and not self._clock_confirmed_running:
                if self._read_seconds(cpu) is None:
                    return (False, "Start the clock in-game first, then tap Sync again")
            hour24 = int(hour24) % 24
            minute = int(minute) % 60
            second = int(second) % 60
            mem[0x97] = second * 2
            mem[0x98] = minute
            mem[0x99] = hour24
            hour12 = (hour24 % 12) or 12
            ampm = "PM" if hour24 >= 12 else "AM"
            return (True, f"Synced clock to {hour12}:{minute:02d} {ampm}")

        ram = getattr(cpu, "_RAM", None)
        if ram is None:
            return (False, "CPU RAM unavailable")

        was_unset = self._read_seconds(cpu) is None
        if not force and not self._clock_confirmed_running and was_unset:
            return (False, "Start the clock in-game first, then tap Sync again")

        hour24 = int(hour24) % 24
        minute = int(minute) % 60
        second = int(second) % 60
        month = max(1, min(12, int(month)))
        day = max(1, min(31, int(day)))

        hour12 = (hour24 % 12) or 12
        is_pm = 1 if hour24 >= 12 else 0
        ampm = "PM" if is_pm else "AM"
        setup_hint = " (confirm clock once in-game if still on setup screen)" if was_unset else ""

        if self.profile in (PROFILE_SPLB32_V3, PROFILE_SPLB32_URATAMA):
            a_s1, a_s10, a_m1, a_m10, a_hr, a_pm, a_d1, a_d10, a_mo = self._splb32_addrs()
            if len(ram) <= (a_mo - SPLB32_RAM_OFFSET):
                return (False, "SPLB32 RAM size mismatch")
            ram[a_s1 - SPLB32_RAM_OFFSET] = second % 10
            ram[a_s10 - SPLB32_RAM_OFFSET] = second // 10
            ram[a_m1 - SPLB32_RAM_OFFSET] = minute % 10
            ram[a_m10 - SPLB32_RAM_OFFSET] = minute // 10
            ram[a_hr - SPLB32_RAM_OFFSET] = hour12
            ram[a_pm - SPLB32_RAM_OFFSET] = is_pm
            ram[a_d1 - SPLB32_RAM_OFFSET] = day % 10
            ram[a_d10 - SPLB32_RAM_OFFSET] = day // 10
            ram[a_mo - SPLB32_RAM_OFFSET] = month
            return (True, f"Synced clock & date to {hour12}:{minute:02d} {ampm} ({month}/{day}){setup_hint}")

        if self.profile == PROFILE_E0C6200_TAMA_24H:
            if len(ram) <= 0x15:
                return (False, "E0C6200 RAM size mismatch")
            ram[0x10] = second % 10
            ram[0x11] = second // 10
            ram[0x12] = minute % 10
            ram[0x13] = minute // 10
            ram[0x14] = hour24 & 0xF
            ram[0x15] = (hour24 >> 4) & 0xF
            return (True, f"Synced clock to {hour12}:{minute:02d} {ampm}{setup_hint}")

        if self.profile == PROFILE_E0C6200_UMINO:
            if len(ram) <= 0x18:
                return (False, "E0C6200 RAM size mismatch")
            ram[0x10] = is_pm
            ram[0x11] = second % 10
            ram[0x12] = second // 10
            ram[0x13] = minute % 10
            ram[0x14] = minute // 10
            ram[0x15] = hour12 % 10
            ram[0x16] = hour12 // 10
            ram[0x17] = hour24 % 10
            ram[0x18] = hour24 // 10
            return (True, f"Synced clock to {hour12}:{minute:02d} {ampm}{setup_hint}")

        if self.profile == PROFILE_E0C6200_12H:
            if len(ram) <= 0x1F:
                return (False, "E0C6200 RAM size mismatch")
            ram[0x1A] = second % 10
            ram[0x1B] = second // 10
            ram[0x1C] = minute % 10
            ram[0x1D] = minute // 10
            ram[0x1E] = hour12
            ram[0x1F] = is_pm
            return (True, f"Synced clock to {hour12}:{minute:02d} {ampm}{setup_hint}")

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
            if now_mono - self._sample_mono < 1.3:
                return False
            if sec_now != self._sample_sec:
                self._clock_confirmed_running = True
            else:
                self._sample_sec = sec_now
                self._sample_mono = now_mono
                return False

        # Re-check alignment every 6 seconds once confirmed running
        if self._last_sync_mono > 0.0 and (now_mono - self._last_sync_mono) < 6.0:
            return False

        tm = local_tm if local_tm is not None else get_system_local_time()
        want_tod = tm.tm_hour * 3600 + tm.tm_min * 60 + tm.tm_sec
        cur_tod = self._read_time_of_day_sec(cpu)
        if cur_tod is None:
            return False

        diff = (want_tod - cur_tod + 86400) % 86400
        if diff > 43200:
            diff = 86400 - diff

        date_mismatch = False
        if self.profile in (PROFILE_SPLB32_V3, PROFILE_SPLB32_URATAMA):
            ram = getattr(cpu, "_RAM", None)
            _, _, _, _, _, _, a_d1, a_d10, a_mo = self._splb32_addrs()
            if ram is not None and len(ram) > (a_mo - SPLB32_RAM_OFFSET):
                cur_day = ram[a_d1 - SPLB32_RAM_OFFSET] + 10 * ram[a_d10 - SPLB32_RAM_OFFSET]
                cur_month = ram[a_mo - SPLB32_RAM_OFFSET]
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
