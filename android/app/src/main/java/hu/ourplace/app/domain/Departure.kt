// Departure.kt — Követett személy elindulása álló helyzetből (tiszta logika)
package hu.ourplace.app.domain

import kotlin.math.max

private const val STAY_RADIUS_M = 50.0     // ezen belül „a hely körül” mozog
private const val STILL_AFTER_MS = 90_000L // ennyi ideig egy helyben: álló

data class Stay(val anchor: LatLng, val since: Long, val still: Boolean = false, val hits: Int = 0)

/** A következő állapot, és hogy most indult-e el. Két egymást követő távoli mérés kell (egyetlen GPS-ugrás nem számít). */
fun departureStep(s: Stay?, p: LatLng, t: Long, acc: Double?): Pair<Stay, Boolean> {
    if (s == null) return Stay(p, t) to false
    if ((acc ?: 0.0) > 100.0) return s to false                              // túl pontatlan mérés
    val radius = max(STAY_RADIUS_M, (acc ?: 0.0) * 1.5)
    if (distanceMeters(s.anchor, p) <= radius) return s.copy(still = s.still || t - s.since >= STILL_AFTER_MS, hits = 0) to false
    if (!s.still) return Stay(p, t) to false                                 // eddig is mozgott
    return if (s.hits >= 1) Stay(p, t) to true else s.copy(hits = 1) to false
}
