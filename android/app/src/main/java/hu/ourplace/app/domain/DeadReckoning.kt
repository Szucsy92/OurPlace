// ══════════════════════════════════════════════════════════════════════════════
// DeadReckoning.kt — Előrejelzés (dead reckoning) a ritkább, mégis akadásmentes élő mozgáshoz
//
// A küldő és a fogadó UGYANAZT az előrejelzést számolja az utolsó elküldött helyzetből (hely + sebesség + irány):
//   • a fogadó ennek megfelelően mozgatja tovább a jelölőt két csomag között, és érkezéskor simán korrigál;
//   • a küldő csak akkor küld újat, ha a valóság eltér ettől (hely, irány, sebesség), vagy legfeljebb 5 mp-enként.
// Egyenes úton, állandó sebességnél így kb. 5 mp-enként elég egy csomag; kanyarban, fékezésnél azonnal jön.
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Ennyi sebesség (m/s, kb. 3,6 km/h) alatt nem jósolunk (a GPS-irány ilyenkor megbízhatatlan). */
const val PREDICT_MIN_SPEED_MS = 1.0
/** Legfeljebb ennyi ideig jósol tovább egy csomag után (ha nem jön újabb, a jelölő megáll, nem fut el). */
const val PREDICT_MAX_AGE_MS = 6000L
/** A fogadó jelölő ennyi ms-os időállandóval simul a jósolt ponthoz (korrekció és elinduló/megálló mozgás). */
const val PREDICT_EASE_MS = 200.0
/** Ennyinél nagyobb eltérésnél a jelölő nem csúszik, hanem odaugrik (hosszú kimaradás után). */
const val PREDICT_SNAP_M = 150.0

const val LIVE_SEND_MIN_MS = 1000L
const val LIVE_SEND_MAX_MS = 5000L
const val LIVE_POS_ERR_M = 5.0
const val LIVE_HEADING_ERR_DEG = 15.0
const val LIVE_SPEED_ERR = 0.2

/** A `from` helyről `speedMs` sebességgel, `headingDeg` irányban (északtól, órajárás szerint) `ageMs` idő alatt elért hely. */
fun predictPosition(from: LatLng, speedMs: Double?, headingDeg: Double?, ageMs: Long): LatLng {
    if (speedMs == null || headingDeg == null || !speedMs.isFinite() || !headingDeg.isFinite() ||
        speedMs < PREDICT_MIN_SPEED_MS || ageMs <= 0) return from
    val dist = speedMs * min(ageMs, PREDICT_MAX_AGE_MS) / 1000.0
    val br = Math.toRadians(headingDeg)
    val dLat = dist * cos(br) / 111_320.0
    val dLng = dist * sin(br) / (111_320.0 * max(0.01, cos(Math.toRadians(from.lat))))
    return LatLng(from.lat + dLat, from.lng + dLng)
}

/**
 * Élő módban (pontos, mozgás közben) kell-e most helyzetet küldeni? Az utolsó elküldött üzenetből a fogadó ugyanazt jósolja, mint mi;
 * küldünk, ha a valóság 5 m-nél jobban eltér, az irány 15°-nál többet fordult, a sebesség 20%-nál (min. 1 m/s) többet változott,
 * vagy 5 mp óta nem küldtünk. Gyakrabban, mint 1 mp-enként soha.
 */
fun shouldSendLive(now: Long, lastSentAt: Long, last: LocationMessage?, lat: Double, lng: Double, speed: Double?, heading: Double?): Boolean {
    if (last == null) return true
    val since = now - lastSentAt
    if (since >= LIVE_SEND_MAX_MS) return true
    if (since < LIVE_SEND_MIN_MS) return false
    val predicted = predictPosition(LatLng(last.lat, last.lng), last.speed, last.heading, since)
    if (distanceMeters(predicted, LatLng(lat, lng)) > LIVE_POS_ERR_M) return true
    val v0 = last.speed ?: 0.0; val v1 = speed ?: 0.0
    if (abs(v1 - v0) > max(1.0, LIVE_SPEED_ERR * v0)) return true
    if (v0 >= PREDICT_MIN_SPEED_MS && v1 >= PREDICT_MIN_SPEED_MS && last.heading != null && heading != null &&
        headingDiff(heading, last.heading) > LIVE_HEADING_ERR_DEG) return true
    return false
}
