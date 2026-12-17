// ══════════════════════════════════════════════════════════════════════════════
// Traffic.kt — Forgalmi események az útvonalon (tiszta logika, hálózat nélkül)
//
// A forrástól (TomTom, Útinform) független esemény-modell, az események illesztése az útvonalra (csak a mi
// menetirányunkba eső, az útvonalon fekvő események számítanak), és a magyar nyelvű bemondások / feliratok.
//
// Részei:
//   • TKind, TrafficEvent – az esemény (fajta, út, késés, hossz, alakzat)
//   • RouteIncident, incidentsOnRoute – illesztés az útvonalra (irány, eltérés)
//   • incidentPhrase, trafficSummary, trafficLine – bemondás és felirat
//   • impactS, detourGain, avoidPolygon – elkerülő: időveszteség, megéri-e, kizáró sokszög
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import kotlin.math.roundToInt

// ───────── Esemény ─────────
/** Az esemény fajtája (a bemondás és az ikon ebből adódik). */
enum class TKind(val word: String) {
    ACCIDENT("baleset"), JAM("torlódás"), LANE_CLOSED("sávlezárás"), ROAD_CLOSED("útlezárás"), WORKS("útépítés"),
    BROKEN("lerobbant jármű"), DANGER("veszélyes útszakasz"), FOG("köd"), ICE("csúszós út"), RAIN("erős eső"),
    WIND("erős szél"), FLOOD("elöntött út"), OTHER("forgalmi esemény");

    /** Súlyos-e (mindig bemondjuk, és a sorrendben előre kerül). */
    val severe get() = this == ACCIDENT || this == ROAD_CLOSED || this == JAM
}

/**
 * Egy forgalmi esemény a forrásból. [points]: az érintett szakasz a haladási irány szerint (egy pont, ha pontszerű);
 * [delayS]: becsült késés (0, ha ismeretlen); [lengthM]: az érintett szakasz hossza (0, ha ismeretlen); [road]: útszám
 * (pl. „M5”), ha van; [source]: „TomTom” vagy „Útinform”.
 */
data class TrafficEvent(
    val id: String, val kind: TKind, val points: List<LatLng>, val delayS: Int = 0, val lengthM: Int = 0,
    val road: String? = null, val source: String = "",
)

// ───────── Illesztés az útvonalra ─────────
/** Az esemény az útvonalon: [from]–[to] az útvonal elejétől mért távolság (m). */
data class RouteIncident(val ev: TrafficEvent, val from: Double, val to: Double)

/** Ennyire lehet az esemény pontja az útvonaltól (m): az autópálya két pályája ~25–40 m-re van egymástól. */
const val TRAFFIC_OFF_M = 30.0

/**
 * Az útvonalra eső események, az útvonal mentén sorba rendezve. Csak az számít, ami a mi menetirányunkban fekszik:
 * a vonalas esemény pontjainak legalább kétharmada az útvonalon van (≤ [TRAFFIC_OFF_M]), és a kezdete előrébb
 * van a végénél (a szemközti pálya eseménye fordított irányú, kiesik). A pontszerű eseménynél csak a távolság számít.
 */
fun incidentsOnRoute(r: NavRoute, events: List<TrafficEvent>): List<RouteIncident> {
    if (r.points.size < 2) return emptyList()
    val out = ArrayList<RouteIncident>()
    for (e in events) {
        if (e.points.isEmpty()) continue
        val pts = thin(e.points, 12)
        val snaps = pts.map { locateOnRoute(r, it, null) }
        val on = snaps.filter { it.off <= TRAFFIC_OFF_M }
        if (pts.size == 1) { if (on.isNotEmpty()) out.add(RouteIncident(e, on[0].along, on[0].along)); continue }
        if (on.size * 3 < pts.size * 2) continue
        val first = on.first().along; val last = on.last().along
        if (last < first - 20.0) continue                      // a szemközti irány eseménye
        out.add(RouteIncident(e, minOf(first, last), maxOf(first, last)))
    }
    return out.sortedBy { it.from }.distinctBy { it.ev.id }
}

/** Legfeljebb [n] pont egyenletes ritkítással (az első és az utolsó mindig marad). */
private fun thin(p: List<LatLng>, n: Int): List<LatLng> =
    if (p.size <= n) p else (0 until n).map { p[(it.toDouble() * (p.size - 1) / (n - 1)).roundToInt()] }

// ───────── Szövegek ─────────
/** „körülbelül 12 perc késés” – null, ha nincs érdemi késés (1 percnél kevesebb). */
private fun delayWords(s: Int): String? = if (s < 60) null else "körülbelül ${(s / 60.0).roundToInt()} perc késés"

/** Az út megnevezése bemondáshoz: „az M5-ös autópályán” (ha ismert és kimondható). */
private fun roadWords(road: String?): String? = road?.takeIf { it.isNotBlank() }?.let { onRoad(it) }

/**
 * Bemondás egy eseményről [distM] távolságból: „8 kilométer múlva baleset az M5-ös autópályán, 3 kilométer hosszan,
 * körülbelül 12 perc késés.” Ha már benne vagyunk ([distM] ≤ 0): „Torlódás, még 2 kilométer.”
 */
fun incidentPhrase(ri: RouteIncident, distM: Double, along: Double? = null): String {
    val e = ri.ev
    if (distM <= 0 && along != null) {
        val left = ri.to - along
        return cap(e.kind.word) + (if (left >= 300) ", még ${spokenDist(left).removeSuffix(" múlva")}" else "") + "."
    }
    val parts = mutableListOf("${spokenDist(distM)} ${e.kind.word}" + (roadWords(e.road)?.let { " $it" } ?: ""))
    val len = maxOf(e.lengthM.toDouble(), ri.to - ri.from)
    if (len >= 1000) parts.add("${spokenDist(len).removeSuffix(" múlva")} hosszan")
    delayWords(e.delayS)?.let { parts.add(it) }
    return cap(parts.joinToString(", ")) + "."
}

/**
 * Összefoglaló a tervezéshez (indulás előtt felolvasva): „Az útvonalon nincs forgalmi akadály.” vagy
 * „Az útvonalon 2 forgalmi esemény van. 12 kilométer múlva … Összesen körülbelül 15 perc késés várható.”
 * Legfeljebb [max] eseményt sorol fel (a súlyosak előre).
 */
fun trafficSummary(list: List<RouteIncident>, max: Int = 3): String {
    if (list.isEmpty()) return "Az útvonalon nincs forgalmi akadály."
    val shown = list.sortedWith(compareBy<RouteIncident>({ !it.ev.kind.severe }, { it.from })).take(max).sortedBy { it.from }
    val head = if (list.size == 1) "Az útvonalon egy forgalmi esemény van." else "Az útvonalon ${list.size} forgalmi esemény van."
    val total = list.sumOf { it.ev.delayS }
    val tail = if (total >= 120 && list.size > 1) " Összesen körülbelül ${(total / 60.0).roundToInt()} perc késés várható." else ""
    return head + " " + shown.joinToString(" ") { incidentPhrase(it, it.from.coerceAtLeast(50.0)) } + tail
}

/** Rövid felirat a tervezőbe: „Forgalom: nincs akadály” / „Forgalom: 2 esemény · +15 perc”. */
fun trafficLine(list: List<RouteIncident>): String {
    if (list.isEmpty()) return "Forgalom: nincs akadály"
    val total = list.sumOf { it.ev.delayS }
    return "Forgalom: ${list.size} esemény" + if (total >= 60) " · +${(total / 60.0).roundToInt()} perc" else ""
}

/** Felirat egy eseményről a navigációs sávba: „Baleset · M5 · 8 km · +12 perc”. */
fun incidentCue(ri: RouteIncident, distM: Double): String =
    listOfNotNull(cap(ri.ev.kind.word), ri.ev.road?.takeIf { it.isNotBlank() }, if (distM > 0) fmtDist(distM) else null,
        ri.ev.delayS.takeIf { it >= 60 }?.let { "+${(it / 60.0).roundToInt()} perc" }).joinToString(" · ")

// ───────── Elkerülés ─────────
/**
 * Egy esemény becsült idővesztesége (mp): a forrás késése, ha van; ismeretlen késésnél útlezárás 2 óra (át nem járható),
 * baleset 10 perc, más 0. Ezzel vetjük össze az eredeti utat és az elkerülőt.
 */
fun impactS(e: TrafficEvent): Int = when {
    e.delayS > 0 -> e.delayS
    e.kind == TKind.ROAD_CLOSED -> 7200
    e.kind == TKind.ACCIDENT -> 600
    else -> 0
}

/** Az útvonal hátralévő részén ([along] után kezdődő) események együttes időveszteség-becslése (mp). */
fun aheadImpactS(list: List<RouteIncident>, along: Double = 0.0): Int = list.filter { it.from > along }.sumOf { impactS(it.ev) }

/** Ennyi időveszteségtől (mp) keresünk elkerülőt (kisebb dugó miatt nem visszük le az útról). */
const val DETOUR_MIN_IMPACT_S = 300

/**
 * Megéri-e az elkerülő: a nyereség (mp), ha legalább 5 perc és a hátralévő (forgalommal számolt) idő 10 %-a; különben null.
 * [curS]: az eredeti út hátralévő ideje forgalommal; [altS]: az elkerülőé forgalommal.
 */
fun detourGain(curS: Double, altS: Double): Int? {
    val gain = curS - altS
    return if (gain >= maxOf(300.0, curS * 0.10)) gain.roundToInt() else null
}

/**
 * Kizáró sokszög az esemény elejére: az útvonal [ri].from pontjától [lenM] hosszan (a rövidebb esemény teljes hosszán,
 * de legalább 150 m-en), ±[halfW] méter szélesen. Így a tervező az esemény ELŐTT hagyja el az utat (a sokszög rövid,
 * hogy a szerver kerület-korlátjába beleférjen, és ne zárjon ki fölösleges kereszteződő utakat). Zárt gyűrű.
 */
fun avoidPolygon(r: NavRoute, ri: RouteIncident, lenM: Double = 500.0, halfW: Double = 12.0): List<LatLng> {
    val a = ri.from; val b = minOf(r.lengthM, a + maxOf(150.0, minOf(lenM, ri.to - ri.from)))
    val line = ArrayList<LatLng>()
    /** Pont az útvonalon [d] méternél (két töréspont között lineárisan). */
    fun at(d: Double): LatLng {
        var i = 1; while (i < r.points.size - 1 && r.cum[i] < d) i++
        val p0 = r.points[i - 1]; val p1 = r.points[i]; val seg = r.cum[i] - r.cum[i - 1]
        val t = if (seg <= 0) 0.0 else ((d - r.cum[i - 1]) / seg).coerceIn(0.0, 1.0)
        return LatLng(p0.lat + (p1.lat - p0.lat) * t, p0.lng + (p1.lng - p0.lng) * t)
    }
    line.add(at(a)); for (i in r.points.indices) if (r.cum[i] > a && r.cum[i] < b) line.add(r.points[i]); line.add(at(b))
    if (line.size < 2) return emptyList()
    val mLat = 111_320.0; val mLng = 111_320.0 * kotlin.math.cos(Math.toRadians(line[0].lat))
    val left = ArrayList<LatLng>(); val right = ArrayList<LatLng>()
    for (i in line.indices) {
        val p = line[i]; val q = line[(i + 1).coerceAtMost(line.size - 1)]; val o = line[(i - 1).coerceAtLeast(0)]
        val dx = (q.lng - o.lng) * mLng; val dy = (q.lat - o.lat) * mLat
        val n = kotlin.math.hypot(dx, dy).takeIf { it > 1e-6 } ?: continue
        val ox = -dy / n * halfW; val oy = dx / n * halfW                  // merőleges (balra), méterben
        left.add(LatLng(p.lat + oy / mLat, p.lng + ox / mLng)); right.add(LatLng(p.lat - oy / mLat, p.lng - ox / mLng))
    }
    if (left.size < 2) return emptyList()
    val ring = left + right.reversed()
    return ring + ring.first()
}
