package com.brickemupy.android.emulation

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/**
 * Low-latency native Kotlin port of BrickEmuPy's audio_engine.py using Android AudioTrack.
 * Synthesizes multi-channel piezo sine tones, DC toggle / PWM DAC streams (SPLB32, SPL81408,
 * PinTogglingSound, SPL0X), and LFSR-style noise at 44.1 kHz.
 */
class AudioEngine {
    companion object {
        const val SAMPLE_RATE = 44100
        const val EVENT_RECORD_BYTES = 40
        private const val CHUNK_SAMPLES = 512
        // 6144-sample (~139 ms) lead buffer absorbs high-clock SPLB32 (4 MHz) frame jitter
        // cleanly without ever underrunning or cutting off beeps.
        internal const val QUEUE_LEAD_SAMPLES = 6144L
        internal const val BASE_SOUND_LEVEL = 32767.0 * 0.25
        private const val MAX_QUEUE_EVENTS = 24576
    }

    internal data class ToneSpec(
        val freq: Double,
        val noise: Boolean,
        val amplitude: Double
    )

    internal data class ToneEvent(
        val startSample: Long,
        val tone: ToneSpec?
    )

    internal class Channel(private val sampleRate: Int = SAMPLE_RATE) {
        private val lock = Any()
        private val queue = ArrayDeque<ToneEvent>()
        private var currentSample: Long = 0L
        private var phase: Double = 0.0
        private var prevNoiseSample: Double = 1.0
        private var noiseSign: Double = 1.0

        fun start(freq: Double, noise: Boolean, amplitude: Double, goalTimeSec: Double, durationSec: Double) {
            synchronized(lock) {
                val rawSample = (sampleRate * goalTimeSec).roundToLong()
                val goalSample = QUEUE_LEAD_SAMPLES + rawSample

                if (queue.isEmpty()) {
                    currentSample = rawSample
                } else {
                    val drift = goalSample - currentSample
                    if (drift < -sampleRate || drift > sampleRate * 2L) {
                        // Only hard-reset on extreme (>1s) OS suspend/pause skew
                        queue.clear()
                        currentSample = rawSample
                    } else if (drift < 512L) {
                        // Mild CPU jitter on 4 MHz SPLB32: gently pull playback cursor back to keep
                        // all buffered beep transitions intact instead of wiping/cutting off the beep!
                        currentSample = (goalSample - (QUEUE_LEAD_SAMPLES / 2L)).coerceAtMost(currentSample)
                    }
                }

                // Coalesce identical-sample overwrites so duplicate transitions don't bloat the queue
                val last = queue.peekLast()
                if (last != null && last.startSample == goalSample && last.tone != null) {
                    queue.removeLast()
                }
                queue.addLast(ToneEvent(goalSample, ToneSpec(freq, noise, amplitude)))

                if (durationSec > 0.0) {
                    val stopSample = QUEUE_LEAD_SAMPLES + (sampleRate * (goalTimeSec + durationSec)).roundToLong()
                    queue.addLast(ToneEvent(stopSample, null))
                }

                while (queue.size > MAX_QUEUE_EVENTS) {
                    queue.removeFirst()
                }
            }
        }

        fun stop(goalTimeSec: Double) {
            synchronized(lock) {
                if (queue.isNotEmpty() && queue.peekLast()?.tone != null) {
                    val goalSample = QUEUE_LEAD_SAMPLES + (sampleRate * goalTimeSec).roundToLong()
                    queue.addLast(ToneEvent(goalSample, null))
                }
            }
        }

        fun reset() {
            synchronized(lock) {
                queue.clear()
                currentSample = 0L
                phase = 0.0
            }
        }

        fun mixInto(buffer: DoubleArray, size: Int) {
            synchronized(lock) {
                var offset = 0
                var remaining = size
                var cur = currentSample

                while (remaining > 0) {
                    val first = queue.peekFirst() ?: break
                    if (cur < first.startSample) {
                        phase = 0.0
                        val chunk = min(remaining.toLong(), first.startSample - cur).toInt()
                        cur += chunk
                        offset += chunk
                        remaining -= chunk
                    } else if (queue.size == 1) {
                        val tone = first.tone
                        if (tone != null) {
                            renderWave(buffer, offset, remaining, tone)
                        } else {
                            queue.removeFirst()
                        }
                        cur += remaining
                        offset += remaining
                        remaining = 0
                    } else {
                        val iter = queue.iterator()
                        iter.next()
                        val second = iter.next()
                        if (cur < second.startSample) {
                            val chunk = min(remaining.toLong(), second.startSample - cur).toInt()
                            val tone = first.tone
                            if (tone != null) {
                                renderWave(buffer, offset, chunk, tone)
                            }
                            cur += chunk
                            offset += chunk
                            remaining -= chunk
                        } else {
                            queue.removeFirst()
                            while (queue.isNotEmpty() && queue.peekFirst()?.tone == null) {
                                queue.removeFirst()
                            }
                        }
                    }
                }
                currentSample = cur
            }
        }

        private fun renderWave(buffer: DoubleArray, offset: Int, count: Int, tone: ToneSpec) {
            val amp = tone.amplitude * BASE_SOUND_LEVEL
            if (tone.freq == 0.0) {
                for (i in 0 until count) {
                    buffer[offset + i] += amp
                }
                return
            }

            var p = phase
            val mul = (2.0 * PI * tone.freq) / sampleRate
            if (!tone.noise) {
                for (i in 0 until count) {
                    buffer[offset + i] += sin(p) * amp
                    p += mul
                }
            } else {
                var prev = prevNoiseSample
                var sign = noiseSign
                for (i in 0 until count) {
                    val sample = sin(p) * amp
                    p += mul
                    if (sample * prev < 0.0) {
                        sign = if (Random.nextBoolean()) 1.0 else -1.0
                        prev = sample
                    }
                    buffer[offset + i] += sample * sign
                }
                prevNoiseSample = prev
                noiseSign = sign
            }
            phase = p % (2.0 * PI)
        }
    }

    private val channels = ConcurrentHashMap<Int, Channel>()
    private val running = AtomicBoolean(false)
    @Volatile
    private var muted: Boolean = false
    @Volatile
    private var volume: Float = 0.85f
    private var audioThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        audioTrack = track
        track.play()

        audioThread = Thread({
            val mixBuf = DoubleArray(CHUNK_SAMPLES)
            val pcmBuf = ShortArray(CHUNK_SAMPLES)
            while (running.get()) {
                mixBuf.fill(0.0)
                if (channels.isNotEmpty()) {
                    // Always advance channels even when muted so queues never go stale
                    for (ch in channels.values) {
                        ch.mixInto(mixBuf, CHUNK_SAMPLES)
                    }
                }
                if (!muted && volume > 0.001f) {
                    val vol = volume.toDouble()
                    for (i in 0 until CHUNK_SAMPLES) {
                        // Match desktop audio_engine.py hard-clip at BASE_SOUND_LEVEL so both
                        // SQUARENESS_FACTOR=5 sine waves and amplitude=1.0 SPLB32 toggles match loudness
                        val clipped = mixBuf[i].coerceIn(-BASE_SOUND_LEVEL, BASE_SOUND_LEVEL)
                        val scaled = (clipped * vol).coerceIn(-32767.0, 32767.0)
                        pcmBuf[i] = scaled.toInt().toShort()
                    }
                } else {
                    pcmBuf.fill(0)
                }
                val written = runCatching {
                    track.write(pcmBuf, 0, CHUNK_SAMPLES, AudioTrack.WRITE_BLOCKING)
                }.getOrDefault(-1)
                if (written < 0) break
            }
        }, "BrickEmuPy-Audio").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.stop() }
        runCatching { audioThread?.join(500) }
        runCatching { audioTrack?.release() }
        audioTrack = null
        audioThread = null
        channels.clear()
    }

    /**
     * Decodes a packed little-endian binary batch emitted by android_emulator.py in one JNI hop.
     */
    fun submitBatch(packedEvents: ByteArray) {
        if (packedEvents.size < EVENT_RECORD_BYTES) return
        val buf = ByteBuffer.wrap(packedEvents).order(ByteOrder.LITTLE_ENDIAN)
        val count = packedEvents.size / EVENT_RECORD_BYTES
        for (i in 0 until count) {
            val channel = buf.int
            val flags = buf.int
            val freq = buf.double
            val amplitude = buf.double
            val goalTimeSec = buf.double
            val durationSec = buf.double
            val isStop = (flags and 1) != 0
            val isNoise = (flags and 2) != 0
            if (isStop) {
                stopChannel(channel, goalTimeSec)
            } else {
                play(channel, freq, isNoise, amplitude, goalTimeSec, durationSec)
            }
        }
    }

    fun play(
        channel: Int,
        freq: Double,
        noise: Boolean,
        amplitude: Double,
        goalTimeSec: Double,
        durationSec: Double
    ) {
        val ch = channels.getOrPut(channel) { Channel(SAMPLE_RATE) }
        ch.start(freq, noise, amplitude, goalTimeSec, durationSec)
    }

    fun stopChannel(channel: Int, goalTimeSec: Double) {
        channels[channel]?.stop(goalTimeSec)
    }

    fun reset() {
        channels.values.forEach { it.reset() }
        channels.clear()
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
    }

    fun setVolume(vol: Float) {
        volume = vol.coerceIn(0f, 1f)
    }

    object WireCodec {
        private const val TAG_RAW: Byte = 0
        private const val TAG_DEFLATE: Byte = 1
        private const val COMPRESS_THRESHOLD_BYTES = 240

        fun encode(packedEvents: ByteArray): ByteArray {
            if (packedEvents.size <= COMPRESS_THRESHOLD_BYTES) {
                val out = ByteArray(packedEvents.size + 1)
                out[0] = TAG_RAW
                System.arraycopy(packedEvents, 0, out, 1, packedEvents.size)
                return out
            }
            val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
            try {
                deflater.setInput(packedEvents)
                deflater.finish()
                val baos = java.io.ByteArrayOutputStream(packedEvents.size / 3 + 16)
                baos.write(TAG_DEFLATE.toInt())
                val buf = ByteArray(1024)
                while (!deflater.finished()) {
                    val n = deflater.deflate(buf)
                    if (n > 0) baos.write(buf, 0, n) else break
                }
                val compressed = baos.toByteArray()
                if (compressed.size < packedEvents.size + 1) {
                    return compressed
                }
            } finally {
                deflater.end()
            }
            val raw = ByteArray(packedEvents.size + 1)
            raw[0] = TAG_RAW
            System.arraycopy(packedEvents, 0, raw, 1, packedEvents.size)
            return raw
        }

        fun decode(wirePayload: ByteArray): ByteArray {
            if (wirePayload.size <= 1) return ByteArray(0)
            return when (wirePayload[0]) {
                TAG_RAW -> wirePayload.copyOfRange(1, wirePayload.size)
                TAG_DEFLATE -> {
                    val inflater = java.util.zip.Inflater()
                    try {
                        inflater.setInput(wirePayload, 1, wirePayload.size - 1)
                        val baos = java.io.ByteArrayOutputStream(wirePayload.size * 4)
                        val buf = ByteArray(2048)
                        while (!inflater.finished()) {
                            val n = inflater.inflate(buf)
                            if (n > 0) baos.write(buf, 0, n) else if (inflater.needsInput() || inflater.needsDictionary()) break
                        }
                        baos.toByteArray()
                    } catch (_: Throwable) {
                        ByteArray(0)
                    } finally {
                        inflater.end()
                    }
                }
                else -> ByteArray(0)
            }
        }
    }
}
