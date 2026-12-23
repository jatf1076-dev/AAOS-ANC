package com.example.carnc.anc

/**
 * Where the current engine speed comes from, in RPM.
 *
 * [EngineOrderCanceller] only needs a number that tracks crankshaft speed
 * closely and often (ideally every audio buffer); it doesn't care where
 * that number originates.
 */
interface EngineRpmSource {
    /** Most recent known engine speed, in RPM. Safe to call from the audio thread. */
    fun currentRpm(): Double

    /** Called once before the audio engine starts pulling samples. */
    fun start() {}

    /** Called once after the audio engine stops. */
    fun stop() {}
}

/**
 * An RPM source you drive by hand -- from a SeekBar, a test script, or a
 * fixed value. Useful for trying the canceller out on a phone, tablet, or
 * emulator with no vehicle bus to read from.
 */
class SimulatedRpmSource(initialRpm: Double = 800.0) : EngineRpmSource {

    @Volatile
    private var rpm = initialRpm

    fun setRpm(value: Double) {
        rpm = value.coerceIn(0.0, 8000.0)
    }

    override fun currentRpm(): Double = rpm
}
