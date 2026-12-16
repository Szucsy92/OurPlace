// ══════════════════════════════════════════════════════════════════════════════
// RailAlert.kt — Vasúti átjáró figyelmeztetés navigáció közben
//
// Navigáció közben az útvonalat keresztező szintbeli vasúti átjárók figyelése: 200 m-nél jelzés (egyszer átjárónként).
//
// Részei:
//   • RailAlert – átjárók letöltése az útvonalhoz, távolság-figyelés, jelzés
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import hu.ourplace.app.data.fetchRailCrossings
import hu.ourplace.app.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

const val RAIL_NEAR_M = 200.0
private const val RAIL_OFF_M = 25.0

/** Letöltött vasúti átjárók gyorsítótára (ugyanúgy, mint a mérőké). */
internal object RailNodes {
    private val lock = Mutex()
    private var area: DoubleArray? = null
    private var nodes: List<LatLng> = emptyList()
    /** Átjárók egy területen (gyorsítótárazva, egyszerre egy letöltés). */
    suspend fun forBox(s: Double, w: Double, n: Double, e: Double): List<LatLng> = lock.withLock {
        val a = area
        if (a == null || s < a[0] || w < a[1] || n > a[2] || e > a[3]) { nodes = fetchRailCrossings(s, w, n, e); area = doubleArrayOf(s, w, n, e) }
        nodes
    }
}

/** Csak közeli jelzés van (200 m), 1 km-es előzetes nincs. Hálózat nélkül nem szól. */
class RailAlert(private val scope: CoroutineScope, private val onNear: () -> Unit) {
    private var route: NavRoute? = null
    private var onRoute: List<RouteCamera> = emptyList()
    private var job: Job? = null
    private var retryAt = 0L
    private val warned = HashSet<LatLng>()

    /** Alaphelyzet (navigáció vége). */
    fun reset() { job?.cancel(); route = null; onRoute = emptyList(); retryAt = 0; warned.clear() }

    /** Haladás az útvonalon: a következő átjáró távolsága, jelzés. */
    fun update(r: NavRoute, along: Double) {
        if (r !== route) { job?.cancel(); route = r; onRoute = emptyList(); retryAt = 0; load(r) }
        else if (retryAt > 0 && System.currentTimeMillis() > retryAt) { retryAt = 0; load(r) }
        val c = onRoute.firstOrNull { it.along - along > 0 } ?: return
        if (c.along - along <= RAIL_NEAR_M && warned.add(c.at)) onNear()
    }

    /** Az útvonalat keresztező átjárók betöltése. */
    private fun load(r: NavRoute) {
        val s = r.points.minOf { it.lat } - .01; val w = r.points.minOf { it.lng } - .01
        val n = r.points.maxOf { it.lat } + .01; val e = r.points.maxOf { it.lng } + .01
        job = scope.launch {
            try {
                val nodes = RailNodes.forBox(s, w, n, e)
                onRoute = withContext(Dispatchers.Default) {
                    val out = ArrayList<RouteCamera>()
                    nodes.map { it to locateOnRoute(r, it, null) }.filter { (_, sn) -> sn.off <= RAIL_OFF_M }
                        .sortedBy { (_, sn) -> sn.along }
                        .forEach { (p, sn) -> if (out.isEmpty() || sn.along - out.last().along > 60.0) out.add(RouteCamera(p, sn.along)) }
                    out
                }
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                retryAt = System.currentTimeMillis() + 60_000
            }
        }
    }
}
