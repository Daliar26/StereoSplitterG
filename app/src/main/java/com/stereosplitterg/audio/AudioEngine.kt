package com.stereosplitterg.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import com.stereosplitterg.sync.ContinuousFractionalResampler
import com.stereosplitterg.sync.TempoLockController
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class SplitMode(val title: String, val experimental: Boolean, val reason: String) {
    MODE_A_DUAL_LOCAL(
        title = "Режим A (Local Dual)",
        experimental = true,
        reason = "На стоковом Android AudioTrack часто игнорирует раздельный setPreferredDevice для двух потоков."
    ),
    MODE_B_DISTRIBUTED(
        title = "Режим B (Wi-Fi Peer)",
        experimental = false,
        reason = "Передача правого канала по UDP на второе устройство с синхронизацией часов."
    ),
    MODE_C_MIRROR_FALLBACK(
        title = "Режим C (Mirror Fallback)",
        experimental = false,
        reason = "Резервный маршрут при недоступности раздельного вывода или второго узла."
    )
}

enum class ChannelRole { L, R, OFF, MIX }

data class OutputDeviceItem(
    val id: Int,
    val name: String,
    val type: Int,
    val role: ChannelRole = ChannelRole.OFF,
    val volume: Float = 1.0f,
    val delayMs: Int = 0,
    val routedChannel: String? = null
)

data class RoutingProbeResult(
    val leftRoutedDeviceId: Int?,
    val rightRoutedDeviceId: Int?,
    val distinctDevices: Boolean,
    val summary: String
)

object AudioDsp {
    const val SAMPLE_RATE = 48_000
    const val FRAME_MS = 20
    const val STEREO_SAMPLES_PER_FRAME = (SAMPLE_RATE * FRAME_MS) / 1000

    fun deinterleaveStereo(interleaved: ShortArray, count: Int, outLeft: ShortArray, outRight: ShortArray) {
        val pairs = minOf(count, min(outLeft.size, outRight.size), interleaved.size / 2)
        for (i in 0 until pairs) {
            outLeft[i] = interleaved[i * 2]
            outRight[i] = interleaved[i * 2 + 1]
        }
    }

    fun applyGainAndDelay(
        samples: ShortArray,
        gain: Float,
        delayMs: Int,
        delayHistory: LockFreeShortRingBuffer,
        output: ShortArray
    ) {
        val clampedGain = gain.coerceIn(0f, 1.5f)
        val clampedDelaySamples = ((delayMs.coerceIn(0, 300) * SAMPLE_RATE) / 1000)
        for (i in samples.indices) {
            delayHistory.push(samples[i])
            val delayed = if (clampedDelaySamples == 0) {
                samples[i].toInt()
            } else {
                delayHistory.peekFromBack(clampedDelaySamples)?.toInt() ?: 0
            }
            val scaled = (delayed * clampedGain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output[i] = scaled.toShort()
        }
    }

    fun toneFrame(freqHz: Double, durationMs: Int, amplitude: Double = 0.25): ShortArray {
        val totalSamples = max(1, (SAMPLE_RATE * durationMs) / 1000)
        return ShortArray(totalSamples) { i ->
            val phase = 2.0 * PI * freqHz * i / SAMPLE_RATE
            (sin(phase) * amplitude * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }
}

class LockFreeShortRingBuffer(capacity: Int) {
    private val mask: Int
    private val buffer: ShortArray
    private val writeIdx = AtomicInteger(0)
    private val readIdx = AtomicInteger(0)

    init {
        require(capacity >= 2)
        var pow2 = 1
        while (pow2 < capacity) pow2 = pow2 shl 1
        buffer = ShortArray(pow2)
        mask = pow2 - 1
    }

    fun capacity(): Int = buffer.size - 1

    fun availableRead(): Int = (writeIdx.get() - readIdx.get()) and mask

    fun availableWrite(): Int = capacity() - availableRead()

    fun push(value: Short): Boolean {
        val w = writeIdx.get()
        val nextW = (w + 1) and mask
        if (nextW == readIdx.get()) return false
        buffer[w] = value
        writeIdx.set(nextW)
        return true
    }

    fun pushAll(data: ShortArray): Int {
        var pushed = 0
        for (s in data) {
            if (!push(s)) break
            pushed++
        }
        return pushed
    }

    fun pop(): Short? {
        val r = readIdx.get()
        if (r == writeIdx.get()) return null
        val v = buffer[r]
        readIdx.set((r + 1) and mask)
        return v
    }

    fun popInto(dest: ShortArray, maxCount: Int = dest.size): Int {
        val count = minOf(maxCount, dest.size, availableRead())
        for (i in 0 until count) {
            dest[i] = pop() ?: return i
        }
        return count
    }

    fun peekFromBack(samplesAgo: Int): Short? {
        if (samplesAgo <= 0) return null
        val avail = availableRead()
        if (samplesAgo > avail) return null
        val idx = (writeIdx.get() - samplesAgo) and mask
        return buffer[idx]
    }
}

class CaptureAndPlaybackController(private val audioManager: AudioManager) {
    private var audioRecord: AudioRecord? = null
    private var trackL: AudioTrack? = null
    private var trackR: AudioTrack? = null
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun supportedOutputDevices(): List<AudioDeviceInfo> {
        val allowedTypes = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in allowedTypes }
    }

    fun createPlaybackCaptureRecord(mediaProjection: MediaProjection): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            AudioDsp.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val frameBytes = AudioDsp.STEREO_SAMPLES_PER_FRAME * 2
        val bufferSize = max(minBuf, frameBytes * 4)

        val builder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

        val record = AudioRecord.Builder()
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioDsp.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(builder.build())
            .build()

        audioRecord = record
        return record
    }

    fun buildMonoTrack(device: AudioDeviceInfo?): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            AudioDsp.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val frameBytes = (AudioDsp.SAMPLE_RATE * AudioDsp.FRAME_MS / 1000) * 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioDsp.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, frameBytes * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && device != null) {
            track.preferredDevice = device
        }
        return track
    }

    fun probeDualRouting(deviceL: AudioDeviceInfo, deviceR: AudioDeviceInfo): RoutingProbeResult {
        stopTracks()
        val l = buildMonoTrack(deviceL)
        val r = buildMonoTrack(deviceR)
        trackL = l
        trackR = r
        l.play()
        r.play()

        val silence = ShortArray(AudioDsp.SAMPLE_RATE * AudioDsp.FRAME_MS / 1000)
        l.write(silence, 0, silence.size)
        r.write(silence, 0, silence.size)

        val routedL = l.routedDevice?.id
        val routedR = r.routedDevice?.id
        val distinct = routedL != null && routedR != null && routedL != routedR

        return RoutingProbeResult(
            leftRoutedDeviceId = routedL,
            rightRoutedDeviceId = routedR,
            distinctDevices = distinct,
            summary = if (distinct) {
                "Раздельный маршрут подтверждён: L=${l.routedDevice?.productName} ($routedL), R=${r.routedDevice?.productName} ($routedR)"
            } else {
                "Оба потока направлены на одно устройство (routedL=$routedL, routedR=$routedR). Режим A недоступен."
            }
        )
    }

    fun startAudioLoop(
        deviceL: AudioDeviceInfo?,
        deviceR: AudioDeviceInfo?,
        modeProvider: () -> SplitMode,
        itemsProvider: () -> List<OutputDeviceItem>,
        tempoLock: TempoLockController,
        onTelemetry: (driftMs: Double, ratio: Double) -> Unit
    ) {
        val record = audioRecord ?: return
        stopAudioLoop()
        running.set(true)

        val lTrack = buildMonoTrack(deviceL)
        val rTrack = if (modeProvider() == SplitMode.MODE_A_DUAL_LOCAL && deviceR != null && deviceR.id != deviceL?.id) {
            buildMonoTrack(deviceR)
        } else {
            null
        }
        trackL = lTrack
        trackR = rTrack

        record.startRecording()
        lTrack.play()
        rTrack?.play()

        val resamplerL = ContinuousFractionalResampler()
        val resamplerR = ContinuousFractionalResampler()
        val delayHistL = LockFreeShortRingBuffer(AudioDsp.SAMPLE_RATE)
        val delayHistR = LockFreeShortRingBuffer(AudioDsp.SAMPLE_RATE)
        val stereoBuf = ShortArray(AudioDsp.STEREO_SAMPLES_PER_FRAME)
        val monoL = ShortArray(AudioDsp.SAMPLE_RATE * AudioDsp.FRAME_MS / 1000)
        val monoR = ShortArray(AudioDsp.SAMPLE_RATE * AudioDsp.FRAME_MS / 1000)

        val startNs = SystemClock.elapsedRealtimeNanos()
        var totalSamplesL = 0L

        workerThread = Thread({
            while (running.get()) {
                val readCount = record.read(stereoBuf, 0, stereoBuf.size)
                if (readCount <= 0) continue
                val pairs = readCount / 2
                AudioDsp.deinterleaveStereo(stereoBuf, pairs, monoL, monoR)

                val items = itemsProvider()
                val cfgL = items.firstOrNull { it.role == ChannelRole.L || it.role == ChannelRole.MIX }
                val cfgR = items.firstOrNull { it.role == ChannelRole.R || it.role == ChannelRole.MIX }

                val nowNs = SystemClock.elapsedRealtimeNanos()
                val elapsedSec = (nowNs - startNs) / 1_000_000_000.0
                val ratio = tempoLock.update(nowNs, elapsedSec, totalSamplesL, cfgL?.delayMs ?: 0)

                val scaledL = ShortArray(pairs)
                val scaledR = ShortArray(pairs)
                AudioDsp.applyGainAndDelay(monoL.copyOf(pairs), cfgL?.volume ?: 1.0f, cfgL?.delayMs ?: 0, delayHistL, scaledL)
                AudioDsp.applyGainAndDelay(monoR.copyOf(pairs), cfgR?.volume ?: 1.0f, cfgR?.delayMs ?: 0, delayHistR, scaledR)

                val outL = resamplerL.process(scaledL, ratio)
                val outR = resamplerR.process(scaledR, ratio)

                if (modeProvider() == SplitMode.MODE_C_MIRROR_FALLBACK) {
                    val mixed = ShortArray(outL.size) { idx ->
                        val a = outL[idx].toInt()
                        val b = if (idx < outR.size) outR[idx].toInt() else 0
                        ((a + b) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                    lTrack.write(mixed, 0, mixed.size)
                } else {
                    lTrack.write(outL, 0, outL.size)
                    rTrack?.write(outR, 0, outR.size)
                }

                totalSamplesL += outL.size
                onTelemetry(tempoLock.driftErrorMs, ratio)
            }
        }, "StereoSplitter-Audio").apply {
            isDaemon = true
            start()
        }
    }

    fun playTestSequenceLRL() {
        val tone = AudioDsp.toneFrame(freqHz = 440.0, durationMs = 120, amplitude = 0.25)
        Thread({
            try {
                trackL?.write(tone, 0, tone.size)
                Thread.sleep(180)
                (trackR ?: trackL)?.write(tone, 0, tone.size)
                Thread.sleep(180)
                trackL?.write(tone, 0, tone.size)
            } catch (_: InterruptedException) {
            }
        }, "StereoSplitter-TestTone").start()
    }

    fun stopAudioLoop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        stopTracks()
    }

    fun stopTracks() {
        listOfNotNull(trackL, trackR).forEach {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
            }
            it.release()
        }
        trackL = null
        trackR = null
    }

    fun releaseAll() {
        stopAudioLoop()
        audioRecord?.let {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
            }
            it.release()
        }
        audioRecord = null
    }
}
