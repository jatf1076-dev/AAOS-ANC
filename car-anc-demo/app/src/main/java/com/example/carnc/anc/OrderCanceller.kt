package com.example.carnc.anc

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Cancels a single engine "order" -- a tone whose frequency is a fixed
 * multiple of the crankshaft's rotation rate -- using the Filtered-x LMS
 * (FxLMS) algorithm with a *synthesized* sine/cosine reference instead of a
 * reference microphone.
 *
 * Why synthesize the reference instead of recording it? Two reasons real
 * OEM systems do the same thing:
 *  1. It sidesteps acoustic feedback -- a physical reference mic tends to
 *     pick up the canceling speaker's own output, which can make the
 *     adaptation unstable.
 *  2. It means the whole system needs only ONE microphone: the error mic
 *     near the listener. A reference mic has to sit right at the noise
 *     source, which most devices (and this demo) simply don't have.
 *
 * Background: Kuo & Morgan, "Active Noise Control Systems" (Wiley, 1996),
 * chapter 8, covers narrowband ANC with a synthesized reference in detail.
 */
class OrderCanceller(
    private val order: Double,
    private val path: SecondaryPath,
    private val maxAmplitude: Float
) {
    private var weightCos = 0.0
    private var weightSin = 0.0

    // The secondary path's response at this order's current frequency. For a
    // steady tone, filtering the reference through the path is just a gain
    // and a phase shift, so there is no need to run a long filter.
    private val response = DoubleArray(2)
    private var responseHz = -1.0
    private var active = false

    // A correction isn't heard until the path's delay has passed. Adapting
    // faster than that overshoots and turns into a runaway, so the step size
    // shrinks as the delay grows.
    private val stepSize = 0.2 / (path.delaySamples + 1000)

    /** Call when RPM may have changed; cheap if it hasn't. */
    fun setRpm(rpm: Double) {
        val hz = order * rpm / 60.0
        if (hz == responseHz) return
        responseHz = hz
        active = hz >= MIN_FREQUENCY_HZ && hz <= SecondaryPath.MAX_FREQUENCY_HZ
        if (active) path.responseAt(hz, response) else reset()
    }

    /**
     * Advances this order's canceller by one audio sample.
     *
     * @param crankPhaseRadians running crank phase, shared across every
     *   order so they stay phase-locked (see [EngineOrderCanceller]).
     * @param errorSample the latest error-mic sample: the real noise plus
     *   whatever anti-noise has reached the mic so far.
     * @return this order's contribution to the anti-noise sample.
     */
    fun process(crankPhaseRadians: Double, errorSample: Float): Float {
        if (!active) return 0f
        val theta = order * crankPhaseRadians
        val c = cos(theta)
        val s = sin(theta)
        val antiNoise = weightCos * c + weightSin * s

        // The references as the mic would hear them (the "filtered-x" part).
        val filteredCos = response[0] * c - response[1] * s
        val filteredSin = response[0] * s + response[1] * c

        // The mic hears noise PLUS anti-noise, so reducing the error means
        // stepping against the gradient: subtract, never add.
        val power = response[0] * response[0] + response[1] * response[1]
        val floor = 0.01 * path.peakGain * path.peakGain + 1e-12
        val mu = 2.0 * stepSize / (power + floor)
        weightCos -= mu * errorSample * filteredCos
        weightSin -= mu * errorSample * filteredSin

        // Hard limit on how loud this order can ever get.
        val amplitude = hypot(weightCos, weightSin)
        if (amplitude > maxAmplitude) {
            weightCos *= maxAmplitude / amplitude
            weightSin *= maxAmplitude / amplitude
        }
        return antiNoise.toFloat()
    }

    fun reset() {
        weightCos = 0.0
        weightSin = 0.0
    }

    private companion object {
        const val MIN_FREQUENCY_HZ = 20.0
    }
}

/**
 * Cancels an engine's dominant firing tone and its first few harmonics
 * together, since real engine noise is never just a single pure tone.
 *
 * All the harmonics share one crankshaft phase accumulator (integrated from
 * RPM every sample) so, say, a 2nd-order and a 4th-order cancellation stay
 * locked to the same rotation instead of drifting apart.
 */
class EngineOrderCanceller(
    cylinders: Int,
    harmonics: Int,
    path: SecondaryPath,
    private val sampleRateHz: Int,
    maxOutput: Float = 0.3f
) {
    // A 4-stroke engine fires each cylinder once every 2 revolutions, so the
    // dominant "engine order" is cylinders / 2 -- order 2 for an inline-4,
    // order 3 for a V6, order 4 for a V8 (like the 6.2L in a Tahoe,
    // Suburban, Yukon, or Escalade), and so on.
    private val baseOrder = cylinders / 2.0

    private val cancellers = (1..harmonics).map { harmonicIndex ->
        OrderCanceller(baseOrder * harmonicIndex, path, maxOutput / harmonics)
    }

    private var crankPhase = 0.0

    private fun advancePhase(rpm: Double) {
        val revsPerSecond = rpm / 60.0
        crankPhase += 2.0 * PI * revsPerSecond / sampleRateHz
        // Two revolutions, so half orders (odd cylinder counts) wrap cleanly too.
        if (crankPhase > 4.0 * PI) crankPhase -= 4.0 * PI
    }

    /**
     * @param rpm current engine speed, from an [EngineRpmSource].
     * @param errorSample the latest sample from the error microphone.
     * @return the anti-noise sample to send to the canceling speaker(s).
     */
    fun process(rpm: Double, errorSample: Float): Float {
        advancePhase(rpm)
        var antiNoise = 0f
        for (canceller in cancellers) {
            canceller.setRpm(rpm)
            antiNoise += canceller.process(crankPhase, errorSample)
        }
        return antiNoise
    }

    fun reset() {
        cancellers.forEach { it.reset() }
        crankPhase = 0.0
    }
}
