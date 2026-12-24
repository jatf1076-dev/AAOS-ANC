package com.example.carnc.hum

import com.example.carnc.anc.SecondaryPath
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Finds, follows and cancels a hum made of a tone and its overtone.
 *
 * The plain per-sample FxLMS loop in `anc/` trusts one measurement of the
 * speaker-to-mic path and a pitch it is told. Neither holds in a real car, so
 * this works differently:
 *  1. Search the mic signal for the hum.
 *  2. Follow its pitch with a phase-locked loop.
 *  3. Probe one tone at a time with a sound slightly off the hum's pitch, so
 *     the two can be told apart, and compare what the mic hears with what the path measurement predicted,
 *     giving a correction for each. The other tone keeps the pitch lock.
 *  4. Subtract our own sound from the mic signal to recover the hum as it
 *     would be without us, and play its opposite, timed for when it arrives.
 *
 * Output shrinks to the share of the hum that proves predictable, since
 * chasing noise only adds sound.
 *
 * If the hum is lost it goes quiet and searches again, and if a tone gets
 * louder instead of quieter it goes quiet and probes again.
 *
 * Everything we play is based on sound from a moment ago, so a voice at the
 * hum's pitch would come back as an echo. Output may therefore only get louder
 * gradually, as a real hum does.
 *
 * Each tone is handled as a phasor (amplitude and phase) every [BLOCK] samples.
 */
class HumCanceller(
    private val path: SecondaryPath,
    private val sampleRateHz: Int
) {
    /** Where the lower tone can be, or null to stay silent. See [HumBand]. */
    @Volatile var band: HumBand? = HumBand.PARKED

    /**
     * Shifts each tone we play by this many degrees of its own cycle. The mic
     * isn't where the listener's ears are, so the best timing can differ there.
     */
    @Volatile var syncDegrees: List<Double> = listOf(0.0, 0.0)

    @Volatile
    private var published = Status(State.SEARCHING, 0.0, listOf(null, null))

    /** A snapshot for the screen, safe to read from another thread. */
    val status: Status get() = published

    /**
     * [changeDb] is the estimated effect on each tone at the mic, or null when
     * we aren't playing against it.
     */
    data class Status(val state: State, val pitchHz: Double, val changeDb: List<Double?>)

    enum class State { SEARCHING, LISTENING, PROBING, CANCELLING }

    var state = State.SEARCHING
        private set

    /** Current estimate of the lower tone's pitch. */
    var pitchHz = 0.0
        private set

    private var pitchRate = 0.0 // Hz per second

    /** When true, keeps following the hum but plays nothing. */
    @Volatile var muted = false

    /** Amplitude at the mic of each tone right now, including our own sound. */
    val micLevel = DoubleArray(TONES)

    /** Which tones the probe showed we can influence. */
    val usable = BooleanArray(TONES)

    /** True while a tone needs more output than [MAX_OUTPUT] allows. */
    val limited = BooleanArray(TONES)

    /** How the probe differed from the path measurement: 1 at 0 degrees is perfect. */
    val correction = Array(TONES) { Phasor(1.0, 0.0) }

    private val blockSeconds = BLOCK.toDouble() / sampleRateHz
    private val delayBlocks = (path.peakDelaySamples.toDouble() / BLOCK).roundToInt()
    private val history = WINDOW + delayBlocks + 2

    private var phase = 0.0
    private var inBlock = 0
    private var blocks = 0
    private var blocksInState = 0

    private val phases = DoubleArray(history)
    private val heard = Array(TONES) { Array(history) { Phasor.ZERO } }
    private val played = Array(TONES) { Array(history) { Phasor.ZERO } }
    private val hums = Array(TONES) { Array(LAG + 1) { Phasor.ZERO } }
    private val sumRe = DoubleArray(TONES)
    private val sumIm = DoubleArray(TONES)
    private val output = Array(TONES) { Phasor.ZERO }
    private val previousOutput = Array(TONES) { Phasor.ZERO }

    // Running averages of each hum: fast for playing, slow for judging whether
    // it still is a steady tone and whether we are helping.
    private val steady = Array(TONES) { Phasor.ZERO }
    private val slow = Array(TONES) { Phasor.ZERO }
    private val slowPower = DoubleArray(TONES)
    private val slowMicPower = DoubleArray(TONES)
    private val slowAlignedPower = DoubleArray(TONES)
    private val slowMatch = DoubleArray(TONES)
    private val slowOwnPower = DoubleArray(TONES)
    private val level = DoubleArray(TONES)
    private var retrySeconds = RETRY_SECONDS
    private val bestRatio = DoubleArray(TONES) { 1.0 }
    private val recentRatio = DoubleArray(TONES) { 1.0 }
    private var worseBlocks = 0
    private var lostBlocks = 0
    private var probed = 0
    private val fit = ProbeFit()
    private val search = HumSearch(sampleRateHz)

    private val window = DoubleArray(WINDOW) { 1 - cos(2 * PI * (it + 0.5) / WINDOW) }
    private val windowSum = window.sum()

    fun process(mic: Float): Float {
        val band = band
        if (band == null) {
            if (state != State.SEARCHING) restart()
            return 0f
        }
        if (state == State.SEARCHING) {
            search.add(mic, band)?.let {
                pitchHz = it
                enter(State.LISTENING)
            }
            return 0f
        }
        phase += 2 * PI * pitchHz / sampleRateHz
        var out = 0.0
        val fade = inBlock.toDouble() / BLOCK
        for (t in 0 until TONES) {
            val c = cos((t + 1) * phase)
            val s = sin((t + 1) * phase)
            sumRe[t] += mic * c
            sumIm[t] -= mic * s
            val re = previousOutput[t].re + fade * (output[t].re - previousOutput[t].re)
            val im = previousOutput[t].im + fade * (output[t].im - previousOutput[t].im)
            out += re * c - im * s
        }
        if (++inBlock == BLOCK) {
            inBlock = 0
            endBlock()
            publish()
        }
        return out.toFloat()
    }

    private fun publish() {
        published = Status(state, pitchHz, (0 until TONES).map { t ->
            if (state != State.CANCELLING || !usable[t] || muted || seconds() < SETTLE_SECONDS) null
            else 10 * log10(maxOf(slowMicPower[t], 1e-30) / maxOf(slowPower[t], 1e-30))
        })
    }

    private fun endBlock() {
        val band = band ?: return
        val now = blocks % history
        phases[now] = phase
        val hum = Array(TONES) { Phasor.ZERO }
        for (t in 0 until TONES) {
            heard[t][now] = Phasor(2 * sumRe[t] / BLOCK, 2 * sumIm[t] / BLOCK)
            played[t][now] = (previousOutput[t] + output[t]) * 0.5
            sumRe[t] = 0.0
            sumIm[t] = 0.0
        }
        blocks++
        blocksInState++
        if (blocks < history) return

        for (t in 0 until TONES) {
            val mic = average(heard[t], 0) { ONE }
            micLevel[t] = mic.abs
            val own = correction[t] * ownSound(t)
            hum[t] = mic - own
            // How much of our sound really opposed the hum when it arrived.
            // Judge our timing without the listener's own shift, which is on purpose.
            val aligned = own * Phasor.polar(1.0, -Math.toRadians(syncDegrees[t]))
            slowMatch[t] -= (hum[t].re * aligned.re + hum[t].im * aligned.im + slowMatch[t]) * SLOW_GAIN
            val alignedMic = (hum[t] + aligned).abs
            recentRatio[t] += ((alignedMic / maxOf(hum[t].abs, 1e-15)).let { it * it }.coerceAtMost(4.0) - recentRatio[t]) * 0.1
            slowAlignedPower[t] += (alignedMic * alignedMic - slowAlignedPower[t]) * SLOW_GAIN
            slowOwnPower[t] += (own.abs * own.abs - slowOwnPower[t]) * SLOW_GAIN
            hums[t].copyInto(hums[t], 0, 1)
            hums[t][LAG] = hum[t]
        }
        for (t in 0 until TONES) {
            steady[t] = steady[t] + (hum[t] - steady[t]) * STEADY_GAIN
            if (state != State.PROBING || t != probed) {
                val now = steady[t].abs
                level[t] = if (now < level[t]) level[t] + (now - level[t]) * LEVEL_FALL
                else minOf(now, maxOf(level[t] * LEVEL_RISE, if (state == State.LISTENING) now else 0.0))
            }
            slow[t] = slow[t] + (hum[t] - slow[t]) * SLOW_GAIN
            slowPower[t] += (hum[t].abs * hum[t].abs - slowPower[t]) * SLOW_GAIN
            slowMicPower[t] += (micLevel[t] * micLevel[t] - slowMicPower[t]) * SLOW_GAIN
        }
        val pitchError = pitchError()
        pitchRate = (pitchRate * RATE_LEAK + RATE_GAIN * pitchError / blockSeconds).coerceIn(-MAX_RATE, MAX_RATE)
        pitchHz = (pitchHz + PITCH_GAIN * pitchError + pitchRate * blockSeconds).coerceIn(band.minHz, band.maxHz)

        when (state) {
            State.LISTENING -> if (seconds() > LISTEN_SECONDS) startProbe(0)
            State.PROBING -> probe()
            else -> check()
        }

        for (t in 0 until TONES) {
            previousOutput[t] = output[t]
            output[t] = when {
                state != State.LISTENING && !muted && usable[t] && !(state == State.PROBING && t == probed) ->
                    opposite(t, gradual(t), pitchError) * strength(t)
                state == State.PROBING && t == probed -> output[t] + (probeSound(t) - output[t]) * 0.25
                else -> output[t] * 0.75
            }
        }
    }

    /** The hum, limited to the level it has built up to. */
    private fun gradual(t: Int): Phasor {
        val now = steady[t].abs
        return if (now > level[t]) steady[t] * (level[t] / now) else steady[t]
    }

    private val strengths = DoubleArray(TONES)

    /** Follows the best fixed scale for our output: 1 if fully predictable, 0 if noise. */
    private fun strength(t: Int): Double {
        val best = strengths[t] * slowMatch[t] / maxOf(slowOwnPower[t], 1e-30)
        strengths[t] += (best.coerceIn(MIN_STRENGTH, 1.0) - strengths[t]) * SLOW_GAIN
        return strengths[t]
    }

    /** Goes back a step when the hum is gone or when we make a tone louder. */
    private fun check() {
        if (seconds() < SETTLE_SECONDS) return
        val lost = (0 until TONES).all { slow[it].abs * slow[it].abs < LOST_STEADINESS * slowPower[it] }
        lostBlocks = if (lost) lostBlocks + 1 else 0
        if (lostBlocks * blockSeconds > LOST_SECONDS) {
            restart()
        } else if ((0 until TONES).any { usable[it] && slowAlignedPower[it] > WORSE * slowPower[it] }) {
            startProbe((0 until TONES).first { usable[it] && slowAlignedPower[it] > WORSE * slowPower[it] })
        } else if (worseThanBefore() && seconds() > retrySeconds) {
            retrySeconds *= 2
            startProbe(0)
            tried.fill(false)
        } else if (seconds() > retrySeconds && !usable.all { it }) {
            retrySeconds *= 2 // Probes are audible, so don't keep nagging.
            startProbe(usable.indexOf(false))
        }
    }

    /** True once we have clearly helped less than before for a while, as after a volume change. */
    private fun worseThanBefore(): Boolean {
        var before = 0.0
        var now = 0.0
        for (t in 0 until TONES) if (usable[t]) {
            bestRatio[t] = minOf(bestRatio[t], slowAlignedPower[t] / maxOf(slowPower[t], 1e-30))
            before += bestRatio[t]
            // Judged moment by moment, so the gaps between words clear us.
            now += recentRatio[t]
        }
        worseBlocks = if (now > 4 * before && now > 0.3 * usable.count { it }) worseBlocks + 1 else 0
        return worseBlocks * blockSeconds > WORSE_SECONDS
    }

    private fun restart() {
        blocks = 0
        enter(State.SEARCHING)
        publish()
        retrySeconds = RETRY_SECONDS
        lostBlocks = 0
        inBlock = 0
        pitchRate = 0.0
        sumRe.fill(0.0)
        sumIm.fill(0.0)
        for (t in 0 until TONES) {
            usable[t] = false
            tried[t] = false
            output[t] = Phasor.ZERO
            previousOutput[t] = Phasor.ZERO
            steady[t] = Phasor.ZERO
            level[t] = 0.0
            hums[t].fill(Phasor.ZERO)
        }
    }

    /** What to play now so that it arrives at the mic as the opposite of [hum]. */
    private fun opposite(t: Int, hum: Phasor, pitchError: Double): Phasor {
        // `hum` describes the middle of the averaging window. Any remaining
        // pitch error turns its phase between then and our sound arriving, and
        // a changing pitch means the delay covers more cycles than it does now.
        val delay = delayBlocks * blockSeconds
        val lead = (WINDOW / 2 + (1 - STEADY_GAIN) / STEADY_GAIN) * blockSeconds + delay
        val turned = hum * Phasor.polar(1.0, (t + 1) * PI * (2 * pitchError * lead + pitchRate * delay * delay))
        val sync = Phasor.polar(1.0, Math.toRadians(syncDegrees[t]))
        val wanted = turned * sync * -1.0 / (correction[t] * response(t))
        limited[t] = wanted.abs > MAX_OUTPUT
        return if (limited[t]) wanted * (MAX_OUTPUT / wanted.abs) else wanted
    }

    /** What the path measurement says the mic heard from us over the window. */
    private fun ownSound(t: Int): Phasor {
        // Everything except the whole blocks of delay, which are looked up instead.
        val hz = (t + 1) * pitchHz
        val gain = response(t) * Phasor.polar(1.0, 2 * PI * hz * delayBlocks * blockSeconds)
        return gain * average(played[t], delayBlocks) { i ->
            // Our tone left with the phase of back then, not the phase of now.
            Phasor.polar(1.0, (t + 1) * (phases[(i - delayBlocks + history) % history] - phases[i]))
        }
    }

    private inline fun average(values: Array<Phasor>, delay: Int, turn: (Int) -> Phasor): Phasor {
        var re = 0.0
        var im = 0.0
        for (k in 0 until WINDOW) {
            val i = (blocks - 1 - k + 2 * history) % history
            val v = values[(i - delay + history) % history] * turn(i)
            re += window[k] * v.re
            im += window[k] * v.im
        }
        return Phasor(re / windowSum, im / windowSum)
    }

    private fun response(t: Int): Phasor {
        path.responseAt((t + 1) * pitchHz, responseBuffer)
        val r = Phasor(responseBuffer[0], responseBuffer[1])
        // Never divide by almost nothing where the speaker can't be heard.
        val floor = 0.03 * path.peakGain
        return if (r.abs < floor) r * (floor / maxOf(r.abs, 1e-12)) else r
    }

    private val responseBuffer = DoubleArray(2)

    /** Pitch error in Hz of the lower tone, from how fast the hum's phase turns. */
    private fun pitchError(): Double {
        var weighted = 0.0
        var weights = 1e-30
        for (t in 0 until TONES) {
            // A probe only wobbles the phase around its true value, so it averages out.
            val turn = hums[t][LAG] * hums[t][0].conjugate
            // The overtone turns twice as fast, so it pins the pitch down better.
            val weight = turn.abs * (t + 1) * (t + 1)
            weighted += weight * turn.angle / (2 * PI * (t + 1) * LAG * blockSeconds)
            weights += weight
        }
        return weighted / weights
    }

    private val tried = BooleanArray(TONES)

    private fun startProbe(tone: Int) {
        probed = tone
        usable[tone] = false
        fit.clear()
        probeLevel = maxOf(PROBE_SHARE * level[tone] / response(tone).abs, MIN_PROBE).coerceAtMost(MAX_OUTPUT / 2)
        enter(State.PROBING)
    }

    private var probeLevel = 0.0

    private fun probeSound(t: Int): Phasor {
        if (seconds() > PROBE_SECONDS - delayBlocks * blockSeconds) return Phasor.ZERO
        return Phasor.polar(probeLevel, 2 * PI * PROBE_OFFSET_HZ * seconds())
    }

    private fun probe() {
        val t = probed
        fit.add(ours = ownSound(t), heard = average(heard[t], 0) { ONE }, seconds = seconds())
        if (seconds() < PROBE_SECONDS) return
        val measured = fit.gain()
        // Unusable if the mic barely hears us, or hears something else entirely.
        usable[t] = measured.abs in 0.2..5.0 && measured.abs > PROBE_MARGIN * fit.background()
        if (usable[t]) correction[t] = measured
        strengths[t] = 0.7
        bestRatio[t] = 1.0
        worseBlocks = 0
        steady[t] = Phasor.ZERO
        tried[t] = true
        val next = tried.indexOf(false)
        if (next >= 0) startProbe(next) else enter(State.CANCELLING)
    }

    /** Compares what the mic hears at the probe's own pitch with what we played. */
    private class ProbeFit {
        private var atProbe = Phasor.ZERO
        private var atMirror = Phasor.ZERO
        private var power = 1e-30

        fun clear() {
            atProbe = Phasor.ZERO
            atMirror = Phasor.ZERO
            power = 1e-30
        }

        fun add(ours: Phasor, heard: Phasor, seconds: Double) {
            // Fading the sum in and out keeps the hum itself from leaking in.
            val w = 1 - cos(2 * PI * seconds / PROBE_SECONDS)
            val mirror = ours * Phasor.polar(1.0, -4 * PI * PROBE_OFFSET_HZ * seconds)
            atProbe += heard * ours.conjugate * w
            atMirror += heard * mirror.conjugate * w
            power += w * ours.abs * ours.abs
        }

        fun gain() = atProbe * (1 / power)

        /** The same measurement just as far below the hum, where we play nothing. */
        fun background() = atMirror.abs / power
    }

    private fun seconds() = blocksInState * blockSeconds

    private fun enter(next: State) {
        state = next
        blocksInState = 0
    }

    companion object {
        const val TONES = 2
        const val MAX_OUTPUT = 0.15

        private const val BLOCK = 480
        private const val WINDOW = 30
        private const val LAG = 10
        // A tracking loop with a natural frequency of 2 rad/s: tuned on a real
        // drive. Faster follows noise, slower falls behind when speed changes.
        private const val PITCH_GAIN = 0.036
        private const val RATE_GAIN = 0.0004
        private const val RATE_LEAK = 0.998 // forget a trend within 5 s
        private const val MAX_RATE = 5.0
        private const val STEADY_GAIN = 0.5
        private const val SLOW_GAIN = 0.01
        private const val LISTEN_SECONDS = 2.0
        private const val SETTLE_SECONDS = 3.0
        private const val RETRY_SECONDS = 10.0
        private const val LOST_STEADINESS = 0.15
        private const val LOST_SECONDS = 2.0
        private const val MIN_STRENGTH = 0.1
        private const val WORSE = 1.6
        private const val WORSE_SECONDS = 4.0
        private const val PROBE_SECONDS = 3.2
        private const val PROBE_OFFSET_HZ = 4.0
        private const val PROBE_MARGIN = 2.5
        private const val PROBE_SHARE = 0.35 // of the hum's level
        private const val LEVEL_RISE = 1.012 // 10 dB per second
        private const val LEVEL_FALL = 0.1
        private const val MIN_PROBE = 0.01
        private val ONE = Phasor(1.0, 0.0)
    }
}

data class Phasor(val re: Double, val im: Double) {
    val abs get() = hypot(re, im)
    val angle get() = atan2(im, re)
    val conjugate get() = Phasor(re, -im)

    operator fun plus(o: Phasor) = Phasor(re + o.re, im + o.im)
    operator fun minus(o: Phasor) = Phasor(re - o.re, im - o.im)
    operator fun times(k: Double) = Phasor(re * k, im * k)
    operator fun times(o: Phasor) = Phasor(re * o.re - im * o.im, re * o.im + im * o.re)
    operator fun div(o: Phasor): Phasor {
        val d = maxOf(o.re * o.re + o.im * o.im, 1e-30)
        return Phasor((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d)
    }

    companion object {
        val ZERO = Phasor(0.0, 0.0)
        fun polar(r: Double, angle: Double) = Phasor(r * cos(angle), r * sin(angle))
    }
}

/**
 * Looks for a tone and its overtone in one-second snapshots. Checks one pitch
 * per block of samples so it never holds up the audio thread.
 */
internal class HumSearch(sampleRateHz: Int) {
    private val decimation = (sampleRateHz / 3000.0).roundToInt().coerceAtLeast(1)
    private val rate = sampleRateHz.toDouble() / decimation
    private val snapshot = FloatArray(rate.toInt())
    private var pitches = emptyList<Double>()
    private var lower = DoubleArray(0)
    private var upper = DoubleArray(0)
    private var filled = 0
    private var checked = 0
    private var sum = 0f
    private var n = 0

    /** Returns the pitch once a hum clearly stands out within [band]. */
    fun add(sample: Float, band: HumBand): Double? {
        sum += sample
        if (++n % decimation != 0) return null
        val value = sum / decimation
        sum = 0f
        if (filled < snapshot.size) {
            snapshot[filled++] = value
            if (filled == snapshot.size) {
                pitches = generateSequence(band.minHz) { it + 0.25 }.takeWhile { it <= band.maxHz }.toList()
                lower = DoubleArray(pitches.size)
                upper = DoubleArray(pitches.size)
                checked = 0
            }
            return null
        }
        if (n % (decimation * 32) != 0) return null
        lower[checked] = power(pitches[checked])
        upper[checked] = power(2 * pitches[checked])
        if (++checked < pitches.size) return null
        filled = 0
        val lowerTypical = maxOf(lower.sorted()[lower.size / 2], 1e-20)
        val upperTypical = maxOf(upper.sorted()[upper.size / 2], 1e-20)
        val best = pitches.indices.maxByOrNull { lower[it] / lowerTypical + upper[it] / upperTypical }!!
        val prominence = lower[best] / lowerTypical + upper[best] / upperTypical
        return if (prominence > PROMINENCE) pitches[best] else null
    }

    private fun power(hz: Double): Double {
        var re = 0.0
        var im = 0.0
        for (i in snapshot.indices) {
            val w = 1 - cos(2 * PI * i / snapshot.size)
            re += w * snapshot[i] * cos(2 * PI * hz * i / rate)
            im += w * snapshot[i] * sin(2 * PI * hz * i / rate)
        }
        return re * re + im * im
    }

    private companion object {
        /** Power ratio over a typical nearby pitch: about 16 dB. */
        const val PROMINENCE = 40.0
    }
}
