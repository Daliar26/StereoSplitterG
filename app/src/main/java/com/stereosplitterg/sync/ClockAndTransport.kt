package com.stereosplitterg.sync

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class ClockSample(
    val t1LocalMs: Long,
    val t2RemoteMs: Long,
    val t3RemoteMs: Long,
    val t4LocalMs: Long
) {
    val offsetMs: Double
        get() = (((t2RemoteMs - t1LocalMs) + (t3RemoteMs - t4LocalMs)).toDouble()) / 2.0

    val rttMs: Long
        get() = max(0L, (t4LocalMs - t1LocalMs) - (t3RemoteMs - t2RemoteMs))
}

class ClockEstimator(private val maxSamples: Int = 20) {
    private val samples = ArrayDeque<ClockSample>()

    var currentOffsetMs: Double = 0.0
        private set

    var driftPerSec: Double = 0.0
        private set

    fun addSample(sample: ClockSample) {
        if (samples.size >= maxSamples) {
            samples.removeFirst()
        }
        samples.addLast(sample)
        recompute()
    }

    private fun recompute() {
        if (samples.isEmpty()) return
        val sortedOffsets = samples.map { it.offsetMs }.sorted()
        val mid = sortedOffsets.size / 2
        currentOffsetMs = if (sortedOffsets.size % 2 == 0) {
            (sortedOffsets[mid - 1] + sortedOffsets[mid]) / 2.0
        } else {
            sortedOffsets[mid]
        }

        if (samples.size >= 2) {
            val baseT = samples.first().t1LocalMs.toDouble()
            val xs = samples.map { (it.t1LocalMs.toDouble() - baseT) / 1000.0 }
            val ys = samples.map { it.offsetMs }
            val meanX = xs.average()
            val meanY = ys.average()
            var num = 0.0
            var den = 0.0
            for (i in xs.indices) {
                val dx = xs[i] - meanX
                num += dx * (ys[i] - meanY)
                den += dx * dx
            }
            driftPerSec = if (den > 1e-6) (num / den).coerceIn(-0.002, 0.002) else 0.0
        }
    }

    fun targetPlayLocalMs(remoteCaptureMs: Long, deltaMs: Long = 250L): Long {
        return (remoteCaptureMs - currentOffsetMs + deltaMs).toLong()
    }
}

class TempoLockController(
    private val sampleRate: Int = 48_000,
    private val maxTempoTrim: Double = 0.002,
    private val maxStepDeltaPerSec: Double = 0.0005
) {
    private val kp: Double = 0.000015
    private val ki: Double = 0.000002
    private var integralErrorSamples: Double = 0.0
    private var currentTrimRatio: Double = 0.0
    private var lastUpdateNanos: Long? = null
    private var lastDriftErrorMs: Double = 0.0

    val tempoRatio: Double
        get() = 1.0 + currentTrimRatio

    val driftErrorMs: Double
        get() = lastDriftErrorMs

    fun reset() {
        integralErrorSamples = 0.0
        currentTrimRatio = 0.0
        lastUpdateNanos = null
        lastDriftErrorMs = 0.0
    }

    fun update(
        nowNanos: Long,
        elapsedCaptureSec: Double,
        actualPlayedOrQueuedSamples: Long,
        userDelayMs: Int
    ): Double {
        if (elapsedCaptureSec <= 0.05) {
            lastUpdateNanos = nowNanos
            return tempoRatio
        }
        val dtSec = lastUpdateNanos?.let { max(0.005, (nowNanos - it) / 1_000_000_000.0) } ?: 0.05
        lastUpdateNanos = nowNanos

        val userDelaySamples = ((userDelayMs.coerceIn(0, 300).toDouble() / 1000.0) * sampleRate).toLong()
        val expectedSamples = (elapsedCaptureSec * sampleRate).toLong() - userDelaySamples
        val errorSamples = (expectedSamples - actualPlayedOrQueuedSamples).toDouble()
        lastDriftErrorMs = (errorSamples / sampleRate.toDouble()) * 1000.0

        val effectiveError = if (abs(lastDriftErrorMs) < 0.5) 0.0 else errorSamples
        integralErrorSamples = (integralErrorSamples + effectiveError * dtSec)
            .coerceIn(-sampleRate * 0.1, sampleRate * 0.1)

        val desiredTrim = (kp * effectiveError + ki * integralErrorSamples)
            .coerceIn(-maxTempoTrim, maxTempoTrim)

        val maxDelta = maxStepDeltaPerSec * dtSec
        val delta = (desiredTrim - currentTrimRatio).coerceIn(-maxDelta, maxDelta)
        currentTrimRatio = (currentTrimRatio + delta).coerceIn(-maxTempoTrim, maxTempoTrim)
        return tempoRatio
    }
}

class ContinuousFractionalResampler(private val maxTempoTrim: Double = 0.002) {
    private var phase: Double = 0.0
    private var prevLastSample: Short = 0

    fun reset() {
        phase = 0.0
        prevLastSample = 0
    }

    fun process(input: ShortArray, tempoRatio: Double): ShortArray {
        if (input.isEmpty()) return ShortArray(0)
        val clampedRatio = tempoRatio.coerceIn(1.0 - maxTempoTrim, 1.0 + maxTempoTrim)
        val outCount = max(1, ((input.size - phase) / clampedRatio).toInt())
        val output = ShortArray(outCount)

        for (i in 0 until outCount) {
            val idx = phase.toInt()
            val frac = phase - idx
            val s0 = if (idx < 0) prevLastSample.toDouble() else input[min(idx, input.lastIndex)].toDouble()
            val s1 = input[min(idx + 1, input.lastIndex)].toDouble()
            val sample = s0 + (s1 - s0) * frac
            output[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            phase += clampedRatio
        }

        prevLastSample = input.last()
        phase -= input.size.toDouble()
        if (phase < 0.0) phase = 0.0
        if (phase >= input.size) phase = (input.size - 1).toDouble().coerceAtLeast(0.0)
        return output
    }
}

class PacketLossConcealer(
    private val decayFactor: Double = 0.72,
    private val maxConcealFrames: Int = 8
) {
    private var lastGoodFrame: ShortArray? = null
    private var lostStreak: Int = 0

    fun onValidFrame(frame: ShortArray): ShortArray {
        lastGoodFrame = frame.copyOf()
        lostStreak = 0
        return frame
    }

    fun onLostFrame(frameSize: Int): ShortArray {
        lostStreak++
        val prev = lastGoodFrame
        if (prev == null || lostStreak > maxConcealFrames) {
            return ShortArray(frameSize)
        }
        val atten = decayFactor.pow(lostStreak.toDouble())
        return ShortArray(frameSize) { idx ->
            val src = if (idx < prev.size) prev[idx].toInt() else 0
            (src * atten).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
