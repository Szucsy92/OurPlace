package hu.ourplace.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeadReckoningTest {
    private val start = LatLng(47.0, 19.0)
    private fun msg(speed: Double, heading: Double) = LocationMessage(start.lat, start.lng, 0L, 5.0, speed, heading)

    @Test fun predictsAlongHeading() {
        val east = predictPosition(start, 20.0, 90.0, 2000)          // 20 m/s keletre 2 mp: 40 m
        assertEquals(40.0, distanceMeters(start, east), 0.5); assertTrue(east.lng > start.lng); assertEquals(start.lat, east.lat, 1e-6)
        val north = predictPosition(start, 10.0, 0.0, 3000)
        assertEquals(30.0, distanceMeters(start, north), 0.5); assertTrue(north.lat > start.lat)
    }
    @Test fun noPredictionWhenSlowOrUnknown() {
        assertEquals(start, predictPosition(start, 0.5, 90.0, 2000))
        assertEquals(start, predictPosition(start, 20.0, null, 2000))
        assertEquals(start, predictPosition(start, null, 90.0, 2000))
        assertEquals(start, predictPosition(start, 20.0, 90.0, 0))
    }
    @Test fun predictionHorizonIsCapped() {
        val a = predictPosition(start, 20.0, 90.0, PREDICT_MAX_AGE_MS)
        val b = predictPosition(start, 20.0, 90.0, 60_000)
        assertEquals(a.lng, b.lng, 1e-12)
    }
    @Test fun straightConstantSpeedSendsOnlyEveryFiveSeconds() {
        val last = msg(20.0, 90.0); var sent = 0; var lastAt = 0L; var cur = last
        for (sec in 1..30) {
            val now = sec * 1000L
            val real = LatLng(start.lat, start.lng + 20.0 * sec / (111_320.0 * Math.cos(Math.toRadians(start.lat))))   // állandó 20 m/s-mal keletre, az előrejelzés szerint
            if (shouldSendLive(now, lastAt, cur, real.lat, real.lng, 20.0, 90.0)) { sent++; lastAt = now; cur = LocationMessage(real.lat, real.lng, now, 5.0, 20.0, 90.0) }
        }
        assertTrue("várt ~6 csomag 30 mp alatt, lett $sent", sent in 5..6)
    }
    @Test fun neverFasterThanOnePerSecond() {
        val last = msg(20.0, 90.0)
        assertFalse(shouldSendLive(500, 0, last, start.lat + 0.001, start.lng, 20.0, 90.0))   // nagy eltérés is csak 1 mp után
        assertTrue(shouldSendLive(1000, 0, last, start.lat + 0.001, start.lng, 20.0, 90.0))
    }
    @Test fun turnBrakingAndDeviationSendImmediately() {
        val last = msg(20.0, 90.0); val on = predictPosition(start, 20.0, 90.0, 1000)
        assertFalse(shouldSendLive(1000, 0, last, on.lat, on.lng, 20.0, 92.0))                // kis zaj: nem küld
        assertTrue(shouldSendLive(1000, 0, last, on.lat, on.lng, 20.0, 120.0))                // kanyar
        assertTrue(shouldSendLive(1000, 0, last, on.lat, on.lng, 12.0, 90.0))                 // fékezés
        assertTrue(shouldSendLive(1000, 0, last, on.lat + 0.0001, on.lng, 20.0, 90.0))        // ~11 m oldalirányú eltérés
        assertTrue(shouldSendLive(1000, 0, null, on.lat, on.lng, 20.0, 90.0))                 // még nem küldtünk
    }
    @Test fun startFromStandstillSendsAtOnce() {
        val last = msg(0.0, 90.0)
        assertTrue(shouldSendLive(1000, 0, last, start.lat, start.lng, 5.0, 90.0))
    }
}
