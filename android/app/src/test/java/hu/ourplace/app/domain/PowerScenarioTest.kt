package hu.ourplace.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Energia-forgatókönyvek: ki néz, mozgunk-e, kapcsolva van-e a képernyő → GPS-ütem, küldési ütem, mód. */
class PowerScenarioTest {
    private fun ctx(visible: Boolean = false, sharing: Boolean = true, watched: Boolean = false, calm: Boolean = false, nav: Boolean = false) =
        PowerContext(visible, sharing, watched, calm, nav)
    private fun gps(c: PowerContext) = desiredGpsIntervalMs(c)
    private fun send(c: PowerContext, still: Boolean) = publishEveryMs(precise(c), c.visible, still)

    @Test fun screenOnIsLive() {
        val c = ctx(visible = true)
        assertEquals(1000L, gps(c)); assertEquals(1000L, send(c, false)); assertEquals(PowerState.LIVE, powerStateOf(c, gps(c), false))
    }
    @Test fun nobodyWatchesStillGpsPaused() {
        val c = ctx(calm = true)
        assertEquals(PAUSED_GPS_MS, gps(c)); assertEquals(60_000L, send(c, true)); assertEquals(PowerState.PAUSED, powerStateOf(c, gps(c), false))
    }
    @Test fun nobodyWatchesMovingIsEco() {
        val c = ctx()
        assertEquals(10_000L, gps(c)); assertEquals(10_000L, send(c, false)); assertEquals(PowerState.ECO, powerStateOf(c, gps(c), false))
    }
    @Test fun watchedMovingScreenOff() {
        val c = ctx(watched = true)
        assertEquals(1000L, gps(c)); assertEquals(2000L, send(c, false)); assertEquals(PowerState.LIVE, powerStateOf(c, gps(c), false))
    }
    @Test fun watchedStill() {
        val c = ctx(watched = true, calm = true)
        assertEquals(3000L, gps(c)); assertEquals(4000L, send(c, true))
    }
    @Test fun navigatingScreenOff() {
        val c = ctx(nav = true)
        assertEquals(1000L, gps(c)); assertEquals(2000L, send(c, false)); assertTrue(precise(c))
    }
    @Test fun notSharingInBackgroundIsOff() {
        assertEquals(PowerState.OFF, powerStateOf(ctx(sharing = false), 5000L, false))
    }
    @Test fun hourlyMessageCounts() {
        assertEquals(60L, 3_600_000L / send(ctx(calm = true), true))          // áll, senki sem néz
        assertEquals(360L, 3_600_000L / send(ctx(), false))                  // mozog, senki sem néz
        assertEquals(1800L, 3_600_000L / send(ctx(watched = true), false))   // néznek, képernyő ki
    }
    @Test fun deepSleepRules() {
        val m = 60_000L
        assertFalse(deepSleepAllowed(9 * m, false, true, 80, false))      // még nem telt le 10 perc
        assertTrue(deepSleepAllowed(10 * m, false, true, 80, false))      // kapcsoló be
        assertFalse(deepSleepAllowed(10 * m, false, false, 80, false))    // kapcsoló ki, az akku sok
        assertTrue(deepSleepAllowed(10 * m, false, false, 30, false))     // 30% alatt töltés nélkül magától
        assertFalse(deepSleepAllowed(10 * m, false, false, 30, true))     // töltés közben nem
        assertFalse(deepSleepAllowed(10 * m, true, true, 80, false))      // pontos módban soha
    }
    @Test fun pulseIntervalAdaptsToRecentViewers() {
        assertEquals(DEEP_SLEEP_PULSE_RECENT_MS, deepSleepPulseMs(5 * 60_000L))      // 5 perce néztek: sűrűn
        assertEquals(DEEP_SLEEP_PULSE_MS, deepSleepPulseMs(45 * 60_000L))            // 45 perce: ritkábban
        assertEquals(DEEP_SLEEP_PULSE_MS, deepSleepPulseMs(-1L))                     // még nem nézte senki
    }
    @Test fun lightCheckAwakeShareStaysBelowOldPulse() {
        val oldShare = 25_000.0 / (5 * 60_000.0)                                       // régi: 25 mp / 5 perc
        val idleShare = DEEP_SLEEP_CHECK_MS.toDouble() / DEEP_SLEEP_PULSE_MS
        assertTrue(idleShare < oldShare)
        assertTrue(DEEP_SLEEP_PULSE_MS < 5 * 60_000L)                                 // és gyorsabb is
    }
    @Test fun wakeLockFollowsDeepSleep() {
        assertTrue(wakeLockHeld(ctx(), false)); assertFalse(wakeLockHeld(ctx(), true)); assertFalse(wakeLockHeld(ctx(sharing = false), false))
    }
    @Test fun statsAccumulateAndCapGaps() {
        val s = PowerStats()
        s.tick(0, PowerState.ECO, true, true, false, 90)
        s.tick(3_000, PowerState.ECO, true, true, false, 90)
        s.tick(6_000, PowerState.PAUSED, false, true, false, 89)
        s.tick(106_000, PowerState.DEEP, false, false, false, 88)      // 100 mp-es kimaradás: 10 mp számít, 90 mp „nem mért”
        assertEquals(3_000L, s.msIn(PowerState.ECO)); assertEquals(3_000L, s.msIn(PowerState.PAUSED)); assertEquals(10_000L, s.msIn(PowerState.DEEP))
        assertEquals(90_000L, s.gapMs); assertEquals(3_000L, s.gpsMs); assertEquals(6_000L, s.wakeMs)
        assertEquals(90, s.batteryFrom!!); assertEquals(88, s.batteryTo!!)
    }
    @Test fun statsRoundTripAndReport() {
        val s = PowerStats(); s.tick(0, PowerState.LIVE, true, true, true, 50); s.tick(5_000, PowerState.LIVE, true, true, true, 49); s.onSent()
        val r = PowerStats(); r.restore(s.toMap())
        assertEquals(s.toMap(), r.toMap())
        val text = powerReportText(mapOf("2026-12-13" to r.toMap()))
        assertTrue(text.contains("2026-12-13")); assertTrue(text.contains("Küldött helyüzenet: 1")); assertTrue(text.contains("Akku: 50% → 49%"))
    }
}
