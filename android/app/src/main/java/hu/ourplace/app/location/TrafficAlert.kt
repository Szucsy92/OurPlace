// ══════════════════════════════════════════════════════════════════════════════
// TrafficAlert.kt — Forgalmi figyelmeztetés navigáció közben
//
// Az előttünk lévő 60 km forgalmi eseményeit 5 percenként frissíti (TomTom, tartaléknak Útinform). Az egymáshoz közeli
// eseményeket egy szakasznak veszi (groupIncidents), és szakaszonként egyszer szól: távolról (kb. 3 perc menetidőnyire,
// 2–8 km); a súlyos szakasznál (dugó, baleset, lezárás) közelről is (kb. 45 mp-nyire). Ugyanazt nem ismétli: a már
// bemondott szakaszt a helye alapján ismeri fel (akkor is, ha a forrás vagy az azonosító közben változott, vagy
// újratervezés volt). Ha egy bemondott szakasz érdemben változik (késés ±5 perc, hossz ±1 km, súlyosabb lett), egyszer
// frissít; ha megszűnt, azt is elmondja. Két forgalmi bemondás között legalább 45 mp telik el (a közeli figyelmeztetés kivétel).
//
// Részei:
//   • Told – egy bemondott szakasz nyilvántartása
//   • TrafficAlert – frissítés, illesztés, bemondás, frissítés / megszűnés jelzése
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import hu.ourplace.app.data.TrafficConfig
import hu.ourplace.app.data.fetchTraffic
import hu.ourplace.app.data.routeBoxes
import hu.ourplace.app.domain.*
import kotlinx.coroutines.*
import kotlin.math.abs

/** Frissítés gyakorisága navigáció közben. */
private const val REFRESH_MS = 5 * 60_000L
/** Sikertelen letöltés után ennyi idő múlva próbáljuk újra. */
private const val RETRY_MS = 2 * 60_000L
/** Ennyi utat nézünk előre (m). */
private const val AHEAD_M = 60_000.0
/** Az ismert szakasznál ennyivel (m) előbb kezdődő vagy később végződő is ugyanaz: a forrásváltás, az újratervezés és a már részben elhagyott szakasz maradéka sem mondatja be újra. */
private const val SAME_M = 1500.0
/** Két forgalmi bemondás között legalább ennyi idő (a közeli figyelmeztetés kivétel). */
private const val GAP_MS = 45_000L
/** Ugyanarról a szakaszról legfeljebb ilyen gyakran frissítünk. */
private const val UPDATE_GAP_MS = 5 * 60_000L
/** Frissítést / megszűnést csak ennyin belüli szakaszról mondunk (m): a távoliak a távoli jelzésnél úgyis friss adattal jönnek. */
private const val UPDATE_RANGE_M = 30_000.0

/** Bemondási szintek: 0 = ismert, még nem mondtuk; 1 = távoli jelzés megvolt; 2 = közeli jelzés megvolt. */
private const val KNOWN = 0; private const val FAR = 1; private const val NEAR = 2

// ───────── Nyilvántartás ─────────
/**
 * Egy ismert szakasz: hol kezdődik és végződik ([at], [end]), mit mondtunk róla legutóbb (fajta-sorrend, késés, hossz),
 * mikor frissítettünk, és szóltunk-e már róla bármikor ([said]: ettől kezdve frissítjük, és a megszűnését is jelezzük).
 */
private class Told(var at: LatLng, var end: LatLng, var level: Int, var rank: Int, var delayS: Int, var lenM: Double, var word: String,
                   var updAt: Long = 0L, var said: Boolean = false) {
    private var forRoute: NavRoute? = null
    private var a = Double.NaN; private var b = Double.NaN

    /** A szakasz helye az útvonal mentén (m-tól m-ig), útvonalanként egyszer számolva; null, ha nem esik az útvonalra. */
    fun span(r: NavRoute): ClosedFloatingPointRange<Double>? {
        if (forRoute !== r) {
            forRoute = r
            val s = locateOnRoute(r, at, null); val e = locateOnRoute(r, end, null)
            if (s.off > 100 || e.off > 100) { a = Double.NaN; b = Double.NaN } else { a = minOf(s.along, e.along); b = maxOf(s.along, e.along) }
        }
        return if (a.isNaN()) null else a..b
    }

    /** A szakasz kiterjedése változott: újraszámolás a következő [span]-nál. */
    fun moved(r: NavRoute, g: RouteIncident) { at = routePointAt(r, g.from); end = routePointAt(r, g.to); forRoute = null }
}

// ───────── Figyelés ─────────
/**
 * Forgalmi figyelés navigáció közben. [config]: a források (null = kikapcsolva / nincs forrás);
 * [announce]: bemondás (hang) és felirat (sáv); [fetched]: frissítés után az előttünk lévő események (elkerülő, színezés).
 */
class TrafficAlert(private val scope: CoroutineScope, private val config: () -> TrafficConfig?, private val announce: (speech: String, cue: String) -> Unit,
                   /** Minden sikeres frissítés után: az előttünk lévő események (az elkerülő mérlegeléséhez és a színezéshez). */
                   private val fetched: (NavRoute, Double, List<RouteIncident>) -> Unit = { _, _, _ -> }) {
    private var route: NavRoute? = null
    /** Az előttünk lévő szakaszok (összevonva). */
    private var groups: List<RouteIncident> = emptyList()
    private var job: Job? = null
    private var nextFetchAt = 0L
    private var fetchedTo = 0.0
    private val told = ArrayList<Told>()
    private var lastSayAt = 0L
    /** A távoli jelzés sugara a legutóbbi sebességgel (m). */
    private var farNow = 2000.0

    /** Alaphelyzet (navigáció vége). */
    fun reset() { job?.cancel(); job = null; route = null; groups = emptyList(); nextFetchAt = 0; fetchedTo = 0.0; told.clear(); lastSayAt = 0L }

    /** Indulás a tervezőben már lekérdezett eseményekkel: ezeket már hallottuk (összefoglalóban), most nem kérdezünk újra. */
    fun seed(r: NavRoute, known: List<RouteIncident>) {
        route = r; groups = groupIncidents(known); fetchedTo = AHEAD_M; nextFetchAt = System.currentTimeMillis() + REFRESH_MS
        groups.forEach { record(r, it) }
    }

    /** A szakaszt fedő ismert szakasz (a helye alapján), ha van. */
    private fun match(r: NavRoute, g: RouteIncident): Told? =
        told.firstOrNull { t -> t.span(r)?.let { s -> g.from <= s.endInclusive + SAME_M && g.to >= s.start - SAME_M } == true }

    /** A szakasz nyilvántartása (helye alapján: ha már ismert, azt adja vissza). */
    private fun record(r: NavRoute, g: RouteIncident): Told =
        match(r, g) ?: Told(routePointAt(r, g.from), routePointAt(r, g.to), KNOWN, g.ev.kind.rank, g.ev.delayS, g.to - g.from, g.ev.kind.word).also { told.add(it) }

    /** Bemondás (a felirat a sávba), az utolsó bemondás idejével. */
    private fun say(speech: String, cue: String) { lastSayAt = System.currentTimeMillis(); announce(speech, cue) }

    /** Haladás az útvonalon: frissítés, ha esedékes, és az előttünk lévő szakaszok jelzése a távolság szerint. */
    fun update(r: NavRoute, along: Double, speedMs: Double) {
        val now = System.currentTimeMillis()
        if (r !== route) { job?.cancel(); route = r; groups = emptyList(); nextFetchAt = 0; fetchedTo = 0.0 }
        if (job?.isActive != true && (now >= nextFetchAt || along + AHEAD_M / 3 > fetchedTo)) fetch(r, along)
        groups = groups.filter { it.to > along - 100 }
        val far = (speedMs * 180).coerceIn(2000.0, 8000.0).also { farNow = it }
        val near = (speedMs * 45).coerceIn(400.0, 1500.0)
        for (g in groups) {
            val d = g.from - along
            if (d > far) break
            val t = record(r, g)
            val severe = jamLevel(g.ev) == 2
            when {
                // Közelről csak a súlyos szakaszról, és ez nem vár a szünetre (időben kell)
                severe && d <= near && t.level < NEAR -> { t.level = NEAR; t.said = true; say(incidentPhrase(g, d, along), incidentCue(g, d)); return }
                t.level < FAR && now - lastSayAt >= GAP_MS -> {
                    t.level = FAR; t.said = true; t.rank = g.ev.kind.rank; t.delayS = g.ev.delayS; t.lenM = g.to - g.from; t.word = g.ev.kind.word; t.updAt = now
                    say(incidentPhrase(g, d, along), incidentCue(g, d)); return
                }
            }
        }
    }

    /**
     * Az előttünk lévő szakasz eseményeinek letöltése. Az új súlyos szakaszról (a távoli jelzésen túl) rögtön szól; a már
     * bemondott szakasz érdemi változásáról frissít; a megszűnt (bemondott) szakaszról is szól.
     */
    private fun fetch(r: NavRoute, along: Double) {
        val cfg = config() ?: run { nextFetchAt = System.currentTimeMillis() + REFRESH_MS; return }
        val to = along + AHEAD_M
        job = scope.launch {
            try {
                val res = fetchTraffic(cfg, routeBoxes(r, along, to))
                val found = withContext(Dispatchers.Default) { incidentsOnRoute(r, res.events) }.filter { it.to > along }
                if (route !== r) return@launch
                val fresh = groupIncidents(found)
                groups = fresh; fetchedTo = to; nextFetchAt = System.currentTimeMillis() + REFRESH_MS
                fetched(r, along, found)
                val now = System.currentTimeMillis()
                val seen = HashSet<Told>()
                var spoke = false
                for (g in fresh) {
                    val d = g.from - along
                    val known = match(r, g)
                    val t = known ?: record(r, g)
                    seen.add(t)
                    if (spoke) continue
                    if (known == null) {
                        // Új súlyos szakasz messze előttünk: rögtön szólunk (a távoli és a közeli jelzés ettől még jön, időben)
                        if (jamLevel(g.ev) == 2 && d > farNow && now - lastSayAt >= GAP_MS) {
                            t.said = true; t.updAt = now; spoke = true
                            say("Új forgalmi esemény. " + incidentPhrase(g, d), incidentCue(g, d))
                        }
                        continue
                    }
                    // Bemondott szakasz érdemi változása: egyszer frissítünk (nem ismételjük ugyanazt). Ha most nem fér bele
                    // (épp szóltunk, vagy még messze van), az eltérés megmarad, és a következő frissítésnél mondjuk.
                    val changed = abs(g.ev.delayS - t.delayS) >= 300 || abs((g.to - g.from) - t.lenM) >= 1000 || g.ev.kind.rank < t.rank
                    val tell = t.said && changed && d in 0.0..UPDATE_RANGE_M && now - t.updAt >= UPDATE_GAP_MS && now - lastSayAt >= GAP_MS
                    if (tell) { spoke = true; say("Frissítés: " + incidentPhrase(g, d).replaceFirstChar { it.lowercase() }, incidentCue(g, d)) }
                    if (!t.said || tell) { t.rank = g.ev.kind.rank; t.delayS = g.ev.delayS; t.lenM = g.to - g.from; t.word = g.ev.kind.word; if (tell) t.updAt = now }
                    // A még előttünk kezdődő szakasz kiterjedése követi a forrást (a részben elhagyottét nem csonkítjuk)
                    if (g.from > along) t.moved(r, g)
                }
                // Megszűnt: bemondott, még előttünk lévő szakasz, ami már nincs a forrásban
                val gone = told.filter { it !in seen && it.said && it.span(r)?.let { s -> s.start - along in 200.0..UPDATE_RANGE_M } == true }
                // (egyszerre egyet mondunk; a többi, és ha most nem fért bele, a következő frissítésnél jön)
                gone.firstOrNull()?.takeIf { !spoke && now - lastSayAt >= GAP_MS }?.let {
                    say("A jelzett ${it.word} megszűnt.", "${it.word.replaceFirstChar { c -> c.uppercase() }} megszűnt"); told.remove(it)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                nextFetchAt = System.currentTimeMillis() + RETRY_MS
            }
        }
    }
}
