package com.example.carnc.hum

import com.example.carnc.anc.PathCalibrator
import com.example.carnc.anc.SecondaryPath
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Simulates the car: a delay, a filter, a very quiet mic, and hiss. */
class HumCancellerTest {
    private val fs = 48_000

    private inner class Car(delayMs: Int, var gain: Float = 0.02f, private val hiss: Float = 0.0002f) {
        var delay = fs * delayMs / 1000
        private val fir = floatArrayOf(0.1f, 0.3f, 0.5f, 0.3f, -0.2f, -0.1f)
        private val played = FloatArray(1 shl 15)
        private val random = Random(5)
        private var n = 0
        var peak = 0f
        var ownPeak = 0f

        fun mic(hum: Float): Float {
            var y = hum + hiss * (random.nextFloat() - 0.5f)
            for (k in fir.indices) y += gain * fir[k] * played[(n - 1 - delay - 9 * k) and (played.size - 1)]
            return y
        }

        fun play(y: Float) {
            peak = maxOf(peak, abs(y))
            played[n++ and (played.size - 1)] = y
        }

        fun calibrate(): SecondaryPath {
            val c = PathCalibrator(fs)
            while (!c.done) play(c.process(mic(0f)))
            return c.solve()!!
        }
    }

    private class Outcome(val changeDb: List<Double>, val canceller: HumCanceller)

    /** Runs [seconds] of [hum] and compares each tone at the mic with and without our sound. */
    private fun run(
        car: Car, seconds: Int, path: SecondaryPath = car.calibrate(), from: Int = 14, sync: List<Double> = listOf(0.0, 0.0),
        mph: ((Int) -> Double)? = null, hum: (Int) -> Float
    ): Outcome {
        car.peak = 0f
        val active = HumCanceller(path, fs)
        active.syncDegrees = sync
        val with = DoubleArray(2)
        val without = DoubleArray(2)
        // Low-passed phasors at each tone: [tone * 2 + (0 with, 1 without)]
        val re = DoubleArray(4)
        val im = DoubleArray(4)
        var phase = 0.0
        val states = IntArray(4)
        for (n in 0 until seconds * fs) {
            val h = hum(n)
            if (mph != null && n % 4800 == 0) active.band = HumBand.forSpeed(mph(n))
            val mic = car.mic(h)
            car.play(active.process(mic))
            if (n >= from * fs) car.ownPeak = maxOf(car.ownPeak, abs(mic - h))
            phase += 2 * PI * active.pitchHz / fs
            for (t in 0..1) {
                val c = kotlin.math.cos((t + 1) * phase)
                val s = sin((t + 1) * phase)
                for (k in 0..1) {
                    val v = if (k == 0) mic else h
                    re[2 * t + k] += (v * c - re[2 * t + k]) / (0.1 * fs)
                    im[2 * t + k] += (v * s - im[2 * t + k]) / (0.1 * fs)
                }
            }
            if (System.getenv("HUM_TRACE") != null && n % (2 * fs) == 0) {
                print("%.0f%s ".format(active.pitchHz, active.state.name.take(1)))
            }
            if (n < from * fs || n % 480 != 0) continue
            states[active.state.ordinal]++
            for (t in 0..1) {
                with[t] += re[2 * t] * re[2 * t] + im[2 * t] * im[2 * t]
                without[t] += re[2 * t + 1] * re[2 * t + 1] + im[2 * t + 1] * im[2 * t + 1]
            }
        }
        println("states=${states.toList()}")
        return Outcome((0..1).map { 10 * log10(with[it] / without[it]) }, active)
    }

    private fun steady(level: Float) = { n: Int ->
        (level * (sin(2 * PI * 200.0 * n / fs) + sin(2 * PI * 400.0 * n / fs + 1))).toFloat()
    }

    /** Pitch wandering at the rate measured in a real drive. */
    private fun wandering(level: Float): (Int) -> Float {
        var phase = 0.0
        return { n ->
            val hz = 200 + 7 * sin(2 * PI * n / fs / 22.0)
            phase += 2 * PI * hz / fs
            (level * (sin(phase) + 0.6 * sin(2 * phase + 1))).toFloat()
        }
    }

    @Test fun cancelsSteadyToneAtAnyDelay() {
        for (delayMs in listOf(20, 60, 120, 250)) {
            val o = run(Car(delayMs), 20, hum = steady(0.0005f))
            println("steady delay=$delayMs ms change=%.1f / %.1f dB".format(o.changeDb[0], o.changeDb[1]))
            for (c in o.changeDb) assertTrue("$delayMs ms: $c dB", c < -15)
        }
    }

    @Test fun followsAWanderingPitch() {
        for (delayMs in listOf(40, 120, 200)) {
            val o = run(Car(delayMs), 40, hum = wandering(0.0005f))
            println("wandering delay=$delayMs ms change=%.1f / %.1f dB".format(o.changeDb[0], o.changeDb[1]))
            for (c in o.changeDb) assertTrue("$delayMs ms: $c dB", c < -12)
        }
    }

    @Test fun correctsAPathThatChangedAfterCalibration() {
        val car = Car(100)
        val path = car.calibrate()
        car.gain *= 0.5f
        car.delay += 48 // 1 ms: 72 degrees at 200 Hz and 144 degrees at 400 Hz
        val o = run(car, 20, path, hum = steady(0.0003f))
        println("changed path change=%.1f / %.1f dB".format(o.changeDb[0], o.changeDb[1]))
        for (c in o.changeDb) assertTrue("$c dB", c < -12)
    }

    @Test fun survivesAVolumeChange() {
        val car = Car(100)
        val path = car.calibrate()
        val hum = steady(0.0003f)
        val o = run(car, 40, path, from = 32) { n -> if (n == 15 * fs) car.gain *= 3; hum(n) }
        println("volume x3 change=%.1f / %.1f dB".format(o.changeDb[0], o.changeDb[1]))
        for (c in o.changeDb) assertTrue("$c dB", c < -12)
    }

    /** A voice that happens to hit the hum's pitch must not come back as a loud echo. */
    @Test fun doesNotEchoAVoice() {
        val car = Car(120)
        val hum = steady(0.0003f)
        run(car, 40) { n ->
            val t = n.toDouble() / fs
            val word = if (t > 14 && t % 1.3 < 0.25) sin(PI * (t % 1.3) / 0.25) else 0.0
            hum(n) + (0.002 * word * (sin(2 * PI * 203 * t) + sin(2 * PI * 406 * t))).toFloat()
        }
        // The hum alone needs a peak of about 0.0006 from us; the voice peaks at 0.0046.
        println("voice: our peak at the mic=%.5f".format(car.ownPeak))
        assertTrue("${car.ownPeak}", car.ownPeak < 0.0014f)
    }

    @Test fun syncShiftsOurSoundWithoutUpsettingTheApp() {
        val straight = run(Car(100), 24, hum = steady(0.0003f))
        // At 60 degrees our sound is as loud as the hum but only half opposed: no net change.
        val shifted = run(Car(100), 24, sync = listOf(60.0, 0.0), hum = steady(0.0003f))
        println("sync 60/0: change=%.1f / %.1f dB".format(shifted.changeDb[0], shifted.changeDb[1]))
        assertEquals(0.0, shifted.changeDb[0], 1.0)
        assertTrue(shifted.changeDb[1] < -20)
        assertEquals(straight.canceller.state, shifted.canceller.state)
        assertTrue(shifted.canceller.usable[0])
    }

    @Test fun usesTheCarsSpeed() {
        assertEquals(HumBand.PARKED, HumBand.forSpeed(null))
        assertEquals(HumBand.PARKED, HumBand.forSpeed(0.0))
        assertEquals(null, HumBand.forSpeed(30.0))
        // A 200 Hz tone is not the hum at 60 mph, where it would be near 157 Hz.
        val wrong = Car(100)
        run(wrong, 12, mph = { 60.0 }, hum = steady(0.0005f))
        assertEquals(0f, wrong.peak)
        val o = run(Car(100), 20, mph = { 60.0 }) { n -> (0.0005 * sin(2 * PI * 157.0 * n / fs)).toFloat() }
        println("60 mph change=%.1f dB".format(o.changeDb[0]))
        assertTrue(o.changeDb[0] < -15)
    }

    @Test fun staysQuietWhenThereIsNoHum() {
        val car = Car(100)
        val o = run(car, 12) { 0f }
        assertEquals(HumCanceller.State.SEARCHING, o.canceller.state)
        assertEquals(0f, car.peak)
    }

    @Test fun doesNotPlayWhenTheMicCannotHearUs() {
        val car = Car(100)
        val path = car.calibrate()
        car.gain = 0f
        val o = run(car, 12, path, hum = steady(0.0005f))
        assertFalse(o.canceller.usable[0])
        assertFalse(o.canceller.usable[1])
    }

    @Test fun outputIsCapped() {
        val car = Car(100)
        run(car, 12, hum = steady(0.05f))
        assertTrue("${car.peak}", car.peak <= 2 * HumCanceller.MAX_OUTPUT + 0.001)
    }

    /** Uses a private recording when HUM_RECORDING points to one (mono 48 kHz floats). */
    @Test fun realDrive() {
        val file = System.getenv("HUM_RECORDING")?.let(::File)
        assumeTrue(file?.exists() == true)
        val floats = ByteBuffer.wrap(file!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val x = FloatArray(floats.remaining()).also { floats.get(it) }
        // Display readings from the same video: second to mph.
        val speeds = listOf(
            0 to 78, 2 to 77, 3 to 75, 4 to 74, 5 to 73, 7 to 74, 9 to 76, 10 to 77, 13 to 78, 18 to 77, 19 to 76,
            21 to 75, 26 to 76, 35 to 77, 39 to 78, 41 to 79, 44 to 80
        )
        val mph = { n: Int -> speeds.last { it.first <= n / fs }.second.toDouble() }
        for (useSpeed in listOf(false, true)) for (delayMs in listOf(40, 120, 200))
            for ((from, to) in listOf(12 to 33, 14 to x.size / fs - 1)) {
                val o = run(Car(delayMs), to, from = from, mph = mph.takeIf { useSpeed }) { n -> 0.02f * x[n] }
                println("REAL DRIVE speed=$useSpeed $from-$to s delay=$delayMs ms change=%.1f / %.1f dB"
                    .format(o.changeDb[0], o.changeDb[1]))
            }
    }
}
