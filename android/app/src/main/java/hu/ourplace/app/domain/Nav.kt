// ══════════════════════════════════════════════════════════════════════════════
// Nav.kt — Navigáció: útvonal-modell, kérés, válasz, haladás
//
// Tiszta Kotlin (Android nélkül): a Valhalla-útvonaltervező kérésének összeállítása és válaszának feldolgozása,
// a polyline-kódolás, a pozíció illesztése az útvonalra (haladás, letérés), a következő manőver és a hátralévő
// idő számítása, valamint a távolságok magyar szöveggé alakítása (kiírás és felolvasás).
//
// Részei:
//   • Vehicle / TruckSpec / RouteOptions / Waypoint
//   • Maneuver / NavRoute
//   • Polyline (5 és 6 tizedes)
//   • valhallaRequest / parseValhalla
//   • NavProgress / locateOnRoute / progressOn
//   • Szövegek: fmtDist / spokenDist / fmtDuration / maneuverIcon
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.domain

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

// ───────── Jármű és beállítások ─────────
/** A tervező járműmódjai; a `costing` a Valhalla profilneve. */
enum class Vehicle(val key: String, val costing: String, val label: String, val icon: String) {
    CAR("car", "auto", "Autó", "car"), TRUCK("truck", "truck", "Teherautó", "truck"),
    FOOT("foot", "pedestrian", "Gyalog", "footprints"), BIKE("bike", "bicycle", "Kerékpár", "bike");
    companion object { fun of(k: String?) = entries.firstOrNull { it.key == k } ?: CAR }
}

/** Teherautó adatai (méter, tonna). A Valhalla ezek alapján kerüli a magassági / tömeg- / behajtási korlátozásokat. */
data class TruckSpec(val height: Double = 4.0, val width: Double = 2.55, val length: Double = 16.5, val weight: Double = 40.0,
                     val axleLoad: Double = 11.5, val hazmat: Boolean = false)

/** Útvonal-beállítások (jármű, fizetős utak, teherautó, autópálya kerülése). */
data class RouteOptions(val vehicle: Vehicle = Vehicle.CAR, val avoidTolls: Boolean = false, val truck: TruckSpec = TruckSpec(),
                        /** Autópálya nélkül (főutakon): letérés után az újratervezés ne vigyen vissza a pályára (forgalmi dugó, baleset, útlezárás miatti kerülő). */
                        val avoidHighways: Boolean = false,
                        /** Kizárt területek (zárt gyűrűk): forgalmi esemény elkerülése – a tervező ezeken nem vezet át. */
                        val avoidAreas: List<List<LatLng>> = emptyList())

/** Megálló / úticél. Az `id` csak a lista átrendezéséhez kell. */
data class Waypoint(val id: String, val name: String, val lat: Double, val lng: Double) { val at get() = LatLng(lat, lng) }

// ───────── Útvonal ─────────
/**
 * Egy manőver (forduló, lehajtó, körforgalom…). Az indexek a teljes útvonal pontjaira mutatnak; `alert`: előre
 * jelzés („Forduljon jobbra a Fő utcára”), `pre`: a manőver pontján mondandó szöveg.
 */
data class Maneuver(val type: Int, val text: String, val alert: String?, val pre: String?, val street: String?,
                    val begin: Int, val end: Int, val lengthM: Double, val timeS: Double, val leg: Int, val names: List<String> = emptyList(),
                    /** Körforgalomban a kijárat sorszáma; autópálya-lehajtón a kijárat száma és iránya (táblákról). */
                    val exitCount: Int = 0, val exitNo: String? = null, val toward: String? = null) {
    /** Útszám (M5, M0, 7, 4602…) a nevek közül – a térképen az útvonal mentén táblaként jelenik meg. */
    val ref: String? get() = names.filter { ROAD_REF.matches(it) }.map { it.uppercase().replace(" ", "") }
        .minByOrNull { when { it.startsWith("M") -> 0; it.startsWith("E") -> 2; else -> 1 } }
    /** Utcanév (nem útszám) – közelítve az útvonal mentén végig látszik. */
    val streetName: String? get() = names.firstOrNull { !ROAD_REF.matches(it) }
}
private val ROAD_REF = Regex("^(?:[MmEe]\\s?\\d{1,3}|\\d{1,5})$")

/** Egy teljes útvonal (minden szakasz összefűzve). `cum[i]` = távolság az első ponttól az i. pontig (m). `legEnds`: szakaszvégek pontindexei. */
class NavRoute(val points: List<LatLng>, val maneuvers: List<Maneuver>, val legEnds: List<Int>, val lengthM: Double, val timeS: Double, val hasToll: Boolean,
               val hasHighway: Boolean = false,
               /** Melyik tervező számolta: "Valhalla" (fő) vagy "OSRM" (második vélemény / tartalék). */ val engine: String = "Valhalla") {
    val cum: DoubleArray = DoubleArray(points.size).also { c -> for (i in 1 until points.size) c[i] = c[i - 1] + distanceMeters(points[i - 1], points[i]) }
    /** Az időt a Valhalla adja manőverenként; a távolság-arányos becsléshez a manőverek kezdő távolsága. */
    val mStart: DoubleArray = DoubleArray(maneuvers.size) { cum[maneuvers[it].begin.coerceIn(0, points.size - 1)] }
    /** Ugyanez az útvonal másik forrás-címkével (pl. „Betanított”). */
    fun withEngine(e: String) = NavRoute(points, maneuvers, legEnds, lengthM, timeS, hasToll, hasHighway, e)
}

// ───────── Jobb változat: az idő a döntő ─────────
/**
 * A javasolt útnál jobb jelölt; null, ha nincs. Lassabb út soha nem nyer: vagy legalább 30 mp-cel gyorsabb,
 * vagy időben nem lassabb és legalább 500 m-rel rövidebb. Több ilyenből a leggyorsabb, egyenlő időnél a rövidebb.
 */
fun pickBetter(base: NavRoute, candidates: List<NavRoute>): NavRoute? =
    candidates.filter { it.timeS <= base.timeS && (base.timeS - it.timeS >= 30 || base.lengthM - it.lengthM >= 500) }
        .minWithOrNull(compareBy<NavRoute>({ it.timeS }, { it.lengthM }))

// ───────── Polyline ─────────
fun decodePolyline(s: String, precision: Int = 6): List<LatLng> {
    val f = 10.0.pow(precision); val out = ArrayList<LatLng>(s.length / 4)
    var i = 0; var lat = 0L; var lng = 0L
    /** A következő érték a kódolt vonalból. */
    fun next(): Long { var r = 0L; var sh = 0; var b: Int; do { b = s[i++].code - 63; r = r or ((b and 0x1f).toLong() shl sh); sh += 5 } while (b >= 0x20); return if ((r and 1L) != 0L) (r shr 1).inv() else r shr 1 }
    while (i < s.length) { lat += next(); lng += next(); out.add(LatLng(lat / f, lng / f)) }
    return out
}

/** Pontok → kódolt vonal (Google polyline). */
fun encodePolyline(pts: List<LatLng>, precision: Int = 5): String {
    val f = 10.0.pow(precision); val sb = StringBuilder(); var pl = 0L; var pg = 0L
    /** Egy érték kódolása. */
    fun put(v: Long) { var x = if (v < 0) (v shl 1).inv() else v shl 1; while (x >= 0x20) { sb.append(((0x20 or (x and 0x1f).toInt()) + 63).toChar()); x = x shr 5 }; sb.append((x + 63).toInt().toChar()) }
    for (p in pts) { val la = (p.lat * f).roundToLong(); val lo = (p.lng * f).roundToLong(); put(la - pl); put(lo - pg); pl = la; pg = lo }
    return sb.toString()
}

/** Egyszerűsítés a társaknak küldött vonalhoz (Douglas–Peucker, legfeljebb `max` pont). */
fun simplifyLine(pts: List<LatLng>, max: Int, startTol: Double = 5.0): List<LatLng> {
    if (pts.size <= max) return pts
    var tol = startTol; var out = pts
    while (out.size > max && tol < 5000) { out = dp(pts, tol); tol *= 1.6 }
    return out
}
/**
 * A társaknak küldött útvonal: az első `nearM` méter részletes (a fogadó ezen jósol, a kanyarokat követve),
 * a többi csak a rajzhoz elég. Összesen továbbra is legfeljebb kb. 300 pont.
 */
fun peerLine(pts: List<LatLng>, nearM: Double = 15_000.0): List<LatLng> {
    var i = 0; var run = 0.0
    while (i < pts.size - 1 && run < nearM) { run += distanceMeters(pts[i], pts[i + 1]); i++ }
    val near = simplifyLine(pts.subList(0, i + 1), 230, 2.0)
    return if (i >= pts.size - 1) near else near + simplifyLine(pts.subList(i, pts.size), 70).drop(1)
}

/** Vonal egyszerűsítése (Douglas–Peucker). */
private fun dp(pts: List<LatLng>, tol: Double): List<LatLng> {
    val keep = BooleanArray(pts.size); keep[0] = true; keep[pts.size - 1] = true
    val stack = ArrayDeque<Pair<Int, Int>>(); stack.add(0 to pts.size - 1)
    while (stack.isNotEmpty()) {
        val (a, b) = stack.removeLast(); var best = -1; var bd = tol
        for (i in a + 1 until b) { val d = segDist(pts[i], pts[a], pts[b]).first; if (d > bd) { bd = d; best = i } }
        if (best >= 0) { keep[best] = true; stack.add(a to best); stack.add(best to b) }
    }
    return pts.filterIndexed { i, _ -> keep[i] }
}

// ───────── Valhalla kérés és válasz ─────────
/**
 * A Valhalla /route kérés törzse. Alternatívát a Valhalla csak két pont között ad. `heading`: a menetirány
 * (újratervezésnél), hogy ne a hátunk mögé küldjön.
 */
fun valhallaRequest(stops: List<LatLng>, o: RouteOptions, alternates: Int, heading: Double? = null, vias: List<ViaGroup> = emptyList(),
                    /** 0 = csak az idő számít; nagyobb érték a rövidebb utat részesíti előnyben. */
                    useDistance: Double = 0.0,
                    /** Autópálya-előny (0…1); null = alap (idő szerintinél 1.0, rövidebb jelöltnél 0.5). 0.5 = semleges: az idő dönt, nem a súlyozás. */
                    highwayPref: Double? = null): JSONObject {
    val locs = JSONArray()
    // Autóval a pontot rendes útra illesztjük (lakóutca vagy fontosabb), nem földútra / szervizútra: így a célt
    // a normál úthálózat felől közelíti meg, nem kerül egy mellékút miatt a túloldalra
    fun snapFilter(j: JSONObject) { if (o.vehicle == Vehicle.CAR || o.vehicle == Vehicle.TRUCK) j.put("search_filter", JSONObject().put("min_road_class", "residential")) }
    stops.forEachIndexed { i, p ->
        // Betanított szakaszok átmenő pontjai a megfelelő megálló elé (átmenő = nincs külön „megérkezés” és szakaszhatár)
        if (i >= 1) vias.filter { it.before == i }.forEach { g -> g.pts.forEach { v ->
            locs.put(JSONObject().put("lat", v.at.lat).put("lon", v.at.lng).put("type", "through").apply {
                v.heading?.let { put("heading", it.roundToInt()); put("heading_tolerance", 60) }; snapFilter(this) }) } }
        locs.put(JSONObject().put("lat", p.lat).put("lon", p.lng).put("type", "break").apply {
            if (i == 0 && heading != null) { put("heading", heading.roundToInt()); put("heading_tolerance", 60) }
            snapFilter(this)
        })
    }
    val tolls = if (o.avoidTolls || o.avoidHighways) 0.0 else 1.0     // a magyar autópályák fizetősek: autópálya nélkül a fizetős utat is kerüli
    val co = JSONObject()
    // Alapból idő szerinti tervezés (a rövidebb változatot külön kérés adja): autópálya / főút előnyben, földút (burkolatlan, „track”) kizárva, lakóövezeti utca kerülve.
    fun motor(j: JSONObject) = j.put("use_tolls", tolls).put("use_highways", if (o.avoidHighways) 0.0 else highwayPref ?: if (useDistance > 0) 0.5 else 1.0).put("use_tracks", 0.0).put("exclude_unpaved", true)
        .put("use_living_streets", 0.1).put("use_distance", useDistance).apply { if (o.avoidTolls) put("exclude_tolls", true) }
    when (o.vehicle) {
        Vehicle.CAR -> co.put("auto", motor(JSONObject()))
        Vehicle.TRUCK -> co.put("truck", motor(JSONObject())
            .put("height", o.truck.height).put("width", o.truck.width).put("length", o.truck.length)
            .put("weight", o.truck.weight).put("axle_load", o.truck.axleLoad).put("hazmat", o.truck.hazmat))
        Vehicle.FOOT -> co.put("pedestrian", JSONObject())
        Vehicle.BIKE -> co.put("bicycle", JSONObject().put("bicycle_type", "Hybrid"))
    }
    val req = JSONObject().put("locations", locs).put("costing", o.vehicle.costing).put("costing_options", co)
    if (o.avoidAreas.isNotEmpty()) req.put("exclude_polygons", JSONArray(o.avoidAreas.map { ring -> JSONArray(ring.map { JSONArray(listOf(it.lng, it.lat)) }) }))
    return req
        .put("directions_options", JSONObject().put("units", "kilometers").put("language", "hu-HU"))
        .put("alternates", if (stops.size == 2 && vias.isEmpty()) alternates else 0)
}

/** A válaszból a fő útvonal és az alternatívák (ebben a sorrendben). */
fun parseValhalla(root: JSONObject): List<NavRoute> {
    val out = ArrayList<NavRoute>()
    root.optJSONObject("trip")?.let { out.add(parseTrip(it)) }
    root.optJSONArray("alternates")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.optJSONObject("trip")?.let { runCatching { out.add(parseTrip(it)) } } }
    return out
}

/** Valhalla-útvonal feldolgozása (pontok, manőverek, idő, hossz). */
private fun parseTrip(trip: JSONObject): NavRoute {
    val legs = trip.getJSONArray("legs")
    val pts = ArrayList<LatLng>(); val mans = ArrayList<Maneuver>(); val legEnds = ArrayList<Int>()
    for (li in 0 until legs.length()) {
        val leg = legs.getJSONObject(li)
        val shape = decodePolyline(leg.getString("shape"), 6)
        // A szakaszok közös pontját csak egyszer vesszük fel
        val off = if (pts.isEmpty()) 0 else pts.size - 1
        if (pts.isEmpty()) pts.addAll(shape) else pts.addAll(shape.drop(1))
        val ms = leg.optJSONArray("maneuvers") ?: JSONArray()
        for (mi in 0 until ms.length()) {
            val m = ms.getJSONObject(mi)
            fun s(k: String) = m.optString(k).trim().takeIf { it.isNotEmpty() }
            val names = m.optJSONArray("street_names")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() } } ?: emptyList()
            val street = names.joinToString(", ").takeIf { it.isNotBlank() }
            mans.add(Maneuver(m.optInt("type"), s("instruction") ?: "", s("verbal_transition_alert_instruction"), s("verbal_pre_transition_instruction"), street,
                off + m.optInt("begin_shape_index"), off + m.optInt("end_shape_index"), m.optDouble("length", 0.0) * 1000, m.optDouble("time", 0.0), li, names,
                m.optInt("roundabout_exit_count"), signText(m, "exit_number_elements"), signText(m, "exit_toward_elements") ?: signText(m, "exit_branch_elements")))
        }
        legEnds.add(pts.size - 1)
    }
    val sum = trip.optJSONObject("summary") ?: JSONObject()
    if (pts.size < 2) error("üres útvonal")
    return NavRoute(pts, mans, legEnds, sum.optDouble("length", 0.0) * 1000, sum.optDouble("time", 0.0), sum.optBoolean("has_toll"), sum.optBoolean("has_highway"))
}

/** A Valhalla tábla-adatából (sign) az első elem szövege. */
private fun signText(m: JSONObject, key: String): String? =
    m.optJSONObject("sign")?.optJSONArray(key)?.let { a -> (0 until minOf(a.length(), 2)).mapNotNull { a.optJSONObject(it)?.optString("text")?.trim()?.takeIf { t -> t.isNotEmpty() } }.joinToString(", ") }?.ifEmpty { null }

// ───────── Tartalék: OSRM válasz (ha a Valhalla nem érhető el) ─────────
/**
 * Az OSRM (FOSSGIS routing.openstreetmap.de) válaszának átalakítása ugyanarra a modellre. Az OSRM nem ad szöveges
 * utasítást: a manőver típusából és irányából magyar mondatot építünk, a manőver-típust a Valhalla kódjaira képezzük
 * (ikonok, bemondás). Teherautó-korlátozást az OSRM nem ismer.
 */
fun parseOsrm(root: JSONObject): List<NavRoute> {
    if (root.optString("code") != "Ok") error(root.optString("message").ifEmpty { "nincs útvonal" })
    val routes = root.optJSONArray("routes") ?: return emptyList()
    return (0 until routes.length()).mapNotNull { ri -> runCatching { parseOsrmRoute(routes.getJSONObject(ri)) }.getOrNull() }
}

/** OSRM-útvonal feldolgozása. */
private fun parseOsrmRoute(r: JSONObject): NavRoute {
    val pts = ArrayList<LatLng>(); val mans = ArrayList<Maneuver>(); val legEnds = ArrayList<Int>()
    var toll = false; var highway = false
    val legs = r.getJSONArray("legs")
    for (li in 0 until legs.length()) {
        val steps = legs.getJSONObject(li).getJSONArray("steps")
        for (si in 0 until steps.length()) {
            val st = steps.getJSONObject(si)
            val g = decodePolyline(st.optString("geometry"), 6)
            val begin = if (pts.isEmpty()) 0 else pts.size - 1
            if (pts.isEmpty()) pts.addAll(g) else pts.addAll(g.drop(1))
            val end = pts.size - 1
            st.optJSONArray("intersections")?.let { ins -> for (k in 0 until ins.length()) ins.optJSONObject(k)?.optJSONArray("classes")?.let { c ->
                for (x in 0 until c.length()) { val v = c.optString(x); if (v == "toll") toll = true; if (v == "motorway") highway = true } } }
            val m = st.optJSONObject("maneuver") ?: JSONObject()
            val name = st.optString("name").trim(); val ref = st.optString("ref").trim()
            val names = (ref.split(";").map { it.trim() } + name).filter { it.isNotEmpty() }
            val (type, text) = osrmText(m.optString("type"), m.optString("modifier"), m.optInt("exit", 0), names.firstOrNull { it == ref.split(";").first().trim() && ref.isNotEmpty() } ?: name.ifEmpty { ref })
            mans.add(Maneuver(type, text, text, text, names.joinToString(", ").ifEmpty { null }, begin, end, st.optDouble("distance", 0.0), st.optDouble("duration", 0.0), li, names,
                m.optInt("exit", 0), null, st.optString("destinations").trim().ifEmpty { null }))
        }
        legEnds.add(pts.size - 1)
    }
    if (pts.size < 2) error("üres útvonal")
    return NavRoute(pts, mans, legEnds, r.optDouble("distance", 0.0), r.optDouble("duration", 0.0), toll, highway, engine = "OSRM")
}

/** OSRM manőver → (Valhalla-típuskód, magyar utasítás). */
internal fun osrmText(type: String, mod: String, exit: Int, road: String): Pair<Int, String> {
    val on = if (road.isNotEmpty()) " – $road" else ""
    /** A manőver típusa és iránya (ikonhoz, bemondáshoz). */
    fun turn(): Pair<Int, String> = when (mod) {
        "uturn" -> 12 to "Forduljon vissza$on"
        "sharp right" -> 11 to "Forduljon élesen jobbra$on"; "right" -> 10 to "Forduljon jobbra$on"; "slight right" -> 9 to "Tartson enyhén jobbra$on"
        "sharp left" -> 14 to "Forduljon élesen balra$on"; "left" -> 15 to "Forduljon balra$on"; "slight left" -> 16 to "Tartson enyhén balra$on"
        else -> 8 to "Haladjon tovább egyenesen$on"
    }
    return when (type) {
        "depart" -> 1 to "Induljon el$on"
        "arrive" -> (if (mod.contains("right")) 5 else if (mod.contains("left")) 6 else 4) to "Megérkezett az úti célhoz"
        "roundabout", "rotary", "exit roundabout", "exit rotary" -> 26 to (if (exit > 0) "A körforgalomból ${article(exit.toString())} $exit. kijáraton hajtson ki$on" else "Hajtson be a körforgalomba$on")
        "on ramp" -> (if (mod.contains("left")) 19 else 18) to "Hajtson fel a felhajtón$on"
        "off ramp" -> (if (mod.contains("left")) 21 else 20) to "Hajtson le a lehajtón$on"
        "merge" -> 25 to "Csatlakozzon a forgalomhoz$on"
        "fork" -> if (mod.contains("left")) 24 to "Az elágazásnál tartson balra$on" else if (mod.contains("right")) 23 to "Az elágazásnál tartson jobbra$on" else 22 to "Az elágazásnál haladjon egyenesen$on"
        "new name", "continue" -> if (mod == "straight" || mod.isEmpty()) 8 to "Haladjon tovább$on" else turn()
        else -> turn()
    }
}

// ───────── Érkezési oldal ─────────
/**
 * Melyik oldalon van az úticél az érkezéskor: 1 = jobb, -1 = bal, 0 = nem megállapítható / középen.
 * Elsőként az útvonal utolsó manőverének jelzése (Valhalla 5/6, OSRM „arrive” módosító), különben geometria:
 * az utolsó útszakasz haladási irányához képest az úticél melyik oldalra esik (legalább 4 m eltéréssel).
 */
fun arrivalSide(r: NavRoute, dest: LatLng?): Int {
    when (r.maneuvers.lastOrNull()?.type) { 5 -> return 1; 6 -> return -1 }
    val pts = r.points; if (dest == null || pts.size < 2) return 0
    val end = pts.last()
    // haladási irány: a végponttól legalább ~8 m-re lévő előző pontból
    var k = pts.size - 2
    while (k > 0 && distanceMeters(pts[k], end) < 8.0) k--
    val a = pts[k]
    val kx = cos(Math.toRadians(end.lat)) * 111320.0; val ky = 110540.0
    val dx = (end.lng - a.lng) * kx; val dy = (end.lat - a.lat) * ky
    val len = sqrt(dx * dx + dy * dy); if (len < 1.0) return 0
    val px = (dest.lng - end.lng) * kx; val py = (dest.lat - end.lat) * ky
    val cross = (dx * py - dy * px) / len          // pozitív: bal, negatív: jobb (északra „felfelé” nézve)
    return when { cross > 4.0 -> -1; cross < -4.0 -> 1; else -> 0 }
}

// ───────── Illesztés és haladás ─────────
/** Pont távolsága egy szakasztól (m) és a vetület aránya a szakaszon (0..1); helyi síkvetületben (városi léptékben pontos). */
internal fun segDist(p: LatLng, a: LatLng, b: LatLng): Pair<Double, Double> {
    val kx = cos(Math.toRadians(p.lat)) * 111320.0; val ky = 110540.0
    val ax = (a.lng - p.lng) * kx; val ay = (a.lat - p.lat) * ky; val bx = (b.lng - p.lng) * kx; val by = (b.lat - p.lat) * ky
    val dx = bx - ax; val dy = by - ay; val l2 = dx * dx + dy * dy
    val t = if (l2 < 1e-9) 0.0 else (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0)
    val x = ax + dx * t; val y = ay + dy * t
    return sqrt(x * x + y * y) to t
}

/** Illesztés eredménye: szakaszindex, távolság az útvonal elejétől (m), letérés (m). */
data class Snap(val seg: Int, val along: Double, val off: Double)

/**
 * A pozíció illesztése az útvonalra. `hint`: az előző illesztés szakasza – előre (200 szakaszig) és kicsit hátra
 * keresünk, így a visszaforduló / önmagát keresztező útvonalon sem ugrik előre.
 */
fun locateOnRoute(r: NavRoute, p: LatLng, hint: Int?): Snap {
    val n = r.points.size - 1
    val range = if (hint == null) 0 until n else (hint - 5).coerceAtLeast(0) until (hint + 200).coerceAtMost(n)
    var best = Snap(0, 0.0, Double.MAX_VALUE)
    /** A legközelebbi szakasz keresése egy tartományban. */
    fun scan(rg: IntRange) { for (i in rg) { val (d, t) = segDist(p, r.points[i], r.points[i + 1]); if (d < best.off) best = Snap(i, r.cum[i] + (r.cum[i + 1] - r.cum[i]) * t, d) } }
    scan(range)
    if (hint != null && best.off > 60) scan(0 until n)        // elveszett a nyom: teljes keresés
    return best
}

/** A navigáció pillanatnyi állapota a felületnek. */
data class NavProgress(
    val snap: Snap, val next: Int?, val distToNext: Double, val remainingM: Double, val remainingS: Double,
    val leg: Int, val legRemainingM: Double,
)

/** Haladás az útvonalon: hátralévő távolság, következő manőver, érkezés. */
fun progressOn(r: NavRoute, snap: Snap): NavProgress {
    // A következő manőver: az első, amelyik az aktuális pont után kezdődik (a „kezdés” manővert kihagyjuk)
    var next: Int? = null
    for (i in r.maneuvers.indices) if (r.mStart[i] > snap.along + 1.0) { next = i; break }
    val dNext = next?.let { r.mStart[it] - snap.along } ?: (r.lengthM - snap.along).coerceAtLeast(0.0)
    // Hátralévő idő: a még előttünk lévő manőverek ideje + az aktuális manőver hátralévő része arányosan
    var rem = 0.0
    val cur = ((next ?: r.maneuvers.size) - 1).coerceAtLeast(0)
    if (r.maneuvers.isNotEmpty()) {
        val m = r.maneuvers[cur]; val len = max(1.0, (r.mStart.getOrNull(cur + 1) ?: r.cum.last()) - r.mStart[cur])
        rem += m.timeS * ((r.mStart.getOrNull(cur + 1) ?: r.cum.last()) - snap.along).coerceIn(0.0, len) / len
        for (i in cur + 1 until r.maneuvers.size) rem += r.maneuvers[i].timeS
    }
    val leg = r.legEnds.indexOfFirst { r.cum[it] >= snap.along - 1 }.coerceAtLeast(0)
    return NavProgress(snap, next, dNext, (r.cum.last() - snap.along).coerceAtLeast(0.0), rem, leg, (r.cum[r.legEnds[leg]] - snap.along).coerceAtLeast(0.0))
}

/** Az útvonal iránya (fok) a `seg` szakasznál: az első, legalább 15 m-re lévő pont felé (rövid szakaszok remegése nélkül). */
/** A manőver-zoom csúcsa: ekkora nagyításig közelít a kamera a manőver pontjánál (gyalogos-szintű, jól látszik, hol és merre kell menni). */
const val MANEUVER_ZOOM = 17.3

/** Érdemi manőver-e (a kezdés, a „folytasd”, az egyenesen maradás és a körforgalomból kijövetel nem az). */
private fun zoomWorthy(type: Int) = type !in intArrayOf(0, 1, 2, 3, 7, 8, 22, 27)

/**
 * A manőver-zoom mértéke 0…1: lineárisan nő, ahogy a következő érdemi manőver (forduló, lehajtó, felhajtó…) pontjához közeledünk
 * (a csúcs 1 a manőver pontjánál), és a pont után ugyanígy, lineárisan csökken vissza 0-ra. A közelítés hossza a sebességgel nő
 * (6 mp + 40 m, 60–250 m között), a visszaengedés ennek 60 %-a. 0 = a normál (sebesség szerinti) zoom.
 */
fun maneuverZoomWeight(r: NavRoute, pr: NavProgress?, speedMps: Double): Double {
    if (pr == null || r.maneuvers.isEmpty()) return 0.0
    val lead = (speedMps.coerceAtLeast(0.0) * 6.0 + 40.0).coerceIn(60.0, 250.0)
    val trail = lead * 0.6
    var w = 0.0
    val next = pr.next
    if (next != null && zoomWorthy(r.maneuvers[next].type) && pr.distToNext < lead) w = 1.0 - pr.distToNext.coerceAtLeast(0.0) / lead
    val prev = (next ?: r.maneuvers.size) - 1
    if (prev >= 0 && zoomWorthy(r.maneuvers[prev].type)) {
        val behind = (pr.snap.along - r.mStart[prev]).coerceAtLeast(0.0)
        if (behind < trail) w = maxOf(w, 1.0 - behind / trail)
    }
    return w.coerceIn(0.0, 1.0)
}

/** Az útvonal iránya az adott szakaszon. */
fun routeBearing(r: NavRoute, seg: Int): Double? {
    val i = seg.coerceIn(0, r.points.size - 2); val from = r.points[i]
    for (j in i + 1 until r.points.size) if (r.cum[j] - r.cum[i] >= 15.0) return bearingDegrees(from, r.points[j])
    return if (r.points.size > i + 1) bearingDegrees(from, r.points.last()) else null
}

/** Letértünk-e: a megengedett eltérés a pontossághoz és a sebességhez igazodik. */
fun offRouteLimit(acc: Double?, speedMs: Double?): Double = max(35.0, min(90.0, (acc ?: 15.0) * 1.5 + (speedMs ?: 0.0) * 1.5))

// ───────── Szövegek ─────────
fun fmtDist(m: Double): String = when {
    m < 50 -> "${(m / 5).roundToInt() * 5} m"
    m < 1000 -> "${(m / 10).roundToInt() * 10} m"
    m < 10_000 -> String.format(java.util.Locale("hu"), "%.1f km", m / 1000).replace('.', ',')
    else -> "${(m / 1000).roundToInt()} km"
}

/** Felolvasáshoz: „300 méter múlva”, „1,5 kilométer múlva”. */
fun spokenDist(m: Double): String = when {
    m < 1000 -> "${max(50, ((m / 50).roundToInt() * 50))} méter múlva"
    m < 10_000 -> { val k = (m / 500).roundToInt() / 2.0; (if (k % 1.0 == 0.0) "${k.toInt()}" else "${k.toInt()},5") + " kilométer múlva" }
    else -> "${(m / 1000).roundToInt()} kilométer múlva"
}

/** Időtartam szövegesen (óra / perc). */
fun fmtDuration(s: Double): String {
    val min = (s / 60).roundToInt()
    return if (min < 60) "$min perc" else "${min / 60} óra ${min % 60} perc"
}

/** Lucide ikon a manőver típusához (Valhalla manőver-típusok). */
fun maneuverIcon(type: Int): String = when (type) {
    4, 5, 6 -> "flag"
    9, 17, 18, 20, 23, 37 -> "arrow-up-right"
    16, 19, 21, 24, 38 -> "arrow-up-left"
    10, 11 -> "corner-up-right"
    14, 15 -> "corner-up-left"
    12, 13 -> "undo-2"
    25 -> "merge"
    26, 27 -> "rotate-cw"
    28, 29 -> "ship"
    else -> "arrow-up"
}
