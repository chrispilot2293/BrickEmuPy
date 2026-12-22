package com.brickemupy.android.emulation

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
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
 * Synthesizes multi-channel piezo sine tones, DC pulses, and LFSR-style noise at 44.1 kHz.
 */
class AudioEngine {
    companion object {
        const val SAMPLE_RATE = 44100
        private const val CHUNK_SAMPLES = 512
        private const val QUEUE_LEAD_SAMPLES = 2048L
        private const val BASE_SOUND_LEVEL = 32767.0 * 0.14
    }

    private data class ToneSpec(
        val freq: Double,
        val noise: Boolean,
        val amplitude: Double
    )

    private data class ToneEvent(
        val startSample: Long,
        val tone: ToneSpec?
    )

    private class Channel(private val sampleRate: Int) {
        private val lock = Any()
        private val queue = ArrayDeque<ToneEvent>()
        private var currentSample: Long = 0L
        private var phase: Double = 0.0
        private var prevNoiseSample: Double = 1.0
        private var noiseSign: Double = 1.0

        fun start(freq: Double, noise: Boolean, amplitude: Double, goalTimeSec: Double, durationSec: Double) {
            synchronized(lock) {
                if (queue.isEmpty()) {
                    currentSample = (sampleRate * goalTimeSec).roundToLong()
                }
                val goalSample = QUEUE_LEAD_SAMPLES + (sampleRate * goalTimeSec).roundToLong()
                queue.addLast(ToneEvent(goalSample, ToneSpec(freq, noise, amplitude)))
                if (durationSec > 0.0) {
                    val stopSample = QUEUE_LEAD_SAMPLES + (sampleRate * (goalTimeSec + durationSec)).roundToLong()
                    queue.addLast(ToneEvent(stopSample, null))
                }
                // Guard against unbounded queue growth when paused/backgrounded
                while (queue.size > 512) {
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
                if (!muted && volume > 0.001f && channels.isNotEmpty()) {
                    for (ch in channels.values) {
                        ch.mixInto(mixBuf, CHUNK_SAMPLES)
                    }
                    val vol = volume.toDouble()
                    for (i in 0 until CHUNK_SAMPLES) {
                        val s = (mixBuf[i] * vol).coerceIn(-32767.0, 32767.0)
                        pcmBuf[i] = s.toInt().toShort()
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
}
