package com.brickemupy.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Tracks repetitive fast center-display taps (e.g. 3 rapid taps within 800 ms, or continued rapid
 * taps < 320 ms apart) to trigger the Tamagotchi Angel / Umino / Morino shell-tap sensor while
 * keeping single taps instantaneous for Button B.
 */
class RapidCenterTapTracker(
    private val burstWindowMs: Long = 800L,
    private val continuationGapMs: Long = 340L,
    private val minTapsToTrigger: Int = 3
) {
    private val tapTimes = ArrayDeque<Long>(8)
    private var lastTriggerMs: Long = 0L

    /**
     * Records a center tap at [nowMs]. Returns true when the tap belongs to a rapid-tap shell
     * burst (so the caller should fire `screenFrame` to fend off predators instead of Button B).
     */
    @Synchronized
    fun recordCenterTap(nowMs: Long): Boolean {
        // If user is already in a rapid burst and keeps tapping quickly, keep firing shell taps!
        if (lastTriggerMs > 0L && (nowMs - lastTriggerMs) <= continuationGapMs) {
            lastTriggerMs = nowMs
            tapTimes.addLast(nowMs)
            while (tapTimes.size > 6) tapTimes.removeFirst()
            return true
        }
        while (tapTimes.isNotEmpty() && (nowMs - tapTimes.first()) > burstWindowMs) {
            tapTimes.removeFirst()
        }
        tapTimes.addLast(nowMs)
        if (tapTimes.size >= minTapsToTrigger) {
            lastTriggerMs = nowMs
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        tapTimes.clear()
        lastTriggerMs = 0L
    }
}

/**
 * Wear OS Shell-Tap / Acoustic-Tap Sensor Detector for Tamagotchi Angel, Umino (Ocean), Morino
 * (Forest), and Genjintch (`screenFrame` piezo sensor):
 *  - Pinch / Shell-Knock Mode: monitors 50 Hz `Sensor.TYPE_LINEAR_ACCELERATION` (no extra runtime
 *    permission needed!) to detect double finger+thumb pinch impulses or crisp watch-bezel knocks
 *    (2 sharp micro-impulses 110–580 ms apart, ignoring smooth wrist rotation).
 *  - Mic Audio Mode: optional low-power 8 kHz `AudioRecord` acoustic spike detector for tapping,
 *    clapping, or snapping near the watch mic (requires `RECORD_AUDIO` permission).
 */
class WatchShellTapDetector(
    private val context: Context,
    private val onShellTapDetected: (sourceLabel: String) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var accelRegistered = false

    // Double-pinch / shell-knock jerk detector state
    private var prevAx = 0f
    private var prevAy = 0f
    private var prevAz = 0f
    private var hasPrevAccel = false
    private var firstPulseMs = 0L
    private var lastImpulseMs = 0L
    private var lastPinchTriggerMs = 0L

    // Acoustic mic tap detector state
    private val audioRunning = AtomicBoolean(false)
    private var audioThread: Thread? = null

    fun start(enablePinchImu: Boolean, enableMicAudio: Boolean) {
        stop()
        if (enablePinchImu) {
            startImuDetector()
        }
        if (enableMicAudio) {
            startMicAudioDetector()
        }
    }

    fun stop() {
        if (accelRegistered) {
            runCatching { sensorManager?.unregisterListener(this) }
            accelRegistered = false
        }
        hasPrevAccel = false
        firstPulseMs = 0L
        lastImpulseMs = 0L

        if (audioRunning.compareAndSet(true, false)) {
            runCatching { audioThread?.join(250) }
            audioThread = null
        }
    }

    private fun startImuDetector() {
        val sm = sensorManager ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return
        hasPrevAccel = false
        firstPulseMs = 0L
        lastImpulseMs = 0L
        accelRegistered = runCatching {
            sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }.getOrDefault(false)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        if (!hasPrevAccel) {
            prevAx = ax; prevAy = ay; prevAz = az
            hasPrevAccel = true
            return
        }
        // High-pass jerk magnitude isolates crisp finger-thumb pinch / shell-knock impulses from slow motion
        val jx = ax - prevAx
        val jy = ay - prevAy
        val jz = az - prevAz
        prevAx = ax; prevAy = ay; prevAz = az

        val jerk = sqrt(jx * jx + jy * jy + jz * jz)
        val now = SystemClock.uptimeMillis()

        // Typical double finger-thumb pinch or crisp bezel tap creates 1.4 .. 16.0 m/s^2 jerk spikes
        if (jerk in 1.45f..18.0f) {
            // Debounce ringing of a single tap (95 ms)
            if (now - lastImpulseMs < 95L) return
            lastImpulseMs = now

            if (now - lastPinchTriggerMs < 650L) return

            if (firstPulseMs > 0L && (now - firstPulseMs) in 110L..580L) {
                // Crisp double finger-thumb pinch or double bezel knock detected!
                firstPulseMs = 0L
                lastPinchTriggerMs = now
                onShellTapDetected("PINCH TAP!")
            } else {
                firstPulseMs = now
            }
        } else if (firstPulseMs > 0L && (now - firstPulseMs) > 620L) {
            firstPulseMs = 0L
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun startMicAudioDetector() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!audioRunning.compareAndSet(false, true)) return

        audioThread = Thread({
            val sampleRate = 8000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(1600)
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            }.getOrNull() ?: run {
                audioRunning.set(false)
                return@Thread
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                audioRunning.set(false)
                return@Thread
            }

            val buf = ShortArray(400) // 50 ms frame at 8 kHz
            var noiseFloor = 900.0
            var lastTriggerMs = 0L

            try {
                recorder.startRecording()
                while (audioRunning.get()) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read <= 0) continue
                    var peak = 0
                    var sumAbs = 0L
                    for (i in 0 until read) {
                        val v = abs(buf[i].toInt())
                        if (v > peak) peak = v
                        sumAbs += v
                    }
                    val avg = sumAbs.toDouble() / read.toDouble()
                    val threshold = (noiseFloor * 4.2).coerceAtLeast(4600.0)
                    val now = SystemClock.uptimeMillis()
                    if (peak > threshold && (now - lastTriggerMs) > 550L) {
                        lastTriggerMs = now
                        onShellTapDetected("AUDIO TAP!")
                    } else {
                        // Slowly track ambient noise floor
                        noiseFloor = noiseFloor * 0.92 + avg * 0.08
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                audioRunning.set(false)
            }
        }, "BrickEmuPy-WearAudioTap").apply {
            isDaemon = true
            start()
        }
    }
}
