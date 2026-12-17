// ══════════════════════════════════════════════════════════════════════════════
// TrafficAlert.kt — Forgalmi figyelmeztetés navigáció közben
//
// Az előttünk lévő 60 km forgalmi eseményeit 5 percenként frissíti (TomTom, tartaléknak Útinform), és időben szól:
// az újonnan felbukkanó eseményről azonnal, majd minden eseménynél távolról (kb. 3 perc menetidőnyire, 2–8 km) és
// közelről (kb. 45 mp-nyire, 400 m – 1,5 km). Ha egy eseményhez figyelmeztetés nélkül érünk (pl. épp akkor keletkezett),
// benne is szól. Újratervezés után ugyanarról az eseményről nem szól újra ugyanazon a szinten.
//
// Részei:
//   • TrafficAlert – frissítés, illesztés, bemondási szintek
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import hu.ourplace.app.data.TrafficConfig
import hu.ourplace.app.data.fetchTraffic
import hu.ourplace.app.data.routeBoxes
import hu.ourplace.app.domain.*
import kotlinx.coroutines.*

/** Frissítés gyakorisága navigáció közben. */
private const val REFRESH_MS = 5 * 60_000L
/** Sikertelen letöltés után ennyi idő múlva próbáljuk újra. */
private const val RETRY_MS = 2 * 60_000L
/** Ennyi utat nézünk előre (m). */
private const val AHEAD_M = 60_000.0
/** Egy frissítés után legfeljebb ennyi új eseményt mondunk be azonnal (a többi a távoli jelzésnél jön). */
private const val NEW_PER_FETCH = 2

/** Bemondási szintek eseményenként: 1 = ismert / bejelentve, 2 = távoli jelzés megvolt, 3 = közeli jelzés megvolt. */
private const val KNOWN = 1; private const val FAR = 2; private const val NEAR = 3

/**
 * Forgalmi figyelés navigáció közben. [config]: a források (null = kikapcsolva / nincs forrás);
 * [announce]: bemondás (hang) és felirat (sáv) egy eseményről; [fetched]: frissítés után az események (elkerülő keresése).
 */
class TrafficAlert(private val scope: CoroutineScope, private val config: () -> TrafficConfig?, private val announce: (speech: String, cue: String) -> Unit,
                   /** Minden sikeres frissítés után: az előttünk lévő események (az elkerülő mérlegeléséhez). */
                   private val fetched: (NavRoute, Double, List<RouteIncident>) -> Unit = { _, _, _ -> }) {
    private var route: NavRoute? = null
    private var list: List<RouteIncident> = emptyList()
    private var job: Job? = null
    private var nextFetchAt = 0L
    private var fetchedTo = 0.0
    private val stage = HashMap<String, Int>()
    /** A távoli jelzés sugara a legutóbbi sebességgel (m): ennél közelebbi új eseményről az update() szól. */
    private var farNow = 2000.0

    /** Alaphelyzet (navigáció vége). */
    fun reset() { job?.cancel(); job = null; route = null; list = emptyList(); nextFetchAt = 0; fetchedTo = 0.0; stage.clear() }

    /** Indulás a tervezőben már lekérdezett eseményekkel: ezeket már hallottuk (nem „újak”), és most nem kérdezünk újra. */
    fun seed(r: NavRoute, known: List<RouteIncident>) {
        route = r; list = known; fetchedTo = AHEAD_M; nextFetchAt = System.currentTimeMillis() + REFRESH_MS
        known.forEach { stage[it.ev.id] = KNOWN }
    }

    /** Haladás az útvonalon: frissítés, ha esedékes, és a soron következő esemény jelzése a távolság szerint. */
    fun update(r: NavRoute, along: Double, speedMs: Double) {
        val now = System.currentTimeMillis()
        if (r !== route) { job?.cancel(); route = r; list = emptyList(); nextFetchAt = 0; fetchedTo = 0.0 }
        if (job?.isActive != true && (now >= nextFetchAt || along + AHEAD_M / 3 > fetchedTo)) fetch(r, along)
        list = list.filter { it.to > along - 100 }
        val ri = list.firstOrNull { it.to > along } ?: return
        val d = ri.from - along
        val s = stage[ri.ev.id] ?: 0
        val far = (speedMs * 180).coerceIn(2000.0, 8000.0).also { farNow = it }
        val near = (speedMs * 45).coerceIn(400.0, 1500.0)
        when {
            d <= near && s < NEAR -> { stage[ri.ev.id] = NEAR; announce(incidentPhrase(ri, d, along), incidentCue(ri, d)) }
            d <= far && s < FAR -> { stage[ri.ev.id] = FAR; announce(incidentPhrase(ri, d), incidentCue(ri, d)) }
        }
    }

    /** Az előttünk lévő szakasz eseményeinek letöltése; az újonnan felbukkanókról (legfeljebb kettőről) azonnal szól. */
    private fun fetch(r: NavRoute, along: Double) {
        val cfg = config() ?: run { nextFetchAt = System.currentTimeMillis() + REFRESH_MS; return }
        val to = along + AHEAD_M
        job = scope.launch {
            try {
                val res = fetchTraffic(cfg, routeBoxes(r, along, to))
                val found = withContext(Dispatchers.Default) { incidentsOnRoute(r, res.events) }.filter { it.to > along }
                if (route !== r) return@launch
                list = found; fetchedTo = to; nextFetchAt = System.currentTimeMillis() + REFRESH_MS
                fetched(r, along, found)
                var told = 0
                for (ri in found) {
                    if (stage.containsKey(ri.ev.id)) continue
                    stage[ri.ev.id] = KNOWN
                    val d = ri.from - along
                    // A távoli jelzés sugarán belüli eseményről az update() úgyis azonnal szól
                    if (d > farNow && told < NEW_PER_FETCH) { told++; announce("Új forgalmi esemény. " + incidentPhrase(ri, d), incidentCue(ri, d)) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                nextFetchAt = System.currentTimeMillis() + RETRY_MS
            }
        }
    }
}
