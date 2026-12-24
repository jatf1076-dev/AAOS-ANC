package com.example.carnc.anc

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * The measured path from a sample we play to the moment the error mic hears
 * it: Android's output and input buffering, the speaker, the air and the mic.
 *
 * Stored as a short impulse response at a reduced sample rate, starting
 * [firstLag] reduced-rate samples after playback.
 */
class SecondaryPath(
    private val taps: FloatArray,
    private val firstLag: Int,
    private val decimation: Int,
    private val sampleRateHz: Int
) {
    /** Delay of the strongest part of the path, in full-rate samples. */
    val peakDelaySamples: Int = (firstLag + (taps.indices.maxByOrNull { abs(taps[it]) } ?: 0)) * decimation

    /** Upper end of the path's delay, in full-rate samples. */
    val delaySamples: Int = (firstLag + taps.size) * decimation

    /** Largest gain in the band we cancel; used to avoid boosting frequencies the speaker can't play. */
    val peakGain: Double

    init {
        var peak = 0.0
        val r = DoubleArray(2)
        for (hz in 20..MAX_FREQUENCY_HZ step 10) {
            responseAt(hz.toDouble(), r)
            peak = max(peak, r[0] * r[0] + r[1] * r[1])
        }
        peakGain = kotlin.math.sqrt(peak)
    }

    /** Writes the real and imaginary parts of the path's response at [hz] into [out]. */
    fun responseAt(hz: Double, out: DoubleArray) {
        val w = 2.0 * PI * hz * decimation / sampleRateHz
        var re = 0.0
        var im = 0.0
        for (k in taps.indices) {
            val angle = w * (firstLag + k)
            re += taps[k] * cos(angle)
            im -= taps[k] * sin(angle)
        }
        // Undo the droop from holding the probe and averaging the recording
        // over `decimation` samples. The two phase shifts cancel exactly.
        val half = PI * hz / sampleRateHz
        val droop = if (half < 1e-9) 1.0 else sin(half * decimation) / (decimation * sin(half))
        out[0] = re / (droop * droop)
        out[1] = im / (droop * droop)
    }

    companion object {
        const val MAX_FREQUENCY_HZ = 800
    }
}

/**
 * Measures the [SecondaryPath] by playing a few seconds of quiet
 * low-frequency noise and correlating it with what the mic picks up.
 *
 * Call [process] once per sample until [done], then [solve].
 */
class PathCalibrator(private val sampleRateHz: Int, seed: Int = 1) {
    private val decimation = (sampleRateHz / 3000.0).roundToInt().coerceAtLeast(1)
    private val rate = sampleRateHz / decimation
    private val settle = rate / 2
    private val probe = Random(seed).let { r ->
        FloatArray(rate * 3) { if (r.nextBoolean()) PROBE_LEVEL else -PROBE_LEVEL }
    }
    private val maxLag = (rate * 0.4).toInt()
    private val recorded = FloatArray(probe.size + maxLag + TAPS)
    private var n = 0
    private var sum = 0f

    val done: Boolean get() = n / decimation >= settle + recorded.size

    fun process(micSample: Float): Float {
        if (done) return 0f
        val slot = n / decimation - settle
        sum += micSample
        if (n % decimation == decimation - 1) {
            if (slot >= 0) recorded[slot] = sum / decimation
            sum = 0f
        }
        n++
        return if (slot in probe.indices) probe[slot] else 0f
    }

    /** Returns the path, or null if the mic couldn't hear the probe clearly over other sound. */
    fun solve(): SecondaryPath? {
        val mean = recorded.average().toFloat()
        val h = FloatArray(maxLag + TAPS) { lag ->
            var acc = 0.0
            for (i in probe.indices) if (i + lag < recorded.size) acc += probe[i] * (recorded[i + lag] - mean)
            (acc / (probe.size * PROBE_LEVEL * PROBE_LEVEL)).toFloat()
        }
        val peak = (0 until maxLag).maxByOrNull { abs(h[it]) } ?: return null
        val first = max(0, peak - TAPS / 5)
        val taps = h.copyOfRange(first, first + TAPS)

        // How much of the recording does the measured path explain?
        var total = 0.0
        var residual = 0.0
        for (i in recorded.indices) {
            var predicted = 0f
            for (k in taps.indices) {
                val j = i - first - k
                if (j in probe.indices) predicted += taps[k] * probe[j]
            }
            val y = recorded[i] - mean
            total += y * y
            residual += (y - predicted) * (y - predicted)
        }
        if (total < 1e-9 || residual / total > MAX_UNEXPLAINED) return null
        return SecondaryPath(taps, first, decimation, sampleRateHz)
    }

    private companion object {
        const val TAPS = 128
        const val PROBE_LEVEL = 0.1f
        const val MAX_UNEXPLAINED = 0.15
    }
}
