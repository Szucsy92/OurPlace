// ══════════════════════════════════════════════════════════════════════════════
// PlaceStay.kt — Mióta vagyunk egy mentett helyen (a lakáson belüli séta nem indítja újra)
//
// Részei:
//   • PlaceVisit – a megjelenített / küldött adat
//   • PlaceStay, updatePlaceStay() – érkezés és indulás követése
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Ennyi időn át kell folyamatosan kint lenni, hogy indulásnak számítson (GPS-ugrás ne nullázzon). */
const val PLACE_LEAVE_MS = 5 * 60_000L
/** Ennél rövidebb bent tartózkodás (pl. elhaladás) nem jelenik meg. */
const val PLACE_MIN_MS = 2 * 60_000L
const val PLACE_MARGIN_M = 10.0

/** Saját helyen tartózkodás a felületnek: hely neve, mióta, mikor ment el. */
data class PlaceVisit(val name: String, val since: Long, val left: Long? = null)
/** Saját helyen tartózkodás állapota. */
data class PlaceStay(val placeId: String, val name: String, val since: Long, val lastInside: Long, val left: Long? = null) {
    /** Megjelenítendő-e (legalább pár perce ott van). */
    fun visit(): PlaceVisit? = if (lastInside - since < PLACE_MIN_MS) null else PlaceVisit(name, since, left)
}

/** A tartózkodás frissítése egy ponttal (Wi-Fi vagy távolság alapján). */
fun updatePlaceStay(prev: PlaceStay?, places: List<Place>, p: LatLng, wifiPlaceId: String?, now: Long): PlaceStay? {
    /** Bent van-e a helyen. */
    fun inside(pl: Place) = pl.id == wifiPlaceId || pl.spots.any { distanceMeters(p, LatLng(it.lat, it.lng)) <= pl.radius + PLACE_MARGIN_M }
    val own = places.firstOrNull { it.id == prev?.placeId }
    if (prev != null && own != null && inside(own)) {
        return if (prev.left == null || now - prev.left < PLACE_LEAVE_MS) prev.copy(name = own.name, lastInside = now, left = null)
        else PlaceStay(own.id, own.name, now, now)
    }
    val gone = prev == null || prev.left != null || now - prev.lastInside >= PLACE_LEAVE_MS
    if (gone) places.firstOrNull { inside(it) }?.let { return PlaceStay(it.id, it.name, now, now) }
    if (prev == null) return null
    return if (prev.left == null && gone) prev.copy(left = prev.lastInside) else prev
}
