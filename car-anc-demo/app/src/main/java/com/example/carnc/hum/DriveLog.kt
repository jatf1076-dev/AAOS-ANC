package com.example.carnc.hum

/**
 * Adds up what happened while the car was moving, because its screen is
 * covered then. Kept in memory only, and holds totals rather than a history.
 */
class DriveLog {
    enum class Doing { TOO_SLOW, SEARCHING, CANCELLING, PAUSED, MIC_BLOCKED, OTHER }

    /** Average change is in dB at the mic, or null if a tone was never cancelled. */
    data class Summary(
        val seconds: Map<Doing, Double>,
        val changeDb: List<Double?>,
        val hzPerMph: Double?,
        val dropouts: Int
    ) {
        val totalSeconds: Double get() = seconds.values.sum()
    }

    private val seconds = DoubleArray(Doing.values().size)
    private val sum = DoubleArray(HumCanceller.TONES)
    private val sumSeconds = DoubleArray(HumCanceller.TONES)
    private var ratioSum = 0.0
    private var ratioSeconds = 0.0
    private var dropouts = 0

    @Synchronized fun add(elapsed: Double, mph: Double?, doing: Doing, hum: HumCanceller.Status?) {
        if (mph == null || mph < MOVING_MPH) return
        seconds[doing.ordinal] += elapsed
        if (doing != Doing.CANCELLING || hum == null) return
        hum.changeDb.forEachIndexed { t, db ->
            if (db != null) {
                sum[t] += db * elapsed
                sumSeconds[t] += elapsed
            }
        }
        ratioSum += hum.pitchHz / mph * elapsed
        ratioSeconds += elapsed
    }

    @Synchronized fun addDropout() {
        dropouts++
    }

    /** Null until the car has moved. */
    @Synchronized fun summary(): Summary? {
        if (seconds.sum() == 0.0) return null
        return Summary(
            Doing.values().associateWith { seconds[it.ordinal] },
            sum.indices.map { if (sumSeconds[it] > 0) sum[it] / sumSeconds[it] else null },
            if (ratioSeconds > 0) ratioSum / ratioSeconds else null,
            dropouts
        )
    }

    private companion object {
        const val MOVING_MPH = 3.0
    }
}
