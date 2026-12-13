// Cameras.kt — Fix sebességmérők az útvonalon (tiszta logika)
package hu.ourplace.app.domain

const val CAMERA_FAR_M = 1000.0     // első jelzés
const val CAMERA_NEAR_M = 200.0     // hangjelzés + „Kamera van az úton”
private const val CAMERA_OFF_M = 35.0

/** Egy mérő az útvonalon: helye és távolsága az útvonal elejétől. */
data class RouteCamera(val at: LatLng, val along: Double)

/** Az útvonalra eső mérők sorrendben (a 100 m-en belüli ismétlődések, pl. sávonkénti pontok, egyszer). */
fun camerasOnRoute(r: NavRoute, all: List<LatLng>): List<RouteCamera> {
    val out = ArrayList<RouteCamera>()
    all.map { it to locateOnRoute(r, it, null) }.filter { it.second.off <= CAMERA_OFF_M }.sortedBy { it.second.along }
        .forEach { (p, s) -> if (out.isEmpty() || s.along - out.last().along > 100.0) out.add(RouteCamera(p, s.along)) }
    return out
}
