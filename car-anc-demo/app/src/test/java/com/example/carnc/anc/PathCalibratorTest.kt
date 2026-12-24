package com.example.carnc.anc

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PathCalibratorTest {
    private val fs = 48_000

    private fun calibrate(delay: Int, gain: Float, noise: Double = 0.0): SecondaryPath? {
        val c = PathCalibrator(fs)
        val played = FloatArray(1 shl 15)
        var n = 0
        while (!c.done) {
            val mic = gain * played[(n - 1 - delay) and (played.size - 1)] + noise * sin(2 * PI * 100 * n / fs)
            played[n++ and (played.size - 1)] = c.process(mic.toFloat())
        }
        return c.solve()
    }

    @Test fun measuresDelayAndGain() {
        for (ms in listOf(0, 20, 60, 150, 300)) for (noise in listOf(0.0, 0.0005)) {
            val delay = fs * ms / 1000
            val path = calibrate(delay, 0.05f, noise)
            assertNotNull("$ms ms", path)
            for (hz in listOf(120.0, 200.0, 400.0)) {
                val r = DoubleArray(2)
                path!!.responseAt(hz, r)
                val angle = -2 * PI * hz * (delay + 1) / fs
                assertEquals("$ms ms $hz Hz", 0.05 * cos(angle), r[0], 0.01)
                assertEquals("$ms ms $hz Hz", 0.05 * sin(angle), r[1], 0.01)
            }
        }
    }

    @Test fun refusesWhenTheSpeakerCannotBeHeard() {
        assertNull(calibrate(1000, 0f))
        assertNull(calibrate(1000, 0.05f, noise = 0.05))
    }
}
