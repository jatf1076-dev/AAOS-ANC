package com.example.carnc.anc

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Simulates speaker -> delay -> room -> mic, with noise added at the mic. */
class CancellationTest {
    private val fs = 48_000
    private val room = floatArrayOf(0.05f, 0.15f, 0.25f, 0.25f, 0.15f, 0.10f, 0.05f)

    private inner class Room(delayMs: Int, var gain: Float = 1f) {
        private val delay = fs * delayMs / 1000
        private val played = FloatArray(1 shl 15)
        private var n = 0
        private val hiss = Random(7)
        var peakOutput = 0f

        fun mic(noise: Float): Float {
            var sum = noise + 0.002f * (hiss.nextFloat() - 0.5f)
            for (k in room.indices) sum += gain * room[k] * played[(n - 1 - delay - k) and (played.size - 1)]
            return sum
        }

        fun play(y: Float) {
            peakOutput = maxOf(peakOutput, abs(y))
            played[n++ and (played.size - 1)] = y
        }
    }

    private fun tone(n: Int, hz: Double, level: Float) = level * sin(2 * PI * hz * n / fs + 0.7).toFloat()

    private fun calibrate(room: Room, noise: (Int) -> Float = { 0f }): SecondaryPath? {
        val c = PathCalibrator(fs)
        var n = 0
        while (!c.done) room.play(c.process(room.mic(noise(n++))))
        return c.solve()
    }

    /** Returns (mic RMS in the last half second) / (RMS of the noise alone). */
    private fun cancel(room: Room, path: SecondaryPath, seconds: Int = 6, rpmError: Double = 0.0, rpm: (Int) -> Double): Double {
        val c = EngineOrderCanceller(4, 3, path, fs)
        room.peakOutput = 0f
        var phase = 0.0
        var after = 0.0
        var before = 0.0
        val total = fs * seconds
        for (n in 0 until total) {
            phase += 2 * PI * rpm(n) / 60 / fs
            val noise = (0.1 * sin(2 * phase + 0.7) + 0.03 * sin(4 * phase + 1.9)).toFloat()
            val e = room.mic(noise)
            room.play(c.process(rpm(n) + rpmError, e))
            if (n >= total - fs / 2) {
                after += e * e
                before += noise * noise
            }
        }
        return sqrt(after / before)
    }

    @Test fun cancelsAcrossDelaysAndSpeeds() {
        for (delayMs in listOf(0, 7, 20, 60, 150)) {
            for (rpm in listOf(800.0, 3000.0, 5950.0)) {
                val room = Room(delayMs)
                val path = calibrate(room)
                assertNotNull("calibration at $delayMs ms", path)
                val ratio = cancel(room, path!!) { rpm }
                println("delay=$delayMs ms rpm=$rpm remaining=%.3f peak=%.2f".format(ratio, room.peakOutput))
                assertTrue("delay=$delayMs rpm=$rpm ratio=$ratio", ratio < 0.2)
            }
        }
    }

    @Test fun smallRpmErrorIsTolerated() {
        for (error in listOf(1.0, 3.0, 10.0, 30.0)) {
            val room = Room(40)
            val ratio = cancel(room, calibrate(room)!!, rpmError = error) { 3000.0 }
            println("rpm off by $error remaining=%.3f".format(ratio))
            if (error <= 1.0) assertTrue("ratio=$ratio", ratio < 0.5)
        }
    }

    @Test fun slowRpmSweepIsNotAmplified() {
        val room = Room(20)
        val ratio = cancel(room, calibrate(room)!!) { n -> 1500.0 + 100.0 * n / fs }
        println("sweep remaining=%.3f".format(ratio))
        assertTrue("ratio=$ratio", ratio < 1.1)
    }

    @Test fun survivesVolumeChangeAfterCalibration() {
        val room = Room(40, gain = 0.5f)
        val path = calibrate(room)!!
        room.gain = 2f
        val ratio = cancel(room, path) { 3000.0 }
        println("volume x4 remaining=%.3f".format(ratio))
        assertTrue("ratio=$ratio", ratio < 0.3)
    }

    @Test fun outputStaysLimitedEvenIfThePathIsWrong() {
        val path = calibrate(Room(20))!!
        val moved = Room(25)
        val ratio = cancel(moved, path) { 3000.0 }
        println("wrong path remaining=%.3f peak=%.2f".format(ratio, moved.peakOutput))
        assertTrue(moved.peakOutput <= 0.301f)
    }

    @Test fun refusesToCalibrateWhenSpeakerIsInaudible() {
        assertNull(calibrate(Room(20, gain = 0f)))
        assertNull(calibrate(Room(20, gain = 0.2f)) { n -> tone(n, 100.0, 0.1f) })
    }

    @Test fun toleratesSomeNoiseDuringCalibration() {
        val room = Room(20)
        val path = calibrate(room) { n -> tone(n, 100.0, 0.03f) }
        assertNotNull(path)
        val ratio = cancel(room, path!!) { 3000.0 }
        println("noisy calibration remaining=%.3f".format(ratio))
        assertTrue("ratio=$ratio", ratio < 0.2)
    }
}
