import json
import pickle
import queue
import struct
import threading
import time
import traceback
import zlib
from time import perf_counter_ns, sleep

from cores import cores_map
from peripherals import peripherals_map
from interconnect import Interconnect
from clock_sync import DeviceClockSynchronizer

FPS = 60
DISPLAY_UPDATE_NS = 1_000_000_000 / FPS
CYCLE_SKIP_TIMEOUT_NS = 350_000_000

CMD_QUIT = 0
CMD_PAUSE = 1
CMD_RESUME = 2
CMD_RESET = 3
CMD_SPEED = 4
CMD_BTN_PRESS = 5
CMD_BTN_RELEASE = 6
CMD_SYNC_CLOCK = 7
CMD_SET_AUTO_SYNC_CLOCK = 8

# Compact little-endian binary record per audio event (40 bytes):
#   int32  channel
#   int32  flags  (bit 0: isStop, bit 1: isNoise)
#   float64 freq
#   float64 amplitude
#   float64 goalTimeSec
#   float64 durationSec
_AUDIO_EVENT_STRUCT = struct.Struct("<iidddd")
_AUDIO_BATCH_FLUSH_THRESHOLD = 40 * 32  # flush after 32 events (~8 ms at 2 kHz toggle rate)


class AndroidEmulatorSession:
    """Thread-based Android wrapper around BrickEmuPy's unmodified CPU cores & peripherals."""

    def __init__(self, config_json: str, callbacks, auto_sync_clock: bool = True, target_fps: int = 60):
        self._config = json.loads(config_json)
        self._callbacks = callbacks
        self._cmd_queue = queue.Queue()
        self._wake_event = threading.Event()
        self._running = False
        self._paused = False
        self._thread = None

        self._cpu = None
        self._interconnect = None
        self._peripherals = []
        self._clock_sync = DeviceClockSynchronizer(self._config, enabled=auto_sync_clock)
        self._initial_state_bytes = None
        self._state_lock = threading.Lock()
        self._pending_import_state = None

        self._target_fps = max(5, min(60, int(target_fps)))
        self._display_update_ns = 1_000_000_000.0 / float(self._target_fps)
        self._last_vram = None
        self._vram_settle_frames = 0

        self._base_cycle_time_ns = 1e9 / float(self._config["clock"])
        self._cycle_time_ns = self._base_cycle_time_ns
        self._start_ns = perf_counter_ns()
        self._last_tick = self._start_ns
        self._next_display = self._start_ns
        self._last_clock_poll_ns = self._start_ns

        self._audio_buf = bytearray()

    def set_initial_state(self, state_bytes: bytes):
        self._initial_state_bytes = state_bytes

    def export_state_bytes(self):
        with self._state_lock:
            if self._cpu is None:
                return None
            return _pack_session_state(self._config, self._cpu, self._peripherals)

    def import_state_bytes(self, state_bytes):
        if state_bytes:
            self._pending_import_state = bytes(state_bytes)
            self._wake_event.set()

    def start(self):
        if self._running:
            return
        self._running = True
        self._thread = threading.Thread(
            target=self._run_loop,
            name="BrickEmuPy-CPU",
            daemon=True,
        )
        self._thread.start()

    def stop(self):
        if not self._running and self._thread is None:
            return
        self._running = False
        self._paused = False
        self._cmd_queue.put((CMD_QUIT,))
        self._wake_event.set()
        t = self._thread
        if t is not None and t is not threading.current_thread() and t.is_alive():
            t.join(timeout=2.0)
        self._thread = None
        with self._state_lock:
            self._flush_eeprom()
            self._cpu = None
            self._peripherals = []
            self._interconnect = None

    def pause(self):
        self._paused = True
        self._cmd_queue.put((CMD_PAUSE,))
        self._wake_event.set()

    def resume(self):
        self._paused = False
        self._cmd_queue.put((CMD_RESUME,))
        self._wake_event.set()

    def reset(self):
        self._cmd_queue.put((CMD_RESET,))
        self._wake_event.set()

    def set_speed(self, speed_multiplier: float):
        # speed_multiplier > 1.0 means faster (shorter cycle time)
        clamped = max(0.25, min(8.0, float(speed_multiplier)))
        self._cmd_queue.put((CMD_SPEED, 1.0 / clamped))

    def press_button(self, name: str):
        self._cmd_queue.put((CMD_BTN_PRESS, str(name)))
        self._wake_event.set()

    def release_button(self, name: str):
        self._cmd_queue.put((CMD_BTN_RELEASE, str(name)))
        self._wake_event.set()

    def set_auto_sync_clock(self, enabled: bool):
        self._cmd_queue.put((CMD_SET_AUTO_SYNC_CLOCK, bool(enabled)))

    def sync_clock_now(self, month: int, day: int, hour24: int, minute: int, second: int, force: bool = True):
        self._cmd_queue.put((CMD_SYNC_CLOCK, int(month), int(day), int(hour24), int(minute), int(second), bool(force)))

    def is_clock_sync_supported(self) -> bool:
        return self._clock_sync.is_supported

    # --- Interconnect callbacks ---
    def audio_handler(self, channel, data):
        batch_cyc = getattr(self._cpu, "_batch_cycles", 0.0) if self._cpu is not None else 0.0
        rel_time_sec = (self._last_tick + batch_cyc * self._cycle_time_ns - self._start_ns) / 1e9
        if data:
            flags = 2 if data[1] else 0
            freq = float(data[0])
            amplitude = float(data[2])
            duration = float(data[3]) if len(data) > 3 else 0.0
            self._audio_buf.extend(
                _AUDIO_EVENT_STRUCT.pack(int(channel), flags, freq, amplitude, rel_time_sec, duration)
            )
        else:
            self._audio_buf.extend(
                _AUDIO_EVENT_STRUCT.pack(int(channel), 1, 0.0, 0.0, rel_time_sec, 0.0)
            )

        if len(self._audio_buf) >= _AUDIO_BATCH_FLUSH_THRESHOLD:
            self._flush_audio()

    def _flush_audio(self):
        if self._audio_buf:
            payload = bytes(self._audio_buf)
            self._audio_buf.clear()
            self._callbacks.onAudioBatch(payload)

    def _reset_audio(self):
        self._audio_buf.clear()
        self._callbacks.onAudioReset()

    def serial_tx_handler(self, data):
        pass

    def svg_element_handler(self, element, visible):
        self._callbacks.onSvgElement(str(element), bool(visible))

    def _flush_eeprom(self):
        for dev in self._peripherals:
            mem_path = getattr(dev, "_mem_path", None)
            mem = getattr(dev, "_mem", None)
            if mem_path and mem is not None:
                try:
                    with open(mem_path, "wb") as f:
                        f.write(mem)
                except Exception:
                    pass

    def _init_core(self):
        core_name = self._config["core"]
        if core_name not in cores_map:
            raise ValueError(f"Unsupported CPU core: {core_name}")

        self._interconnect = Interconnect(self)
        self._cpu = cores_map[core_name]["core"](
            self._config["mask_options"],
            self._config["clock"],
            self._interconnect,
        )

        self._peripherals = []
        for name, value in self._config.get("peripherals", {}).items():
            if name in peripherals_map:
                dev = peripherals_map[name](value, self._interconnect)
                self._peripherals.append(dev)

        if self._initial_state_bytes:
            _unpack_and_apply_state(self._initial_state_bytes, self._config, self._cpu, self._peripherals)
            self._initial_state_bytes = None

    def _emit_vram(self, force: bool = False):
        vram = self._cpu.get_VRAM()
        if isinstance(vram, (bytes, bytearray)):
            payload = bytes(vram)
        else:
            payload = bytes(int(b) & 0xFF for b in vram)

        if force or payload != self._last_vram:
            self._last_vram = payload
            # Emit a few follow-up frames so liquid-crystal motion blur settles cleanly
            self._vram_settle_frames = 14 if self._target_fps >= 45 else 4
            self._callbacks.onVram(payload)
        elif self._vram_settle_frames > 0:
            self._vram_settle_frames -= 1
            self._callbacks.onVram(payload)

    def _reset_timing(self):
        now = perf_counter_ns()
        self._last_tick = now
        self._next_display = now

    def _process_commands(self) -> bool:
        while True:
            try:
                cmd = self._cmd_queue.get_nowait()
            except queue.Empty:
                return True

            op = cmd[0]
            if op == CMD_QUIT:
                return False
            elif op == CMD_PAUSE:
                self._paused = True
                self._reset_audio()
                self._flush_eeprom()
                self._emit_vram(force=True)
            elif op == CMD_RESUME:
                self._paused = False
                self._reset_audio()
                self._reset_timing()
                self._clock_sync.trigger_recheck()
                self._emit_vram(force=True)
            elif op == CMD_RESET:
                self._reset_audio()
                self._cpu.reset()
                self._clock_sync.reset()
                self._reset_timing()
                self._emit_vram(force=True)
            elif op == CMD_SPEED:
                self._reset_audio()
                self._cycle_time_ns = self._base_cycle_time_ns * cmd[1]
                self._reset_timing()
            elif op == CMD_BTN_PRESS:
                if not self._paused:
                    self._interconnect.emit_input(cmd[1], True)
            elif op == CMD_BTN_RELEASE:
                if not self._paused:
                    self._interconnect.emit_input(cmd[1], False)
            elif op == CMD_SET_AUTO_SYNC_CLOCK:
                self._clock_sync.enabled = cmd[1]
                if cmd[1]:
                    self._clock_sync.reset()
            elif op == CMD_SYNC_CLOCK:
                _, month, day, hour24, minute, second, force = cmd
                ok, msg = self._clock_sync.write_time(
                    self._cpu, month, day, hour24, minute, second, force=force
                )
                self._callbacks.onClockSyncResult(ok, msg)

    def _run_loop(self):
        try:
            self._init_core()
        except Exception as exc:
            self._callbacks.onError(f"{exc}\n{traceback.format_exc(limit=3)}")
            self._running = False
            return

        self._cycle_time_ns = self._base_cycle_time_ns
        self._start_ns = perf_counter_ns()
        self._last_clock_poll_ns = self._start_ns
        self._reset_timing()
        self._callbacks.onReady()
        self._emit_vram(force=True)

        cpu_clock = self._cpu.clock
        cpu_clock_batch = getattr(self._cpu, "clock_batch", None)
        emit_clock = self._interconnect.emit_clock
        has_clock_devices = bool(self._interconnect._clock_devices)
        perf_ns = perf_counter_ns
        display_update_ns = self._display_update_ns

        try:
            while self._running:
                if not self._process_commands():
                    break

                pending_state = self._pending_import_state
                if pending_state is not None:
                    self._pending_import_state = None
                    with self._state_lock:
                        _unpack_and_apply_state(pending_state, self._config, self._cpu, self._peripherals)
                    self._reset_audio()
                    self._reset_timing()
                    self._emit_vram(force=True)

                if self._paused:
                    self._wake_event.wait(0.25)
                    self._wake_event.clear()
                    continue

                ns = perf_ns()
                next_display = self._next_display
                cycle_time = self._cycle_time_ns
                last_tick = self._last_tick

                # Run up to the current wall clock or next display tick with minimal Python loop overhead
                target_tick = ns if ns < next_display else next_display

                if last_tick < target_tick:
                    step_count = 0
                    with self._state_lock:
                        if (not has_clock_devices) and (cpu_clock_batch is not None):
                            while last_tick < target_tick and self._running and not self._paused:
                                needed_cycles = (target_tick - last_tick) / cycle_time
                                chunk_cycles = needed_cycles if needed_cycles < 4096.0 else 4096.0
                                cycles = cpu_clock_batch(chunk_cycles)
                                last_tick += cycles * cycle_time
                                self._last_tick = last_tick
                                ns = perf_ns()
                                if ns >= next_display:
                                    break
                        elif has_clock_devices:
                            while last_tick < target_tick and self._running and not self._paused:
                                cycles = cpu_clock()
                                last_tick += cycles * cycle_time
                                self._last_tick = last_tick
                                emit_clock(cycles)
                                step_count += 1
                                if (step_count & 63) == 0:
                                    ns = perf_ns()
                                    if ns >= next_display:
                                        break
                        else:
                            while last_tick < target_tick and self._running and not self._paused:
                                cycles = cpu_clock()
                                last_tick += cycles * cycle_time
                                self._last_tick = last_tick
                                step_count += 1
                                if (step_count & 63) == 0:
                                    ns = perf_ns()
                                    if ns >= next_display:
                                        break
                    ns = perf_ns()

                if not self._running or self._paused:
                    continue

                self._flush_audio()

                if ns >= next_display:
                    self._next_display = next_display + display_update_ns
                    if ns - self._next_display > CYCLE_SKIP_TIMEOUT_NS:
                        self._next_display = ns + display_update_ns
                    self._emit_vram()

                    # Poll automatic Android clock/date alignment at ~1 Hz
                    if (ns - self._last_clock_poll_ns) >= 1_000_000_000:
                        self._last_clock_poll_ns = ns
                        self._clock_sync.poll_auto_sync(self._cpu, (ns - self._start_ns) / 1e9)
                elif self._last_tick > ns:
                    sleep_sec = (self._last_tick - ns) / 1e9
                    if sleep_sec > 0.0008:
                        sleep(min(sleep_sec, 0.016))

                if (ns - self._last_tick) > CYCLE_SKIP_TIMEOUT_NS:
                    # Catch up timing cleanly without wiping AudioEngine mid-beep!
                    self._last_tick = ns
        except Exception as exc:
            self._callbacks.onError(f"Emulation error: {exc}")
        finally:
            self._running = False
            self._reset_audio()
            with self._state_lock:
                self._flush_eeprom()
                self._cpu = None
                self._peripherals = []
                self._interconnect = None


def _is_plain_state_value(val, depth=0):
    if depth > 4:
        return False
    if val is None or isinstance(val, (bool, int, float, str, bytes, bytearray)):
        return True
    if isinstance(val, (list, tuple)):
        return all(_is_plain_state_value(x, depth + 1) for x in val)
    if isinstance(val, dict):
        return all(
            isinstance(k, (str, int)) and _is_plain_state_value(v, depth + 1)
            for k, v in val.items()
        )
    return False


_SKIP_STATE_KEYS = {
    "_ROM", "_SROM", "_rom_buf", "_interconnect", "_sound", "_execute", "_sfr_tbl",
    "_opcodes", "_mask", "_clock", "_mem_path",
}


def _snapshot_object_state(obj) -> dict:
    out = {}
    for k, v in vars(obj).items():
        if k in _SKIP_STATE_KEYS or callable(v):
            continue
        if _is_plain_state_value(v):
            if isinstance(v, bytearray):
                out[k] = bytes(v)
            elif isinstance(v, list):
                out[k] = list(v)
            elif isinstance(v, dict):
                out[k] = {
                    dk: (bytes(dv) if isinstance(dv, bytearray) else list(dv) if isinstance(dv, list) else dv)
                    for dk, dv in v.items()
                }
            else:
                out[k] = v
    return out


def _restore_object_state(obj, saved: dict):
    cur = vars(obj)
    for k, v in saved.items():
        if k not in cur or k in _SKIP_STATE_KEYS:
            continue
        existing = cur[k]
        if isinstance(existing, bytearray) and isinstance(v, (bytes, bytearray)):
            if len(existing) == len(v):
                existing[:] = v
            else:
                cur[k] = bytearray(v)
        elif isinstance(existing, list) and isinstance(v, list):
            cur[k] = list(v)
        elif isinstance(existing, dict) and isinstance(v, dict):
            restored = {}
            for dk, dv in v.items():
                if dk in existing and isinstance(existing[dk], bytearray) and isinstance(dv, (bytes, bytearray)):
                    restored[dk] = bytearray(dv)
                else:
                    restored[dk] = dv
            cur[k] = restored
        else:
            cur[k] = v


def _pack_session_state(config: dict, cpu, peripherals: list) -> bytes:
    payload = {
        "v": 1,
        "core": config.get("core", ""),
        "game_id": config.get("id", ""),
        "saved_epoch": time.time(),
        "cpu": _snapshot_object_state(cpu),
        "peripherals": [
            (type(p).__name__, _snapshot_object_state(p))
            for p in peripherals
        ],
    }
    return zlib.compress(pickle.dumps(payload, protocol=4), level=6)


def _unpack_and_apply_state(state_bytes: bytes, config: dict, cpu, peripherals: list) -> bool:
    if not state_bytes:
        return False
    try:
        payload = pickle.loads(zlib.decompress(bytes(state_bytes)))
        if payload.get("core") != config.get("core"):
            return False
        _restore_object_state(cpu, payload.get("cpu", {}))
        saved_periphs = payload.get("peripherals", [])
        for p, (p_name, p_state) in zip(peripherals, saved_periphs):
            if type(p).__name__ == p_name:
                _restore_object_state(p, p_state)
        return True
    except Exception:
        return False


def create_session(
    config_json: str,
    callbacks,
    auto_sync_clock: bool = True,
    initial_state_bytes=None,
    target_fps: int = 60,
) -> AndroidEmulatorSession:
    sess = AndroidEmulatorSession(
        config_json,
        callbacks,
        auto_sync_clock=auto_sync_clock,
        target_fps=target_fps,
    )
    if initial_state_bytes:
        sess.set_initial_state(bytes(initial_state_bytes))
    return sess


class _HeadlessSink:
    def audio_handler(self, channel, data):
        pass

    def serial_tx_handler(self, data):
        pass

    def svg_element_handler(self, element, visible):
        pass


def run_headless_snapshot(
    config_json: str,
    state_bytes=None,
    press_button: str = "",
    step_ms: int = 180,
):
    """Steps a handheld headlessly for widget preview/interaction and returns (vram_bytes, state_bytes)."""
    cfg = json.loads(config_json)
    core_name = cfg["core"]
    if core_name not in cores_map:
        raise ValueError(f"Unsupported CPU core: {core_name}")

    sink = _HeadlessSink()
    interconnect = Interconnect(sink)
    cpu = cores_map[core_name]["core"](cfg["mask_options"], cfg["clock"], interconnect)
    peripherals = []
    for name, value in cfg.get("peripherals", {}).items():
        if name in peripherals_map:
            peripherals.append(peripherals_map[name](value, interconnect))

    if state_bytes:
        _unpack_and_apply_state(bytes(state_bytes), cfg, cpu, peripherals)

    clock_hz = float(cfg["clock"])
    cpu_clock = cpu.clock
    cpu_clock_batch = getattr(cpu, "clock_batch", None)
    emit_clock = interconnect.emit_clock
    has_clock_devices = bool(interconnect._clock_devices)

    def advance_ms(ms: int):
        target_cycles = int(clock_hz * (ms / 1000.0))
        done = 0.0
        # Cap wall time at 350ms so widget/watchface update never stalls BroadcastReceiver
        deadline = perf_counter_ns() + 350_000_000
        if (not has_clock_devices) and (cpu_clock_batch is not None):
            while done < target_cycles and perf_counter_ns() < deadline:
                rem = target_cycles - done
                done += cpu_clock_batch(rem if rem < 8192.0 else 8192.0)
        elif has_clock_devices:
            steps = 0
            while done < target_cycles:
                c = cpu_clock()
                done += c
                emit_clock(c)
                steps += 1
                if (steps & 255) == 0 and perf_counter_ns() >= deadline:
                    break
        else:
            steps = 0
            while done < target_cycles:
                done += cpu_clock()
                steps += 1
                if (steps & 255) == 0 and perf_counter_ns() >= deadline:
                    break

    if press_button:
        interconnect.emit_input(press_button, True)
        advance_ms(min(90, max(40, step_ms // 2)))
        interconnect.emit_input(press_button, False)
        advance_ms(max(60, step_ms // 2))
    else:
        advance_ms(max(60, step_ms))

    # Flush EEPROM if present
    for dev in peripherals:
        mem_path = getattr(dev, "_mem_path", None)
        mem = getattr(dev, "_mem", None)
        if mem_path and mem is not None:
            try:
                with open(mem_path, "wb") as f:
                    f.write(mem)
            except Exception:
                pass

    vram = cpu.get_VRAM()
    vram_bytes = bytes(vram) if isinstance(vram, (bytes, bytearray)) else bytes(int(b) & 0xFF for b in vram)
    new_state = _pack_session_state(cfg, cpu, peripherals)
    return (vram_bytes, new_state)


def get_supported_cores():
    return sorted(list(cores_map.keys()))
