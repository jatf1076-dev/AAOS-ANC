package com.example.carnc.mictest

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Measures how loud single frequencies are in a recording. */
object ToneMeter {
    private const val FLOOR = 1e-7

    /** Amplitude of [hz] in dB relative to full scale (a full-scale sine is 0). */
    fun levelDb(samples: FloatArray, from: Int, until: Int, hz: Double, sampleRateHz: Int): Double {
        val n = until - from
        var re = 0.0
        var im = 0.0
        var windowSum = 0.0
        for (i in 0 until n) {
            // A Hann window keeps a loud tone from leaking into nearby frequencies.
            val w = 0.5 - 0.5 * cos(2 * PI * i / n)
            val angle = 2 * PI * hz * i / sampleRateHz
            re += w * samples[from + i] * cos(angle)
            im += w * samples[from + i] * sin(angle)
            windowSum += w
        }
        return toDb(2 * sqrt(re * re + im * im) / max(windowSum, 1.0))
    }

    /** How far [hz] stands out, in dB, above the loudest of a few frequencies either side of it. */
    fun prominenceDb(samples: FloatArray, from: Int, until: Int, hz: Double, sampleRateHz: Int): Double {
        val around = listOf(0.85, 0.9, 1.1, 1.15).maxOf {
            levelDb(samples, from, until, hz * it, sampleRateHz)
        }
        return levelDb(samples, from, until, hz, sampleRateHz) - around
    }

    fun rmsDb(samples: FloatArray, from: Int, until: Int): Double {
        var sum = 0.0
        for (i in from until until) sum += samples[i] * samples[i]
        return toDb(sqrt(sum / max(until - from, 1)))
    }

    private fun toDb(amplitude: Double) = 20 * log10(max(amplitude, FLOOR))
}
