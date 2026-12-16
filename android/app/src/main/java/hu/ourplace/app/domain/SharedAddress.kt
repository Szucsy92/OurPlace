// ══════════════════════════════════════════════════════════════════════════════
// SharedAddress.kt — Közös címpont az egymás mellett álló készülékeknek
//
// Részei:
//   • AddressSpot – egy személy helye és hogy áll-e
//   • sharedAddressPoint() – a lekérdezendő pont és a csoport tagjai
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

const val SHARED_ADDRESS_M = 20.0

/** Címkérés helye (személy, pont, áll-e). */
data class AddressSpot(val id: String, val at: LatLng, val stopped: Boolean)
/** Közös címpont (egymás melletti személyek). */
data class AddressPoint(val at: LatLng, val members: Set<String>)

/** Álló, egymástól 20 m-en belüli személyek (láncban is) közös pontot kapnak: a csoport átlagát.
 *  Az átlag nem függ attól, melyik telefon számolja, így mindkét készülék ugyanazt kérdezi le. */
fun sharedAddressPoint(id: String, spots: List<AddressSpot>): AddressPoint? {
    val me = spots.firstOrNull { it.id == id } ?: return null
    val group = mutableListOf(me)
    if (me.stopped) {
        val rest = spots.filter { it.stopped && it.id != id }.toMutableList()
        var i = 0
        while (i < group.size) {
            val near = rest.filter { distanceMeters(group[i].at, it.at) <= SHARED_ADDRESS_M }
            group.addAll(near); rest.removeAll(near); i++
        }
    }
    val sorted = group.sortedWith(compareBy({ it.at.lat }, { it.at.lng }))
    return AddressPoint(LatLng(sorted.sumOf { it.at.lat } / sorted.size, sorted.sumOf { it.at.lng } / sorted.size),
        group.map { it.id }.toSet())
}
