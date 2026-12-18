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
//   • groupIncidents – egymáshoz közeli események összevonása (egy bemondás egy szakaszra)
//   • jamLevel, jamSpans – az útvonal érintett szakaszainak színezése (narancs: lassú, piros: álló sor)
//   • routePointAt, routeSlice – pont és szakasz az útvonal mentén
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

    /** Súlyossági sorrend (kisebb = súlyosabb): összevont szakasznál a legsúlyosabb fajtát mondjuk be. */
    val rank get() = when (this) { ACCIDENT -> 0; ROAD_CLOSED -> 1; JAM -> 2; LANE_CLOSED -> 3; BROKEN -> 4; WORKS -> 5; else -> 6 }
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

// ───────── Összevonás ─────────
/** Ennyire közeli (m) egymást követő eseményeket egy szakasznak veszünk (egy bemondás, nem több egymás után). */
const val GROUP_GAP_M = 1500.0

/**
 * Az egymást követő, egymáshoz közeli ([GROUP_GAP_M]-en belül) események összevonása egy szakasszá: a fajta a
 * legsúlyosabb, a késés az összeg, a hossz a teljes szakasz, az azonosító az elsőé. Egy eseménynél változatlan.
 */
fun groupIncidents(list: List<RouteIncident>): List<RouteIncident> {
    val out = ArrayList<RouteIncident>()
    var cur = ArrayList<RouteIncident>()
    /** Az összegyűjtött szakasz lezárása. */
    fun flush() {
        if (cur.isEmpty()) return
        if (cur.size == 1) { out.add(cur[0]); cur = ArrayList(); return }
        val from = cur.minOf { it.from }; val to = cur.maxOf { it.to }
        val main = cur.minByOrNull { it.ev.kind.rank }!!.ev
        val ev = main.copy(id = cur[0].ev.id, delayS = cur.sumOf { it.ev.delayS }, lengthM = (to - from).toInt(),
            road = cur.firstNotNullOfOrNull { it.ev.road?.takeIf { r -> r.isNotBlank() } })
        out.add(RouteIncident(ev, from, to)); cur = ArrayList()
    }
    for (ri in list.sortedBy { it.from }) {
        if (cur.isNotEmpty() && ri.from - cur.maxOf { it.to } > GROUP_GAP_M) flush()
        cur.add(ri)
    }
    flush()
    return out
}

// ───────── Színezés az útvonalon ─────────
/**
 * A szakasz színe: 2 = piros (álló sor: baleset, útlezárás, legalább 3 perc késésű vagy 2 km-nél hosszabb dugó),
 * 1 = narancs (lassabb haladás: kisebb dugó, sávlezárás, útépítés, lerobbant jármű), 0 = nem színezzük (időjárás stb.).
 */
fun jamLevel(e: TrafficEvent): Int = when (e.kind) {
    TKind.ACCIDENT, TKind.ROAD_CLOSED -> 2
    TKind.JAM -> if (e.delayS >= 180 || e.lengthM >= 2000) 2 else 1
    TKind.LANE_CLOSED, TKind.WORKS, TKind.BROKEN -> 1
    else -> 0
}

/** Színezendő szakasz az útvonal mentén ([from]–[to] m), [level]: 1 narancs, 2 piros. */
data class JamSpan(val from: Double, val to: Double, val level: Int)

/** Pontszerű eseménynél (pl. baleset) ennyit színezünk előtte: ott áll a sor. */
private const val POINT_QUEUE_M = 300.0

/** Az útvonal színezendő szakaszai (a [from] m előtt végződők nélkül). */
fun jamSpans(list: List<RouteIncident>, from: Double = 0.0): List<JamSpan> = list.mapNotNull { ri ->
    val lv = jamLevel(ri.ev); if (lv == 0) return@mapNotNull null
    val a = if (ri.to - ri.from < 50) ri.from - POINT_QUEUE_M else ri.from
    val b = maxOf(ri.to, ri.from + 30)
    if (b <= from) null else JamSpan(maxOf(a, from, 0.0), b, lv)
}

/** Pont az útvonalon [d] méternél (két töréspont között lineárisan). */
fun routePointAt(r: NavRoute, d: Double): LatLng {
    if (r.points.size < 2) return r.points.firstOrNull() ?: LatLng(0.0, 0.0)
    var i = 1; while (i < r.points.size - 1 && r.cum[i] < d) i++
    val p0 = r.points[i - 1]; val p1 = r.points[i]; val seg = r.cum[i] - r.cum[i - 1]
    val t = if (seg <= 0) 0.0 else ((d - r.cum[i - 1]) / seg).coerceIn(0.0, 1.0)
    return LatLng(p0.lat + (p1.lat - p0.lat) * t, p0.lng + (p1.lng - p0.lng) * t)
}

/** Az útvonal [a]–[b] m közötti része töréspontokkal (a két végén pontosan levágva). */
fun routeSlice(r: NavRoute, a: Double, b: Double): List<LatLng> {
    if (b <= a || r.points.size < 2) return emptyList()
    val out = ArrayList<LatLng>(); out.add(routePointAt(r, a))
    for (i in r.points.indices) if (r.cum[i] > a && r.cum[i] < b) out.add(r.points[i])
    out.add(routePointAt(r, b))
    return out
}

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
fun trafficSummary(all: List<RouteIncident>, max: Int = 3): String {
    if (all.isEmpty()) return "Az útvonalon nincs forgalmi akadály."
    val list = groupIncidents(all)
    val shown = list.sortedWith(compareBy<RouteIncident>({ !it.ev.kind.severe }, { it.from })).take(max).sortedBy { it.from }
    val head = if (list.size == 1) "Az útvonalon egy forgalmi esemény van." else "Az útvonalon ${list.size} forgalmi esemény van."
    val total = list.sumOf { it.ev.delayS }
    val tail = if (total >= 120 && list.size > 1) " Összesen körülbelül ${(total / 60.0).roundToInt()} perc késés várható." else ""
    return head + " " + shown.joinToString(" ") { incidentPhrase(it, it.from.coerceAtLeast(50.0)) } + tail
}

/** Rövid felirat a tervezőbe: „Forgalom: nincs akadály” / „Forgalom: 2 esemény · +15 perc”. */
fun trafficLine(all: List<RouteIncident>): String {
    if (all.isEmpty()) return "Forgalom: nincs akadály"
    val list = groupIncidents(all)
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
    val line = routeSlice(r, a, b)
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
