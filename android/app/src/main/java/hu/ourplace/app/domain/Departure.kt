// ══════════════════════════════════════════════════════════════════════════════
// Departure.kt — Elindulás felismerése (tiszta logika)
//
// Állásból való elindulás felismerése: legalább 90 mp megállás után két, a megállóhelytől távoli (és mozgó) pont.
// A megosztó saját telefonja futtatja (SharingEngine.stayEvent), és csak egy „elindult” jelzést küld a társaknak.
//
// Részei:
//   • Stay – a megállóhely (horgony, mióta, álló-e, hány távoli pont jött)
//   • departureStep – egy pont feldolgozása: új állapot + elindult-e
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.max

private const val STAY_RADIUS_M = 50.0     // ezen belül „a hely körül” mozog
private const val STILL_AFTER_MS = 90_000L // ennyi ideig egy helyben: álló
private const val ACC_K = 2.0              // a sugár legalább ennyiszerese a mért pontatlanságnak (beltéri GPS-ugrás ne számítson)
private const val GO_SPEED = 0.8           // m/s: ettől a küldő sebessége „halad”
private const val CLEAR_FAR_K = 3.0        // ennyiszeres sugárnál sebességadat nélkül is egyértelmű az elmozdulás

/** A megállóhely állapota. */
data class Stay(val anchor: LatLng, val since: Long, val still: Boolean = false, val hits: Int = 0)

/**
 * A következő állapot, és hogy most indult-e el. [stillAfterMs]: ennyi állás után számít megállásnak (autóban hosszabb: a piros
 * lámpa, a dugó nem megállás – lásd SharingEngine.stayEvent). Két egymást követő távoli mérés kell (egyetlen GPS-ugrás nem számít), és a küldő
 * saját szűrőjének is mozgást kell mondania ([stoppedSince] == null, és [speed] ≥ [GO_SPEED] vagy egyértelműen nagy távolság).
 * Ha a küldő a távoli ponton „áll” ([stoppedSince] != null), az nem indulás, hanem GPS-ugrás / áthelyeződés: új horgony, nincs jelzés.
 */
fun departureStep(s: Stay?, p: LatLng, t: Long, acc: Double?, stoppedSince: Long? = null, speed: Double? = null,
                  stillAfterMs: Long = STILL_AFTER_MS): Pair<Stay, Boolean> {
    if (s == null) return Stay(p, t) to false
    if ((acc ?: 0.0) > 100.0) return s to false                              // túl pontatlan mérés
    val radius = max(STAY_RADIUS_M, (acc ?: 0.0) * ACC_K)
    val dist = distanceMeters(s.anchor, p)
    if (dist <= radius) return s.copy(still = s.still || t - s.since >= stillAfterMs, hits = 0) to false
    if (!s.still) return Stay(p, t) to false                                 // eddig is mozgott
    if (stoppedSince != null) return Stay(p, t) to false                     // a küldő a távoli ponton is állónak mondja magát: ugrás, nem indulás
    val going = (speed ?: 0.0) >= GO_SPEED || dist >= CLEAR_FAR_K * radius
    if (!going) return s.copy(hits = 0) to false                             // „mozgásban” de sebesség nélkül és közel: még nem bizonyított
    return if (s.hits >= 1) Stay(p, t) to true else s.copy(hits = 1) to false
}
