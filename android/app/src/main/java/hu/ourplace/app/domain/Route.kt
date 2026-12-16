// ══════════════════════════════════════════════════════════════════════════════
// Route.kt — Út a „Találjanak el hozzám” funkcióhoz
//
// Légvonal vagy úthálózati gyalogút a jelzést küldő személyhez, és mikor kell az utat újra lekérni.
//
// Részei:
//   • RouteInfo / airRoute
//   • parseMeetFlag
//   • shouldRefetchRoute
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

/** Út a „Találjanak el hozzám” funkcióhoz: légvonal (road = false) vagy gyalogút az úthálózaton (road = true). */
data class RouteInfo(val forId: String, val coords: List<LatLng>, val meters: Double, val road: Boolean)

/** Légvonalas „útvonal” (ha nincs tervezett). */
fun airRoute(forId: String, from: LatLng, to: LatLng) = RouteInfo(forId, listOf(from, to), distanceMeters(from, to), false)

/** A „találjanak el” jelzés: csak pontosan logikai érték érvényes (a többi eldobódik). */
fun parseMeetFlag(d: Any?): Boolean? = d as? Boolean

/** Az úthálózati útvonalat csak akkor kérjük újra, ha valamelyik végpont érdemben elmozdult és eltelt néhány másodperc. */
fun shouldRefetchRoute(prevFrom: LatLng?, prevTo: LatLng?, from: LatLng, to: LatLng, lastFetchAt: Long, now: Long, minMoveM: Double = 50.0, minGapMs: Long = 20_000): Boolean {
    if (prevFrom == null || prevTo == null) return true
    if (now - lastFetchAt < minGapMs) return false
    return distanceMeters(prevFrom, from) >= minMoveM || distanceMeters(prevTo, to) >= minMoveM
}
