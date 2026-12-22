import json
import queue
import threading
import traceback
from time import perf_counter_ns, sleep

from cores import cores_map
from peripherals import peripherals_map
from interconnect import Interconnect

FPS = 60
DISPLAY_UPDATE_NS = 1_000_000_000 / FPS
CYCLE_SKIP_TIMEOUT_NS = 100_000_000

CMD_QUIT = 0
CMD_PAUSE = 1
CMD_RESUME = 2
CMD_RESET = 3
CMD_SPEED = 4
CMD_BTN_PRESS = 5
CMD_BTN_RELEASE = 6


class AndroidEmulatorSession:
    """Thread-based Android wrapper around BrickEmuPy's unmodified CPU cores & peripherals."""

    def __init__(self, config_json: str, callbacks):
        self._config = json.loads(config_json)
        self._callbacks = callbacks
        self._cmd_queue = queue.Queue()
        self._running = False
        self._paused = False
        self._thread = None

        self._cpu = None
        self._interconnect = None
        self._peripherals = []

        self._base_cycle_time_ns = 1e9 / float(self._config["clock"])
        self._cycle_time_ns = self._base_cycle_time_ns
        self._start_ns = perf_counter_ns()
        self._last_tick = self._start_ns
        self._next_display = self._start_ns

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
        if not self._running:
            return
        self._running = False
        self._cmd_queue.put((CMD_QUIT,))
        t = self._thread
        if t is not None and t.is_alive():
            t.join(timeout=1.5)
        self._thread = None
        self._flush_eeprom()

    def pause(self):
        self._cmd_queue.put((CMD_PAUSE,))

    def resume(self):
        self._cmd_queue.put((CMD_RESUME,))

    def reset(self):
        self._cmd_queue.put((CMD_RESET,))

    def set_speed(self, speed_multiplier: float):
        # speed_multiplier > 1.0 means faster (shorter cycle time)
        clamped = max(0.25, min(8.0, float(speed_multiplier)))
        self._cmd_queue.put((CMD_SPEED, 1.0 / clamped))

    def press_button(self, name: str):
        self._cmd_queue.put((CMD_BTN_PRESS, str(name)))

    def release_button(self, name: str):
        self._cmd_queue.put((CMD_BTN_RELEASE, str(name)))

    # --- Interconnect callbacks ---
    def audio_handler(self, channel, data):
        rel_time_sec = (self._last_tick - self._start_ns) / 1e9
        if data:
            freq = float(data[0])
            noise = bool(data[1])
            amplitude = float(data[2])
            duration = float(data[3]) if len(data) > 3 else 0.0
            self._callbacks.onAudioPlay(int(channel), freq, noise, amplitude, rel_time_sec, duration)
        else:
            self._callbacks.onAudioStop(int(channel), rel_time_sec)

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

    def _emit_vram(self):
        vram = self._cpu.get_VRAM()
        if isinstance(vram, (bytes, bytearray)):
            payload = bytes(vram)
        else:
            payload = bytes(int(b) & 0xFF for b in vram)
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
                self._callbacks.onAudioReset()
                self._flush_eeprom()
                self._emit_vram()
            elif op == CMD_RESUME:
                self._paused = False
                self._callbacks.onAudioReset()
                self._reset_timing()
            elif op == CMD_RESET:
                self._callbacks.onAudioReset()
                self._cpu.reset()
                self._reset_timing()
                self._emit_vram()
            elif op == CMD_SPEED:
                self._callbacks.onAudioReset()
                self._cycle_time_ns = self._base_cycle_time_ns * cmd[1]
                self._reset_timing()
            elif op == CMD_BTN_PRESS:
                self._interconnect.emit_input(cmd[1], True)
            elif op == CMD_BTN_RELEASE:
                self._interconnect.emit_input(cmd[1], False)

    def _run_loop(self):
        try:
            self._init_core()
        except Exception as exc:
            self._callbacks.onError(f"{exc}\n{traceback.format_exc(limit=3)}")
            self._running = False
            return

        self._cycle_time_ns = self._base_cycle_time_ns
        self._start_ns = perf_counter_ns()
        self._reset_timing()
        self._callbacks.onReady()

        cpu_clock = self._cpu.clock
        emit_clock = self._interconnect.emit_clock
        perf_ns = perf_counter_ns

        try:
            while self._running:
                if not self._process_commands():
                    break

                if self._paused:
                    sleep(0.012)
                    continue

                ns = perf_ns()
                next_display = self._next_display
                cycle_time = self._cycle_time_ns
                last_tick = self._last_tick

                # Run tight inner emulation batch until next 60 FPS display frame
                while ns > last_tick and ns < next_display:
                    cycles = cpu_clock()
                    last_tick += cycles * cycle_time
                    emit_clock(cycles)
                    ns = perf_ns()

                self._last_tick = last_tick

                if ns >= next_display:
                    self._next_display = next_display + DISPLAY_UPDATE_NS
                    if ns - self._next_display > CYCLE_SKIP_TIMEOUT_NS:
                        self._next_display = ns + DISPLAY_UPDATE_NS
                    self._emit_vram()
                elif last_tick > ns:
                    sleep_sec = (last_tick - ns) / 1e9
                    if sleep_sec > 0.0005:
                        sleep(min(sleep_sec, 0.015))

                if (ns - self._last_tick) > CYCLE_SKIP_TIMEOUT_NS:
                    self._last_tick = ns
                    self._callbacks.onAudioReset()
        except Exception as exc:
            self._callbacks.onError(f"Emulation error: {exc}")
        finally:
            self._running = False
            self._flush_eeprom()


def create_session(config_json: str, callbacks) -> AndroidEmulatorSession:
    return AndroidEmulatorSession(config_json, callbacks)


def get_supported_cores():
    return sorted(list(cores_map.keys()))
