package com.example.carnc.mictest

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneMeterTest {
    private val fs = 48_000

    private fun signal(noise: Float, vararg tones: Pair<Double, Double>): FloatArray {
        val r = Random(3)
        return FloatArray(fs) { n ->
            tones.sumOf { (hz, a) -> a * sin(2 * PI * hz * n / fs + 0.4) }.toFloat() +
                noise * (r.nextFloat() - 0.5f)
        }
    }

    @Test fun measuresLevel() {
        assertEquals(-20.0, ToneMeter.levelDb(signal(0f, 200.0 to 0.1), 0, fs / 2, 200.0, fs), 0.1)
    }

    @Test fun hearsAQuietToneInNoise() {
        val x = signal(0.001f, 200.0 to 0.0005)
        assertTrue(ToneMeter.prominenceDb(x, 0, fs / 2, 200.0, fs) >= MicTest.HEARD_DB)
    }

    @Test fun doesNotHearAToneInNoiseAlone() {
        for (hz in MicTest.OWN_TONES_HZ + MicTest.EXTERNAL_TONES_HZ) {
            assertTrue(ToneMeter.prominenceDb(signal(0.001f), 0, fs, hz, fs) < MicTest.HEARD_DB)
        }
        assertTrue(ToneMeter.prominenceDb(FloatArray(fs), 0, fs, 200.0, fs) < MicTest.HEARD_DB)
    }

    @Test fun ownTonesAndExternalToneDoNotMaskEachOther() {
        val x = signal(0.001f, *(MicTest.OWN_TONES_HZ.map { it to 0.01 } + (200.0 to 0.05) + (400.0 to 0.02) + (600.0 to 0.005)).toTypedArray())
        for (hz in MicTest.OWN_TONES_HZ + MicTest.EXTERNAL_TONES_HZ) {
            val p = ToneMeter.prominenceDb(x, 0, fs, hz, fs)
            assertTrue("$hz Hz: $p", p >= MicTest.HEARD_DB)
        }
        // With one own tone missing, it must not appear to be there.
        val y = signal(0.001f, 63.0 to 0.01, 125.0 to 0.01, 500.0 to 0.01, 200.0 to 0.05)
        assertTrue(ToneMeter.prominenceDb(y, 0, fs, 250.0, fs) < MicTest.HEARD_DB)
    }
}
