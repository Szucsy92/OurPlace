// ══════════════════════════════════════════════════════════════════════════════
// DeadReckoning.kt — Előrejelzés (dead reckoning) a ritkább, mégis akadásmentes élő mozgáshoz
//
// A küldő és a fogadó UGYANAZT az előrejelzést számolja az utolsó elküldött helyzetből (hely + sebesség + irány):
//   • a fogadó ennek megfelelően mozgatja tovább a jelölőt két csomag között, és érkezéskor simán korrigál;
//   • a küldő csak akkor küld újat, ha a valóság eltér ettől (hely, irány, sebesség), vagy legfeljebb 5 mp-enként.
// Egyenes úton, állandó sebességnél így kb. 5 mp-enként elég egy csomag; kanyarban, fékezésnél azonnal jön.
// Navigáció közben mindkét fél a megosztott útvonalon (PeerNav.line) jósol, így a kanyar sem igényel külön csomagot.
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Ennyi sebesség (m/s, kb. 3,6 km/h) alatt nem jósolunk (a GPS-irány ilyenkor megbízhatatlan). */
const val PREDICT_MIN_SPEED_MS = 1.0
/** Legfeljebb ennyi ideig jósol tovább egy csomag után (ha nem jön újabb, a jelölő megáll, nem fut el). */
const val PREDICT_MAX_AGE_MS = 6000L
/** Ennyinél nagyobb eltérésnél a jelölő nem csúszik, hanem odaugrik (hosszú kimaradás után). */
const val PREDICT_SNAP_M = 150.0

/**
 * A saját jelölő átugorjon-e az új pontra ([distM] m-re van), vagy odacsússzon. Csúszás csak folyamatos haladásnál való: hosszú
 * kimaradás (több mint 10 mp két pont között) vagy a haladással nem magyarázható távolság (162 km/h fölött) után nem kell végigvinni a városon.
 * [waking]: épp most ébredt a helymeghatározás (nyitás), a pontok még a régi hely és a valóság között ugrálhatnak: ilyenkor sincs hosszú csúszás.
 */
fun markerJumps(distM: Double, prevT: Long?, t: Long, waking: Boolean): Boolean {
    if (distM <= PREDICT_SNAP_M) return false
    if (waking) return true
    val gap = t - (prevT ?: return true)
    return gap > 10_000 || distM > PREDICT_SNAP_M + 45.0 * gap.coerceAtLeast(0) / 1000.0
}

const val LIVE_SEND_MIN_MS = 800L          // 1 mp-es GPS mellett a kis időzítési ingadozás se hagyjon ki fixet
const val LIVE_SEND_MAX_MS = 5000L
const val LIVE_POS_ERR_M = 5.0
const val LIVE_HEADING_ERR_DEG = 15.0
/** Szabad vezetésnél (TURN_MIN_SPEED_MS felett) érzékenyebb küszöbök, hogy a kanyart ne vágja le. */
const val LIVE_TURN_POS_ERR_M = 3.0
const val LIVE_TURN_HEADING_ERR_DEG = 7.0
const val TURN_MIN_SPEED_MS = 3.0            // ez alatt a GPS-irány zajos
/** Útvonal-követő előrejelzés: ennyin belül, legfeljebb ennyi irányeltéréssel tekintjük az útvonalon haladónak. */
private const val LINE_OFF_M = 25.0
private const val LINE_HEADING_DEG = 60.0
const val LIVE_SPEED_ERR = 0.2

/**
 * Előrejelzés a navigációs útvonalon: a `from` pont vetületétől `dist` méterrel előre, a kanyarokat követve
 * (a GPS oldaleltérése megmarad). null, ha a pont nincs az útvonalon vagy nem arra halad.
 */
private fun alongLine(line: List<LatLng>, from: LatLng, heading: Double, dist: Double): LatLng? {
    var best = -1; var bestOff = LINE_OFF_M; var bestT = 0.0
    val kx = 111_320.0 * max(0.01, cos(Math.toRadians(from.lat)))
    for (i in 0 until line.size - 1) {
        val (off, t) = segDist(from, line[i], line[i + 1])
        if (off > bestOff) continue
        val bearing = Math.toDegrees(atan2((line[i + 1].lng - line[i].lng) * kx, (line[i + 1].lat - line[i].lat) * 111_320.0))
        if (headingDiff(bearing, heading) > LINE_HEADING_DEG) continue
        best = i; bestOff = off; bestT = t
    }
    if (best < 0) return null
    /** Pont a vonal i-edik szakaszán (t: 0..1). */
    fun at(i: Int, t: Double) = LatLng(line[i].lat + (line[i + 1].lat - line[i].lat) * t, line[i].lng + (line[i + 1].lng - line[i].lng) * t)
    val start = at(best, bestT)
    var i = best; var t = bestT; var left = dist
    while (true) {
        val len = distanceMeters(line[i], line[i + 1])
        val rest = len * (1 - t)
        if (left <= rest || i == line.size - 2) { t = if (len > 0) min(1.0, t + left / len) else 1.0; break }
        left -= rest; i++; t = 0.0
    }
    val end = at(i, t)
    return LatLng(from.lat + end.lat - start.lat, from.lng + end.lng - start.lng)
}

/** A `from` helyről `speedMs` sebességgel, `headingDeg` irányban (északtól, órajárás szerint) `ageMs` idő alatt elért hely. */
fun predictPosition(from: LatLng, speedMs: Double?, headingDeg: Double?, ageMs: Long, line: List<LatLng> = emptyList()): LatLng {
    if (speedMs == null || headingDeg == null || !speedMs.isFinite() || !headingDeg.isFinite() ||
        speedMs < PREDICT_MIN_SPEED_MS || ageMs <= 0) return from
    val dist = speedMs * min(ageMs, PREDICT_MAX_AGE_MS) / 1000.0
    alongLine(line, from, headingDeg, dist)?.let { return it }
    val br = Math.toRadians(headingDeg)
    val dLat = dist * cos(br) / 111_320.0
    val dLng = dist * sin(br) / (111_320.0 * max(0.01, cos(Math.toRadians(from.lat))))
    return LatLng(from.lat + dLat, from.lng + dLng)
}

/**
 * Élő módban (pontos, mozgás közben) kell-e most helyzetet küldeni? Az utolsó elküldött üzenetből a fogadó ugyanazt jósolja, mint mi;
 * küldünk, ha a valóság 3–5 m-nél jobban eltér, az irány (útvonalon kívül) 7–15°-nál többet fordult, a sebesség 20%-nál (min. 1 m/s) többet változott,
 * vagy 5 mp óta nem küldtünk. Gyakrabban, mint 0,8 mp-enként soha.
 */
fun shouldSendLive(now: Long, lastSentAt: Long, last: LocationMessage?, lat: Double, lng: Double, speed: Double?, heading: Double?,
                   line: List<LatLng> = emptyList()): Boolean {
    if (last == null) return true
    val since = now - lastSentAt
    if (since >= LIVE_SEND_MAX_MS) return true
    if (since < LIVE_SEND_MIN_MS) return false
    val from = LatLng(last.lat, last.lng)
    // Útvonalon haladva a fogadó a kanyart is követi: csak a helyeltérés számít, az irányváltás önmagában nem
    val onLine = last.speed != null && last.heading != null && last.speed >= PREDICT_MIN_SPEED_MS &&
        alongLine(line, from, last.heading, 0.0) != null
    val turning = !onLine && (last.speed ?: 0.0) >= TURN_MIN_SPEED_MS
    val predicted = predictPosition(from, last.speed, last.heading, since, line)
    if (distanceMeters(predicted, LatLng(lat, lng)) > (if (turning) LIVE_TURN_POS_ERR_M else LIVE_POS_ERR_M)) return true
    val v0 = last.speed ?: 0.0; val v1 = speed ?: 0.0
    if (abs(v1 - v0) > max(1.0, LIVE_SPEED_ERR * v0)) return true
    if (!onLine && v0 >= PREDICT_MIN_SPEED_MS && v1 >= PREDICT_MIN_SPEED_MS && last.heading != null && heading != null &&
        headingDiff(heading, last.heading) > (if (turning) LIVE_TURN_HEADING_ERR_DEG else LIVE_HEADING_ERR_DEG)) return true
    return false
}

// ───────── Vizuális simítás a fogadónál (csomagot és GPS-t nem igényel) ─────────
private const val BLEND_TAU_MS = 350.0        // a hiba kb. 1 mp alatt olvad be
private const val BLEND_MAX_SLOWDOWN = 0.6    // túlfutásnál legfeljebb ennyit lassít: nem tolat vissza
private const val LATE_MAX_MS = 3000L
private const val OFFSET_RESET_MS = 5000L     // ekkora ugrás: a küldő órája változott, újrakezdjük

/**
 * Mennyit késett egy csomag a leggyorsabban érkezettekhez képest. A két telefon óraeltérése a minimumban kiesik.
 * `rx`: érkezés a fogadó monoton óráján, `measured`: mérés a küldő óráján.
 */
class Lateness {
    private var offset: Long? = null
    /** A küldés–fogadás közti órakülönbség becslése (a mért idő igazításához). */
    fun of(rx: Long, measured: Long): Long {
        val raw = rx - measured
        val o = offset
        val next = if (o == null || raw < o || raw - o > OFFSET_RESET_MS) raw else o + min(raw - o, 10L)   // lassú óracsúszás követése
        offset = next
        return (raw - next).coerceIn(0L, LATE_MAX_MS)
    }
}

/**
 * A jelölő és a jósolt pont különbsége (észak, kelet; méter) egy képkockányi `dtMs` után. A jelölő a jósolt sebességgel
 * halad tovább, csak ez a maradék fogy el; ha előreszaladt, lassít, de nem megy hátra.
 */
fun fadeOffset(north: Double, east: Double, headingDeg: Double?, speedMs: Double?, dtMs: Double): Pair<Double, Double> {
    val k = kotlin.math.exp(-dtMs / BLEND_TAU_MS)
    if (headingDeg == null || speedMs == null || speedMs < PREDICT_MIN_SPEED_MS) return north * k to east * k
    val c = cos(Math.toRadians(headingDeg)); val sn = sin(Math.toRadians(headingDeg))
    val along = north * c + east * sn; val cross = -north * sn + east * c
    var a = along * k
    if (along > 0) a = max(a, along - BLEND_MAX_SLOWDOWN * speedMs * dtMs / 1000.0)
    val x = cross * k
    return (a * c - x * sn) to (a * sn + x * c)
}
