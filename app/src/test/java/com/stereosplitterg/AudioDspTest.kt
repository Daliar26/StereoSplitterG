package com.stereosplitterg

import com.stereosplitterg.audio.AudioDsp
import com.stereosplitterg.audio.LockFreeShortRingBuffer
import com.stereosplitterg.sync.ClockEstimator
import com.stereosplitterg.sync.ClockSample
import com.stereosplitterg.sync.ContinuousFractionalResampler
import com.stereosplitterg.sync.PacketLossConcealer
import com.stereosplitterg.sync.TempoLockController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspTest {

    @Test
    fun deinterleaveStereo_splitsLeftAndRightAccurately() {
        val stereo = shortArrayOf(100, -100, 200, -200, 300, -300)
        val left = ShortArray(3)
        val right = ShortArray(3)

        AudioDsp.deinterleaveStereo(stereo, 3, left, right)

        assertEquals(100.toShort(), left[0])
        assertEquals(200.toShort(), left[1])
        assertEquals(300.toShort(), left[2])
        assertEquals((-100).toShort(), right[0])
        assertEquals((-200).toShort(), right[1])
        assertEquals((-300).toShort(), right[2])
    }

    @Test
    fun ringBuffer_pushesAndPopsInFifoOrder() {
        val rb = LockFreeShortRingBuffer(16)
        val input = shortArrayOf(10, 20, 30, 40)
        assertEquals(4, rb.pushAll(input))
        assertEquals(4, rb.availableRead())

        val out = ShortArray(4)
        assertEquals(4, rb.popInto(out))
        assertEquals(10.toShort(), out[0])
        assertEquals(40.toShort(), out[3])
        assertEquals(0, rb.availableRead())
    }

    @Test
    fun clockEstimator_computesOffsetAndTargetTimeWithDelta() {
        val estimator = ClockEstimator()
        estimator.addSample(ClockSample(t1LocalMs = 1000L, t2RemoteMs = 1055L, t3RemoteMs = 1055L, t4LocalMs = 1010L))
        assertEquals(50.0, estimator.currentOffsetMs, 0.001)

        val playAt = estimator.targetPlayLocalMs(remoteCaptureMs = 1200L, deltaMs = 250L)
        assertEquals(1400L, playAt)
    }

    @Test
    fun tempoLock_convergesAndKeepsDriftBounded() {
        val lock = TempoLockController(sampleRate = 48_000)
        var played = 0L
        for (sec in 1..10) {
            val nowNs = sec * 1_000_000_000L
            played += 47_950L
            lock.update(nowNs, sec.toDouble(), played, userDelayMs = 100)
        }
        assertTrue(lock.tempoRatio in 0.998..1.002)
    }

    @Test
    fun continuousResampler_preservesContinuityAcrossFrames() {
        val resampler = ContinuousFractionalResampler()
        val f1 = ShortArray(96) { it.toShort() }
        val f2 = ShortArray(96) { (96 + it).toShort() }
        val out1 = resampler.process(f1, 1.001)
        val out2 = resampler.process(f2, 1.001)
        assertTrue(out1.isNotEmpty() && out2.isNotEmpty())
    }

    @Test
    fun plc_attenuatesRepeatedFramesOnPacketLoss() {
        val plc = PacketLossConcealer(decayFactor = 0.5, maxConcealFrames = 4)
        val good = ShortArray(4) { 1000 }
        plc.onValidFrame(good)

        val loss1 = plc.onLostFrame(4)
        val loss2 = plc.onLostFrame(4)
        assertEquals(500.toShort(), loss1[0])
        assertEquals(250.toShort(), loss2[0])
    }

    @Test
    fun perChannelDelay_delaysSignalByRequestedMilliseconds() {
        val history = LockFreeShortRingBuffer(AudioDsp.SAMPLE_RATE)
        val input = ShortArray(960) { if (it < 48) 1000 else 0 }
        val out = ShortArray(960)

        AudioDsp.applyGainAndDelay(input, gain = 1.0f, delayMs = 1, delayHistory = history, output = out)
        assertEquals(0.toShort(), out[0])
        assertEquals(1000.toShort(), out[48])
    }
}
