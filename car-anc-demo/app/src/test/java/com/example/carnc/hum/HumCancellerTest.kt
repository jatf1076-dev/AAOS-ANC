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
        car: Car, seconds: Int, path: SecondaryPath = car.calibrate(), from: Int = 14, hum: (Int) -> Float
    ): Outcome {
        car.peak = 0f
        val active = HumCanceller(path, fs)
        val with = DoubleArray(2)
        val without = DoubleArray(2)
        // Low-passed phasors at each tone: [tone * 2 + (0 with, 1 without)]
        val re = DoubleArray(4)
        val im = DoubleArray(4)
        var phase = 0.0
        val states = IntArray(4)
        for (n in 0 until seconds * fs) {
            val h = hum(n)
            val mic = car.mic(h)
            car.play(active.process(mic))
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
        for (delayMs in listOf(40, 120, 200)) for ((from, to) in listOf(12 to 33, 14 to x.size / fs - 1)) {
            val o = run(Car(delayMs), to, from = from) { n -> 0.02f * x[n] }
            println("REAL DRIVE $from-$to s delay=$delayMs ms change=%.1f / %.1f dB usable=${o.canceller.usable.toList()} pitch=%.1f"
                .format(o.changeDb[0], o.changeDb[1], o.canceller.pitchHz))
        }
    }
}
