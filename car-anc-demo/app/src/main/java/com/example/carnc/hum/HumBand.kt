package com.example.carnc.hum

/** The range of pitches, in Hz, in which to look for the lower tone of the hum. */
data class HumBand(val minHz: Double, val maxHz: Double) {
    companion object {
        /** For a test tone while parked, or when the car doesn't share its speed. */
        val PARKED = HumBand(185.0, 216.0)

        /** Measured in one 2027 Chevrolet Bolt between 73 and 80 mph on its display. */
        const val HZ_PER_MPH = 2.613

        /** Below this the hum was never measured, and is too low for small speakers. */
        const val MIN_MPH = 45.0
        private const val PARKED_MPH = 3.0
        private const val TOLERANCE = 0.035

        /** Returns null when the car is moving too slowly to cancel anything. */
        fun forSpeed(mph: Double?): HumBand? {
            if (mph == null || mph < PARKED_MPH) return PARKED
            if (mph < MIN_MPH) return null
            val hz = mph * HZ_PER_MPH
            return HumBand(hz * (1 - TOLERANCE), hz * (1 + TOLERANCE))
        }
    }
}
