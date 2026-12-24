package com.example.carnc.hum

import com.example.carnc.hum.DriveLog.Doing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DriveLogTest {
    private fun status(low: Double?, high: Double?) =
        HumCanceller.Status(HumCanceller.State.CANCELLING, 200.0, listOf(low, high))

    @Test fun ignoresParkedTime() {
        val log = DriveLog()
        log.add(5.0, null, Doing.CANCELLING, status(-10.0, -10.0))
        log.add(5.0, 0.0, Doing.CANCELLING, status(-10.0, -10.0))
        assertNull(log.summary())
    }

    @Test fun averagesOverTime() {
        val log = DriveLog()
        log.add(1.0, 30.0, Doing.TOO_SLOW, null)
        log.add(3.0, 80.0, Doing.CANCELLING, status(-8.0, null))
        log.add(1.0, 80.0, Doing.CANCELLING, status(-4.0, null))
        log.addDropout()
        val s = log.summary()!!
        assertEquals(5.0, s.totalSeconds, 1e-9)
        assertEquals(4.0, s.seconds.getValue(Doing.CANCELLING), 1e-9)
        assertEquals(-7.0, s.changeDb[0]!!, 1e-9)
        assertNull(s.changeDb[1])
        assertEquals(2.5, s.hzPerMph!!, 1e-9)
        assertEquals(1, s.dropouts)
    }
}
