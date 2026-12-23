package com.example.carnc.anc

import kotlin.math.PI
import kotlin.math.cos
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
    secondaryPathEstimate: FloatArray,
    private val stepSize: Float
) {
    private var weightCos = 0f
    private var weightSin = 0f

    // Estimate of the "secondary path": the acoustic path from the
    // canceling speaker, through cabin air, to the error microphone. The
    // LMS update needs the reference filtered through this estimate, or the
    // adaptation points in the wrong direction. See AncAudioEngine for how
    // this demo's placeholder estimate is built, and the README for how a
    // real installation measures it.
    private val secondaryPath = secondaryPathEstimate.copyOf()
    private val cosHistory = FloatArray(secondaryPath.size)
    private val sinHistory = FloatArray(secondaryPath.size)
    private var historyIndex = 0

    /**
     * Advances this order's canceller by one audio sample.
     *
     * @param crankPhaseRadians a running phase accumulator for one full
     *   crank revolution, shared across every order/harmonic so they all
     *   stay phase-locked (see [EngineOrderCanceller]).
     * @param errorSample e(n): the latest sample from the error microphone
     *   -- what's left over after the *previous* anti-noise sample combined
     *   acoustically with the real noise.
     * @return this order's contribution to the anti-noise sample y(n) to
     *   send to the canceling speaker.
     */
    fun process(crankPhaseRadians: Double, errorSample: Float): Float {
        val theta = order * crankPhaseRadians
        val referenceCos = cos(theta).toFloat()
        val referenceSin = sin(theta).toFloat()

        val antiNoise = weightCos * referenceCos + weightSin * referenceSin

        // Filter both quadrature references through the secondary-path
        // estimate so the weight update below points the right way
        // (this is the "filtered-x" part of FxLMS).
        cosHistory[historyIndex] = referenceCos
        sinHistory[historyIndex] = referenceSin
        var filteredCos = 0f
        var filteredSin = 0f
        for (tap in secondaryPath.indices) {
            val idx = (historyIndex - tap + cosHistory.size) % cosHistory.size
            filteredCos += secondaryPath[tap] * cosHistory[idx]
            filteredSin += secondaryPath[tap] * sinHistory[idx]
        }
        historyIndex = (historyIndex + 1) % cosHistory.size

        // Normalized step size (this makes it FxNLMS) so a loud moment
        // doesn't blow the adaptation up and a quiet moment doesn't stall
        // it.
        val power = filteredCos * filteredCos + filteredSin * filteredSin + 1e-6f
        val mu = stepSize / power
        weightCos += mu * errorSample * filteredCos
        weightSin += mu * errorSample * filteredSin

        return antiNoise
    }

    fun reset() {
        weightCos = 0f
        weightSin = 0f
        cosHistory.fill(0f)
        sinHistory.fill(0f)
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
    secondaryPathEstimate: FloatArray,
    stepSize: Float,
    private val sampleRateHz: Int
) {
    // A 4-stroke engine fires each cylinder once every 2 revolutions, so the
    // dominant "engine order" is cylinders / 2 -- order 2 for an inline-4,
    // order 3 for a V6, order 4 for a V8 (like the 6.2L in a Tahoe,
    // Suburban, Yukon, or Escalade), and so on.
    private val baseOrder = cylinders / 2.0

    private val cancellers = (1..harmonics).map { harmonicIndex ->
        OrderCanceller(baseOrder * harmonicIndex, secondaryPathEstimate, stepSize)
    }

    private var crankPhase = 0.0

    private fun advancePhase(rpm: Double) {
        val revsPerSecond = rpm / 60.0
        crankPhase += 2.0 * PI * revsPerSecond / sampleRateHz
        if (crankPhase > 2.0 * PI) crankPhase -= 2.0 * PI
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
            antiNoise += canceller.process(crankPhase, errorSample)
        }
        return antiNoise
    }

    fun reset() {
        cancellers.forEach { it.reset() }
        crankPhase = 0.0
    }
}
