package hu.ourplace.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class TransportTest {
    private val car = TransportState(TransportMode.CAR, null, 0)
    private fun run(start: TransportState, kmh: Double, walking: Boolean?, seconds: Int): TransportMode {
        var s = start
        for (i in 0..seconds) s = updateTransport(s, kmh / 3.6, 600_000L + i * 1000L, walking = walking)
        return s.mode
    }
    @Test fun slowDrivingAfterLongStopStaysCar() {
        assertEquals(TransportMode.CAR, run(car, 11.0, false, 300))
        assertEquals(TransportMode.CAR, run(car, 11.0, true, 300))     // rázós út: téves lépés sem váltja le
        assertEquals(TransportMode.CAR, run(car, 20.0, false, 300))
        assertEquals(TransportMode.CAR, run(car, 5.0, false, 300))
    }
    @Test fun walkingAwayFromCarSwitches() {
        assertEquals(TransportMode.WALK, run(car, 5.0, true, 20))
        assertEquals(TransportMode.CAR, run(car, 5.0, true, 10))
        assertEquals(TransportMode.WALK, run(car, 5.0, null, 70))
    }
}
