// ══════════════════════════════════════════════════════════════════════════════
// Routing.kt — Útvonaltervezés és helykeresés (hálózat)
//
// Útvonal: a FOSSGIS nyilvános Valhalla-szervere (ha nem érhető el: tartalékként a FOSSGIS OSRM-szervere) (OSM-adatok; autó, teherautó a méret/tömeg-korlátozásokkal,
// gyalog, kerékpár; fizetős utak kerülése; alternatívák; magyar utasítások). Helykeresés: Photon (komoot, OSM), tartalékként Nominatim (OSM).
// Mindkettő csak a felhasználó kérésére hív (tervezés, újratervezés, gépelés): a koordináták és a keresett szöveg
// ehhez a két szolgáltatóhoz kerülnek. Nincs kulcs, nincs fiók.
//
// Részei:
//   • fetchRoutes – a gyors útvonal(ak), és ha van nem lassabb, jobb változat, az a javasolt
//   • fastRoutes – idő szerinti lekérés (autónál az OSRM második véleményével: gyorsabb útját felkínálja / javasolja)
//   • primaryRoutes – Valhalla (kétszer próbálva), hiba esetén OSRM tartalék
//   • fetchTrainedRoute – útvonal a betanított szakaszokon át (átmenő pontokkal)
//   • searchAddress – magyar cím (utca, házszám, irányítószám, település) strukturált kereséssel
//   • PlaceHit / searchPlaces – helykeresés gépelés közben (rövidítés-változatok, településre szűkítés, sorrend: Search.kt)
//   • overpassStreet – az utca vonala és házszámai (hiányzó házszám becsléséhez)
//   • geocode / photon / nominatim / findTown – egy keresés (Photon, tartalék: Nominatim), település felismerése
//   • resolveShortLink – rövid Google Maps-link kibontása (csak az átirányítást követi)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.LatLng
import hu.ourplace.app.domain.NavRoute
import hu.ourplace.app.domain.RouteOptions
import hu.ourplace.app.domain.parseValhalla
import hu.ourplace.app.domain.parseOsrm
import hu.ourplace.app.domain.pickBetter
import hu.ourplace.app.domain.Vehicle
import hu.ourplace.app.domain.valhallaRequest
import hu.ourplace.app.domain.norm
import hu.ourplace.app.domain.queryVariants
import hu.ourplace.app.domain.rankHits
import hu.ourplace.app.domain.townCandidates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import hu.ourplace.app.domain.AddressQuery
import hu.ourplace.app.domain.TownSplit
import hu.ourplace.app.domain.matchScore
import hu.ourplace.app.domain.nameCandidates
import hu.ourplace.app.domain.houseNo
import hu.ourplace.app.domain.estimateHouse
import hu.ourplace.app.domain.streetCase
import hu.ourplace.app.domain.streetStart
import hu.ourplace.app.domain.distanceMeters
import hu.ourplace.app.domain.parseAddress
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.Optional

// ───────── Szolgáltatók (nyilvános, kulcs nélküli végpontok) ─────────
private const val VALHALLA = "https://valhalla1.openstreetmap.de/route"
private const val PHOTON = "https://photon.komoot.io/api/"
private const val NOMINATIM = "https://nominatim.openstreetmap.org/search"
internal val OVERPASS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter", "https://maps.mail.ru/osm/tools/overpass/api/interpreter")
private const val OSRM = "https://routing.openstreetmap.de"

// ───────── Útvonaltervezés (Valhalla, tartalék: OSRM) ─────────
/**
 * Útvonal(ak) a megállókon át; az első elem a javasolt, utána az alternatívák (csak két pontnál). Elsőként a Valhalla
 * (kétszer próbálva); ha nem érhető el, tartalékként a FOSSGIS OSRM-szervere (autó / kerékpár / gyalog; teherautónál
 * autós útvonal, korlátozások nélkül – ezt a `fallbackNote` jelzi).
 */
suspend fun fetchRoutes(stops: List<LatLng>, o: RouteOptions, alternates: Int = 2, heading: Double? = null,
                        preferShorter: Boolean = true): List<NavRoute> = withContext(Dispatchers.IO) {
    val routes = fastRoutes(stops, o, alternates, heading)
    // Tartalék tervezőnél (a Valhalla nem érhető el) és autópálya-kerülésnél nincs külön második keresés
    val motor = o.vehicle == Vehicle.CAR || o.vehicle == Vehicle.TRUCK
    val valhallaUp = routes.any { it.engine == "Valhalla" }
    if (!preferShorter || !motor || o.avoidHighways || !valhallaUp) return@withContext routes
    // Külön kérés rövidebb útvonal-jelöltre (a fő kérés után, hogy a nyilvános szervert ne terheljük párhuzamosan); hiba esetén marad a fő terv
    val short = runCatching { valhalla(stops, o, 0, heading, useDistance = SHORT_USE_DISTANCE) }.getOrDefault(emptyList())
    ensureActive()
    // Semleges jelölt: az autópálya-előny (1.0) költségkedvezmény, nem valós időnyereség, ezért az M7-es kerülő néha olcsóbbnak
    // látszik a tervezőnek, mint egy valóban gyorsabb főúti csatlakozás. Itt az idő dönt (0.5 = semleges súlyozás).
    val neutral = runCatching { valhalla(stops, o, 0, heading, highwayPref = NEUTRAL_HIGHWAY) }.getOrDefault(emptyList())
    ensureActive()
    // Csak azonos tervező idejét vetjük össze (az OSRM másképp becsül)
    val base = routes.first().takeIf { it.engine == "Valhalla" } ?: return@withContext routes
    val pick = pickBetter(base, routes.drop(1).filter { it.engine == "Valhalla" } + short + neutral)
    if (pick == null) {
        // Nincs időben jobb: a lényegesen rövidebb (legfeljebb 15 %-kal lassabb) út választható alternatíva marad
        val alt = short.filter { alternates > 0 && base.lengthM - it.lengthM >= 3000 && it.timeS <= base.timeS * 1.15 }.minByOrNull { it.lengthM }
        return@withContext if (alt == null) routes else routes + alt.withEngine("Rövidebb")
    }
    fallbackNote = null
    val label = if (pick.lengthM < base.lengthM) "Rövidebb" else "Gyorsabb"
    listOf(pick.withEngine(label)) + routes.filter { it !== pick }
}

private const val SHORT_USE_DISTANCE = 0.5
private const val NEUTRAL_HIGHWAY = 0.5

/** Idő szerinti tervezés (fő tervező + második vélemény). */
private suspend fun fastRoutes(stops: List<LatLng>, o: RouteOptions, alternates: Int, heading: Double?): List<NavRoute> = withContext(Dispatchers.IO) {
    require(stops.size >= 2)
    // Második vélemény: autónál párhuzamosan az OSRM-et is megkérdezzük (más térképfrissesség, más útköltség). Ha ő jelentősen
    // gyorsabb utat talál, azt is felkínáljuk (vagy javasoljuk). Újratervezésnél (heading) nem: menet közben ne ugráljon az út.
    val sc = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    val second = if (o.vehicle == Vehicle.CAR && heading == null) sc.async { runCatching { osrm(stops, o, false, fast = true) }.getOrNull() } else null
    try {
        val main = primaryRoutes(stops, o, alternates, heading)
        if (second == null || fallbackNote != null) return@withContext main     // a fő tervező már az OSRM volt
        val other = kotlinx.coroutines.withTimeoutOrNull(4_000) { second.await() }?.firstOrNull() ?: return@withContext main
        val best = main.first()
        val gain = best.timeS - other.timeS
        if (gain < 60 || other.timeS > best.timeS * 0.97) return@withContext main
        // Nagy különbségnél (≥ 3 perc és ≥ 10 %) az OSRM útja a javasolt; kisebbnél csak alternatívaként jelenik meg
        if (gain >= 180 && other.timeS <= best.timeS * 0.9) {
            fallbackNote = "A javasolt útvonalat a második tervező (OSRM) találta gyorsabbnak, ${Math.round(gain / 60)} perccel; a fő tervező változatai alatta vannak."
            listOf(other) + main
        } else main + other
    } finally { second?.cancel() }
}

/** A fő tervezés: Valhalla (kétszer próbálva), hálózati hibánál az OSRM tartalék. */
private suspend fun primaryRoutes(stops: List<LatLng>, o: RouteOptions, alternates: Int, heading: Double?): List<NavRoute> {
    var netErr: Exception? = null
    for (attempt in 0 until 2) {
        try { fallbackNote = null; return valhalla(stops, o, alternates, heading) }
        catch (e: java.io.IOException) { netErr = e; if (attempt == 0) kotlinx.coroutines.delay(800) }
    }
    // A Valhalla nem érhető el (időtúllépés, hálózati hiba): tartalék
    try {
        val r = osrm(stops, o, alternates > 0 && stops.size == 2)
        fallbackNote = when {
            o.vehicle == Vehicle.TRUCK -> "A fő tervező most nem érhető el: autós útvonal, a teherautó-korlátozások NINCSENEK figyelembe véve."
            else -> "A fő tervező most nem érhető el: tartalék útvonaltervezővel számolva."
        }
        return r
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        error("Az útvonaltervező most nem érhető el. Ellenőrizd a netet, és próbáld újra." + if (netErr != null) "" else "")
    }
}

/**
 * Útvonal a betanított szakaszokon át (átmenő pontokkal, csak a Valhallával: az OSRM nem ismer irányhoz kötött átmenő pontot).
 * A „Betanított” címkét kapja; null, ha nem sikerült (a hívó marad a saját tervénél).
 */
suspend fun fetchTrainedRoute(stops: List<LatLng>, o: RouteOptions, vias: List<hu.ourplace.app.domain.ViaGroup>): NavRoute? = withContext(Dispatchers.IO) {
    try { valhalla(stops, o, 0, null, vias).firstOrNull()?.withEngine("Betanított") }
    catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
}

/** Utolsó tervezés megjegyzése (pl. tartalék szerverrel készült); null, ha a fő tervező válaszolt. */
@Volatile var fallbackNote: String? = null

/** Valhalla-lekérés (megállók, beállítások, alternatívák, irány, átmenő pontok). */
private fun valhalla(stops: List<LatLng>, o: RouteOptions, alternates: Int, heading: Double?, vias: List<hu.ourplace.app.domain.ViaGroup> = emptyList(),
                     useDistance: Double = 0.0, highwayPref: Double? = null): List<NavRoute> {
    val body = valhallaRequest(stops, o, alternates, heading, vias, useDistance, highwayPref).toString().toByteArray()
    val c = URL(VALHALLA).openConnection() as HttpURLConnection
    c.requestMethod = "POST"; c.doOutput = true
    c.setRequestProperty("User-Agent", USER_AGENT); c.setRequestProperty("Content-Type", "application/json")
    c.connectTimeout = 6_000; c.readTimeout = 20_000
    try {
        c.outputStream.use { it.write(body) }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code in 500..599 || code == 429) throw java.io.IOException("HTTP $code")
        if (code !in 200..299) {
            // A Valhalla hibaüzenete (pl. „No path could be found”): érthető magyar szöveggé
            val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
            error(when {
                msg.contains("path", true) -> "Ezzel a járművel és beállításokkal nincs útvonal."
                msg.contains("location", true) || msg.contains("edge", true) -> "Egy pont túl messze van az úthálózattól."
                else -> "Az útvonaltervező hibát adott ($code)."
            })
        }
        // A leggyorsabb legyen a javasolt (egyenlő időnél a rövidebb); a többi alternatíva utána
        return parseValhalla(JSONObject(text)).sortedWith(compareBy<NavRoute>({ Math.round(it.timeS / 30.0) }, { it.lengthM })).ifEmpty { error("Nincs útvonal.") }
    } finally { c.disconnect() }
}

/** OSRM-lekérés (tartalék; autó / kerékpár / gyalog). */
private fun osrm(stops: List<LatLng>, o: RouteOptions, alternatives: Boolean, fast: Boolean = false): List<NavRoute> {
    val prof = when (o.vehicle) { Vehicle.BIKE -> "routed-bike" to "bike"; Vehicle.FOOT -> "routed-foot" to "foot"; else -> "routed-car" to "driving" }
    val coords = stops.joinToString(";") { String.format(Locale.US, "%.6f,%.6f", it.lng, it.lat) }
    /** Egy OSRM-kérés (exclude: fizetős utak kizárása). */
    fun get(exclude: Boolean): Pair<Int, String> {
        val url = "$OSRM/${prof.first}/route/v1/${prof.second}/$coords?overview=false&steps=true&geometries=polyline6&alternatives=$alternatives" +
            if (exclude) "&exclude=toll" else ""
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = if (fast) 4000 else 8000; c.readTimeout = if (fast) 8000 else 20_000
        try { val code = c.responseCode; return code to ((if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "") } finally { c.disconnect() }
    }
    val wantExclude = o.avoidTolls && (o.vehicle == Vehicle.CAR || o.vehicle == Vehicle.TRUCK)
    var (code, text) = get(wantExclude)
    if (code == 400 && wantExclude) { val r = get(false); code = r.first; text = r.second }      // a szerver nem ismeri a kizárást
    if (code !in 200..299) throw java.io.IOException("OSRM HTTP $code")
    return parseOsrm(JSONObject(text)).sortedWith(compareBy<NavRoute>({ Math.round(it.timeS / 30.0) }, { it.lengthM })).ifEmpty { error("Nincs útvonal.") }
}

// ───────── Helykeresés gépelés közben ─────────
/** Keresési találat: név, kiegészítés (utca, település), hely. */
data class PlaceHit(val title: String, val subtitle: String?, val lat: Double, val lng: Double,
                    /** Szűréshez (címkeresésnél): irányítószám, település, házszám – ha a szolgáltató megadta. */
                    val postcode: String? = null, val town: String? = null, val house: String? = null)

/** Rövid életű találat-gyorsítótár (gépelés / törlés közben ugyanarra a szövegre ne kérdezzünk újra). */
private val searchCache = object : LinkedHashMap<String, List<PlaceHit>>(32, .75f, true) {
    override fun removeEldestEntry(e: MutableMap.MutableEntry<String, List<PlaceHit>>?) = size > 40
}
/** Egyszerre legfeljebb 2 kérés a keresőszolgáltatóhoz (a sok párhuzamos kérést a Photon elutasíthatja). */
private val geoSlots = kotlinx.coroutines.sync.Semaphore(2)
private const val SEARCH_DOWN = "A helykereső most nem érhető el. Próbáld újra pár másodperc múlva."
/** Találat azonosítója a duplikátumok kiszűréséhez. */
private fun hitKey(h: PlaceHit) = "${norm(h.title)}|${norm(h.subtitle ?: "")}"

/**
 * Részeredmények gyűjtése: minden beérkező válasz után újrarendez és azonnal kiküldi ([onPartial], főszálon),
 * így a leggyorsabb szolgáltató találatai rögtön látszanak, a lassabbaké utána rendeződnek be.
 */
private class Collector(private val onPartial: (List<PlaceHit>) -> Unit, var rank: (List<PlaceHit>) -> List<PlaceHit>) {
    private val all = ArrayList<PlaceHit>(); private val lock = kotlinx.coroutines.sync.Mutex()
    var failures = 0; var answers = 0
    /** Részeredmény hozzáadása (és az addigi legjobbak továbbadása). */
    suspend fun add(r: Result<List<PlaceHit>>) {
        val out = lock.withLock {
            if (r.isFailure) { failures++; return }
            answers++; all += r.getOrThrow(); rank(all.distinctBy(::hitKey)).take(10)
        }
        if (out.isNotEmpty()) withContext(Dispatchers.Main) { onPartial(out) }
    }
    /** A végső, rangsorolt találatok (legfeljebb 10). */
    suspend fun result() = lock.withLock { rank(all.distinctBy(::hitKey)).take(10) }
    /** Nincs-e még találat. */
    suspend fun isEmpty() = lock.withLock { all.isEmpty() }
}

/**
 * Helykeresés. [onPartial]: a részeredmények azonnal (a leggyorsabb válasz után már látszik valami).
 * Cím → [searchAddress]; egyébként település-felismerés, rövidítés-változatok, és ha semmi: a keresés rövidítése.
 */
suspend fun searchPlaces(q: String, near: LatLng?, onPartial: (List<PlaceHit>) -> Unit = {}): List<PlaceHit> = withContext(Dispatchers.IO) {
    val key = norm(q) + (near?.let { String.format(Locale.US, "@%.2f,%.2f", it.lat, it.lng) } ?: "")
    synchronized(searchCache) { searchCache[key] }?.let { return@withContext it }
    // Cím („Várpalota, Árpád u. 1, 8100”): külön, címre szabott keresés
    parseAddress(q)?.let { a -> return@withContext searchAddress(a, near, onPartial, q).also { r -> if (r.isNotEmpty()) synchronized(searchCache) { searchCache[key] = r } } }
    val variants = queryVariants(q).take(2)
    var town: Pair<TownSplit, LatLng>? = null
    val col = Collector(onPartial) { l -> rankHits(l, variants + (town?.first?.rest?.let { queryVariants(it) } ?: emptyList()), town?.second, { it.title }, { it.subtitle }, { LatLng(it.lat, it.lng) }) }
    // 1) Település a keresés elején / végén (pl. „várpalota magyar honvédség”): ha valódi település, a maradékot ott is keressük
    val townJob = async {
        // beépített táblával a kétszavas településnév is ingyen ellenőrizhető
        town = townCandidates(q).filter { hu.ourplace.app.domain.GazetteerHolder.data != null || ' ' !in it.town }.map { c -> async { runCatching { findTown(c.town) }.getOrNull()?.let { c to it } } }
            .awaitAll().firstOrNull { it != null }
        town?.let { (split, at) -> queryVariants(split.rest).take(2).map { v -> async { col.add(runCatching { geocode(v, at, 8, local = true) }) } }.awaitAll() }
    }
    // 2) Az eredeti és a rövidítéses változat, a saját helyzet közelében előnyben
    variants.map { v -> async { col.add(runCatching { geocode(v, near, 8) }) } }.awaitAll()
    townJob.await()
    // 3) Semmi: a keresés végéről szavanként rövidítünk (legfeljebb 2 próba) – „…Csapatgyakorlótér Parancsnokság” → „…Csapatgyakorlótér”
    if (col.isEmpty() && col.answers > 0) for (c in nameCandidates(q).drop(1).take(2)) {
        col.add(runCatching { geocode(c, town?.second ?: near, 8, local = town != null) })
        if (!col.isEmpty()) break
    }
    ensureActive()   // megszakított keresés (új gépelés): ne „hibaként” jelenjen meg
    if (col.answers == 0) error(SEARCH_DOWN)
    col.result().also { r -> if (col.failures == 0) synchronized(searchCache) { searchCache[key] = r } }
}

// ───────── Magyar cím keresése (utca, házszám, irányítószám) ─────────
/**
 * Címkeresés: a Nominatim strukturált keresése (utca + házszám, település, irányítószám) és a Photon szabad szöveges
 * keresése („Árpád utca 1, Várpalota”) együtt; az irányítószámnak / településnek ellentmondó találatok kiesnek, a
 * házszámra pontos találatok előre. Ha a címben intézménynév is volt, arra is keresünk a település körül – ha a teljes
 * névre nincs találat, egyre rövidebb változatával (nameCandidates).
 */
private suspend fun searchAddress(a0: AddressQuery, near: LatLng?, onPartial: (List<PlaceHit>) -> Unit, original: String): List<PlaceHit> = coroutineScope {
    // Vessző nélküli címnél a település az utcanév elejére kerül („8100 várpalota árpád utca 1” → utca: „várpalota árpád utca”):
    // ha az első 1–2 szó valódi település, leválasztjuk
    var a = a0
    val gz = hu.ourplace.app.domain.GazetteerHolder.data
    if (a.town == null) {
        val w = a.street.split(" ")
        for (k in 1..minOf(2, w.size - 2)) {
            val t = w.take(k).joinToString(" ")
            if (runCatching { findTown(t) }.getOrNull() != null) { a = a.copy(town = gz?.town(t)?.name ?: t, street = w.drop(k).joinToString(" ")); break }
        }
    }
    // Irányítószám → település a beépített táblából („Árpád u. 1, 8100” → Várpalota)
    if (a.town == null && a.postcode != null) gz?.townFor(a.postcode!!)?.let { a = a.copy(town = it.name) }
    // Település nélkül („Árpád utca 1”): a saját helyzethez legközelebbi település a becsléshez, és a közeli találatok előre
    val localTown = if (a.town == null && near != null) gz?.nearest(near) else null
    val townName = a.town ?: localTown?.name
    val center = townName?.let { gz?.town(it)?.at ?: runCatching { findTown(it) }.getOrNull() } ?: near
    /** Illik-e a találat a címhez (irányítószám, település). */
    fun fits(h: PlaceHit) = (a.postcode == null || h.postcode == null || h.postcode == a.postcode) &&
        (a.town == null || h.town == null || norm(h.town) == norm(a.town) || a.postcode != null && h.postcode == a.postcode)
    val streetKey = norm(a.street).substringBeforeLast(' ')                    // „arpad”
    val poiWords = a.extra?.let { listOf(it) } ?: emptyList()
    // Sorrend: a pontos házszámú cím, utána az intézmény (ha a nevére illik), utána az utca
    // A cím a döntő: a névre illő, de a településtől messze lévő hely (pl. a több km-es gyakorlótér közepe) hátrébb kerül
    fun nearTown(h: PlaceHit) = a.town == null || center == null || distanceMeters(center, LatLng(h.lat, h.lng)) < 4000
    /** A találat pontszáma (pontos házszám, utca, település). */
    fun score(h: PlaceHit) = (if (a.house != null && h.house == a.house && nearTown(h)) 4 else 0) +
        (if (poiWords.isNotEmpty() && matchScore(poiWords, h.title, null) >= .5) (if (nearTown(h)) 3 else -2) else 0) +
        (if (norm("${h.title} ${h.subtitle}").contains(streetKey)) 1 else 0)
    val col = Collector(onPartial) { l ->
        l.filter(::fits).sortedWith(compareByDescending<PlaceHit>(::score).thenBy { h -> near?.let { distanceMeters(it, LatLng(h.lat, h.lng)) } ?: 0.0 })
    }
    val jobs = mutableListOf(
        async { col.add(runCatching { nominatim(null, near, 6, false, listOfNotNull("street" to listOfNotNull(a.house, a.street).joinToString(" "),
            a.town?.let { "city" to it }, a.postcode?.let { "postalcode" to it })) }) },
        async { col.add(runCatching { geocode(a.text, near, 8) }) },
    )
    // Intézménynév a település körül: teljes név, ha nincs rá találat, egyre rövidebben
    a.extra?.let { e ->
        jobs += async {
            val at = a.town?.let { runCatching { findTown(it) }.getOrNull() } ?: near
            for (c in nameCandidates(e)) {
                val r = runCatching { geocode(listOfNotNull(c, a.town).joinToString(" "), at, 6, local = at != null) }
                col.add(r)
                if (r.getOrNull()?.any(::fits) == true) break
            }
        }
    }
    jobs.awaitAll()
    // A házszám nincs a térképen (sok magyar címnél hiányzik az OSM-ből): az Overpass-ból az utca házai és vonala alapján becsüljük.
    // Ismert szomszéd házszámoknál közéjük / mellé; ha az utcán egy házszám sincs, az utca elejére (a település közepéhez közelebbi vég).
    houseNo(a.house)?.let { n ->
        if (center != null && col.result().none { houseNo(it.house) == n && distanceMeters(center, LatLng(it.lat, it.lng)) < 8000 }) {
            val name = streetCase(a.street)
            val town = townName?.replaceFirstChar { it.uppercase() }
            val ov = runCatching { overpassStreet(name, center, if (a.town != null) 6000 else 4000) }.getOrNull()
            var est = ov?.let { (houses, ways) -> estimateHouse(n, houses) ?: streetStart(ways, center)?.let { it to "az utca eleje" } }
            // Overpass nem érhető el: az utca pontja a településen (Photon / Nominatim)
            if (est == null) est = runCatching { geocode("$name $town", center, 5, local = true) }.getOrNull()
                ?.firstOrNull { norm(it.title).startsWith(norm(name)) && distanceMeters(center, LatLng(it.lat, it.lng)) < 8000 }
                ?.let { LatLng(it.lat, it.lng) to "az utca" }
            est?.let { (p, note) ->
                val addr = listOfNotNull("$name ${a.house}", town).joinToString(", ")
                // Ha a keresésben intézménynév is volt, azzal a névvel jelenik meg (a cím az alcímben)
                val title = a.extra ?: "$name ${a.house}"
                val sub = if (a.extra != null) listOfNotNull(addr, if (note.isEmpty()) null else "becsült").joinToString(" · ")
                    else listOfNotNull(if (note.isEmpty()) null else "Becsült hely ($note)", town).joinToString(" · ")
                col.add(Result.success(listOf(PlaceHit(title, sub, p.lat, p.lng, a.postcode, town, a.house))))
            }
        }
    }
    // Semmi: házszám nélkül az utca a településen, végül a beírt szöveg úgy, ahogy van
    if (col.isEmpty()) col.add(runCatching { geocode(listOfNotNull(a.street, a.town ?: a.postcode).joinToString(" "), near, 8) })
    if (col.isEmpty()) col.add(runCatching { geocode(original, near, 8) })
    ensureActive()
    if (col.answers == 0) error(SEARCH_DOWN)
    col.result()
}

// ───────── Utca vonala és házszámai (Overpass) ─────────
/**
 * Overpass (OSM, nyilvános, kulcs nélkül): a megnevezett utca szakaszai és az utcához rögzített házszámok egy pont körül.
 * Csak akkor hívjuk, ha a keresett házszám nincs meg – a becsléshez.
 */
private suspend fun overpassStreet(name: String, at: LatLng, radiusM: Int): Pair<List<Pair<Int, LatLng>>, List<List<LatLng>>> = geoSlots.withPermit {
    val n = name.replace("\\", "").replace("\"", "")
    val around = String.format(Locale.US, "around:%d,%.5f,%.5f", radiusM, at.lat, at.lng)
    val ql = "[out:json][timeout:10];(way[highway][\"name\"=\"$n\"]($around);nwr[\"addr:street\"=\"$n\"][\"addr:housenumber\"]($around););out geom;"
    // Több nyilvános Overpass-szerver: ha az egyik túlterhelt (429/504), a következő
    var body: String? = null; var lastErr: Exception? = null
    for (server in OVERPASS) {
        val c = URL(server).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("User-Agent", USER_AGENT)
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded"); c.connectTimeout = 5000; c.readTimeout = 12_000
        try {
            c.outputStream.use { it.write(("data=" + URLEncoder.encode(ql, "UTF-8")).toByteArray()) }
            if (c.responseCode == 200) { body = c.inputStream.bufferedReader().use { it.readText() }; break }
            lastErr = java.io.IOException("Overpass HTTP ${c.responseCode}")
        } catch (e: Exception) { lastErr = e } finally { c.disconnect() }
    }
    val text = body ?: throw (lastErr ?: java.io.IOException("Overpass"))
    run {
        val els = JSONObject(text).optJSONArray("elements") ?: org.json.JSONArray()
        val houses = ArrayList<Pair<Int, LatLng>>(); val ways = ArrayList<List<LatLng>>()
        for (i in 0 until els.length()) {
            val e = els.optJSONObject(i) ?: continue
            val tags = e.optJSONObject("tags") ?: JSONObject()
            val geom = e.optJSONArray("geometry")?.let { g -> (0 until g.length()).mapNotNull { k -> g.optJSONObject(k)?.let { LatLng(it.optDouble("lat"), it.optDouble("lon")) } } }
            val point = if (e.has("lat")) LatLng(e.optDouble("lat"), e.optDouble("lon"))
                else geom?.takeIf { it.isNotEmpty() }?.let { g -> LatLng(g.sumOf { it.lat } / g.size, g.sumOf { it.lng } / g.size) }
            val hn = houseNo(tags.optString("addr:housenumber").ifEmpty { null })
            if (hn != null && point != null) houses += hn to point
            else if (tags.has("highway") && geom != null && geom.size >= 2) ways += geom
        }
        houses to ways
    }
}

// ───────── Egy keresés: Photon, tartalék: Nominatim ─────────
/**
 * Egy keresés: Photon (egy újrapróbálással); ha nem érhető el, tartalékként a Nominatim (OSM). Ugyanazok az OSM-adatok,
 * kulcs és fiók nélkül. A Nominatim szabálya szerint legfeljebb 1 kérés / mp.
 */
private suspend fun geocode(q: String, near: LatLng?, limit: Int, local: Boolean = false): List<PlaceHit> = geoSlots.withPermit {
    runCatching { photon(q, near, limit, local) }.recoverCatching { kotlinx.coroutines.delay(400); photon(q, near, limit, local) }
        .getOrElse { nominatim(q, near, limit, local) }
}

private val nominatimLock = kotlinx.coroutines.sync.Mutex()
private var nominatimAt = 0L
/** Nominatim-keresés (szabad szöveg vagy strukturált cím; egyszerre egy kérés, 1 mp-es szünettel). */
private suspend fun nominatim(q: String?, near: LatLng?, limit: Int, local: Boolean, structured: List<Pair<String, String>> = emptyList()): List<PlaceHit> = nominatimLock.withLock {
    val wait = 1100 - (System.currentTimeMillis() - nominatimAt)
    if (wait > 0) kotlinx.coroutines.delay(wait)
    nominatimAt = System.currentTimeMillis()
    val params = buildList {
        if (q != null) add("q" to q) else { addAll(structured); add("countrycodes" to "hu") }
        add("format" to "jsonv2"); add("limit" to "$limit"); add("addressdetails" to "1"); add("accept-language" to "hu")
        if (near != null) {
            val d = if (local) .15 else 1.5    // a település körül szűk, egyébként tág előnyben részesített terület (nem szűrés)
            add("viewbox" to String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f", near.lng - d, near.lat + d, near.lng + d, near.lat - d))
        }
    }.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }
    val c = URL("$NOMINATIM?$params").openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 5000; c.readTimeout = 8000
    try {
        if (c.responseCode != 200) { c.disconnect(); error("A helykereső most nem érhető el.") }
        val arr = org.json.JSONArray(c.inputStream.bufferedReader().use { it.readText() })
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val a = o.optJSONObject("address") ?: JSONObject()
            fun s(k: String) = a.optString(k).trim().takeIf { it.isNotEmpty() }
            val street = listOfNotNull(s("road"), s("house_number")).joinToString(" ").ifEmpty { null }
            val place = s("city") ?: s("town") ?: s("village") ?: s("county")
            val title = o.optString("name").trim().ifEmpty { null } ?: street ?: place ?: return@mapNotNull null
            val sub = listOfNotNull(street.takeIf { it != title }, place.takeIf { it != title }).joinToString(", ").ifEmpty { null }
            PlaceHit(title, sub, o.optString("lat").toDoubleOrNull() ?: return@mapNotNull null, o.optString("lon").toDoubleOrNull() ?: return@mapNotNull null,
                s("postcode"), place, s("house_number"))
        }
    } catch (e: Exception) { c.disconnect(); throw e }   // hibánál bontunk; sikernél a kapcsolat újrahasznosul
}

/** Egy Photon-lekérdezés. [local]: erős helyhez kötés (a megnevezett település körül), a fontosság kevésbé számít. */
private fun photon(q: String, near: LatLng?, limit: Int, local: Boolean = false, placeOnly: Boolean = false, layer: String? = null): List<PlaceHit> {
    val params = buildList {
        add("q" to q); add("limit" to "$limit")
        if (near != null) { add("lat" to String.format(Locale.US, "%.5f", near.lat)); add("lon" to String.format(Locale.US, "%.5f", near.lng)) }
        if (local) { add("zoom" to "13"); add("location_bias_scale" to "0.1") }
        if (layer != null) add("layer" to layer)
        if (placeOnly) { add("osm_tag" to "place:city"); add("osm_tag" to "place:town"); add("osm_tag" to "place:village") }
    }.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }
    val c = URL("$PHOTON?$params").openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 5000; c.readTimeout = 8000
    try {
        if (c.responseCode != 200) { c.disconnect(); error("A helykereső most nem érhető el.") }
        // A választ végigolvassuk és lezárjuk, de a kapcsolatot nem bontjuk: a következő kérés ugyanazt a (TLS) kapcsolatot használja – gyorsabb
        val feats = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("features") ?: return emptyList()
        return (0 until feats.length()).mapNotNull { i ->
            val f = feats.optJSONObject(i) ?: return@mapNotNull null
            val co = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return@mapNotNull null
            val p = f.optJSONObject("properties") ?: JSONObject()
            fun s(k: String) = p.optString(k).trim().takeIf { it.isNotEmpty() }
            val street = listOfNotNull(s("street"), s("housenumber")).joinToString(" ").ifEmpty { null }
            val name = s("name")
            val title = name ?: street ?: s("city") ?: return@mapNotNull null
            val place = s("city") ?: s("town") ?: s("village") ?: s("county")
            val sub = listOfNotNull(street.takeIf { name != null }, place.takeIf { it != title }, s("country").takeIf { it != "Magyarország" }).joinToString(", ").ifEmpty { null }
            PlaceHit(title, sub, co.getDouble(1), co.getDouble(0), s("postcode"), place, s("housenumber"))
        }
    } catch (e: Exception) { c.disconnect(); throw e }
}

// ───────── Település felismerése ─────────
/** A szó valódi település-e (pontos névegyezés, ékezet-függetlenül); ha igen, a középpontja. Gyorsítótárazva: gépelés közben ne kérdezzük újra. */
private val townCache = java.util.concurrent.ConcurrentHashMap<String, Optional<LatLng>>()
/** Település középpontja a nevéből (gyorsítótárazva). */
private suspend fun findTown(word: String): LatLng? {
    // A beépített településtábla (ha betöltődött) azonnal és hálózat nélkül dönt – ami nincs benne, az nem település
    hu.ourplace.app.domain.GazetteerHolder.data?.let { g -> return g.town(word)?.at }
    val key = norm(word)
    townCache[key]?.let { return it.orElse(null) }
    val hit = geoSlots.withPermit { photon(word, null, 3, placeOnly = true) }.firstOrNull { norm(it.title) == key }?.let { LatLng(it.lat, it.lng) }
    if (townCache.size > 200) townCache.clear()
    townCache[key] = Optional.ofNullable(hit)
    return hit
}

// ───────── Térképlinkek (hely a linkből, rövid link kibontása) ─────────
/**
 * Hely a beillesztett / megosztott szövegből, bármelyik térkép- vagy navigációs appból (Google Maps, Waze, Apple, OSM,
 * HERE, Bing, Mapy, Yandex, Sygic, OsmAnd, Plus Code, nyers koordináta). Sorrend: koordináta a szövegben → a link
 * kibontása (bármilyen rövid link, átirányítások követésével) → rövid Plus Code a település alapján → a link / szöveg
 * helynevére keresés → a linken kívüli szövegre keresés. Csak akkor null, ha egyik sem ad helyet.
 */
suspend fun placeFromLink(input: String, near: LatLng?): hu.ourplace.app.domain.CoordHit? {
    val text = hu.ourplace.app.domain.normalizeMapUri(input.trim())
    hu.ourplace.app.domain.parseCoordinates(text)?.let { return it }
    val url = Regex("https?://\\S+").find(text)?.value?.trimEnd('.', ',', ')', ']', '"', '\'')
    val full = url?.let { runCatching { resolveShortLink(it) }.getOrNull() }
    full?.let { hu.ourplace.app.domain.parseCoordinates(it) }?.let { return it }
    // Rövid Plus Code + település („9G8F+6X Várpalota”): a település közepéhez igazítva
    hu.ourplace.app.domain.plusCode(text)?.takeIf { !it.full }?.let { pc ->
        val ref = pc.locality?.let { runCatching { searchPlaces(it, near) }.getOrNull()?.firstOrNull() }?.let { LatLng(it.lat, it.lng) } ?: near
        if (ref != null) hu.ourplace.app.domain.recoverPlusCode(pc.code, ref.lat, ref.lng)?.let { (la, lo) ->
            return hu.ourplace.app.domain.CoordHit(la, lo, listOfNotNull(pc.code, pc.locality).joinToString(" ")) }
    }
    val rest = text.replace(Regex("https?://\\S+"), " ").replace(Regex("\\s+"), " ").trim()
    val name = hu.ourplace.app.domain.linkPlaceQuery(full ?: url, text) ?: rest.takeIf { it.length >= 3 } ?: return null
    // Teljes cím („Név, Település, utca”) → ha így nincs találat: név + település → csak a név
    val parts = name.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val tries = listOfNotNull(name, if (parts.size >= 2) "${parts[0]} ${parts[1]}" else null, parts.firstOrNull(), rest.takeIf { it.length >= 3 }).distinct()
    for (q in tries) {
        val hit = runCatching { searchPlaces(q, near) }.getOrNull()?.firstOrNull() ?: continue
        return hu.ourplace.app.domain.CoordHit(hit.lat, hit.lng, parts.firstOrNull() ?: hit.title)
    }
    return null
}

/**
 * Bármilyen (rövid) link kibontása (maps.app.goo.gl, waze, apple, here, bit.ly, osm.org/go…): csak az átirányításokat követjük (a céloldalt nem töltjük le), a
 * végső cím tartalmazza a koordinátát. Csak akkor hívjuk, ha a felhasználó ilyen linket illesztett be / osztott meg.
 */
suspend fun resolveShortLink(url: String): String = withContext(Dispatchers.IO) {
    var u = url
    repeat(8) {
        if (hu.ourplace.app.domain.parseCoordinates(u) != null && u != url) return@withContext u
        // Előbb HEAD; ha a szerver nem engedi (405/403), GET – a törzset nem olvassuk be
        var loc: String? = null; var code = 0
        for (method in listOf("HEAD", "GET")) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false; c.requestMethod = method; c.setRequestProperty("User-Agent", USER_AGENT)
            c.connectTimeout = 8000; c.readTimeout = 8000
            try { code = c.responseCode; loc = if (code in 300..399) c.getHeaderField("Location") else null } finally { c.disconnect() }
            if (code != 405 && code != 403 && code != 400) break
        }
        if (loc.isNullOrEmpty()) return@withContext u
        u = URL(URL(u), loc).toString()
        // EU-s hozzájárulási oldal: a valódi cím a continue paraméterben – oda nem megyünk tovább
        if (u.contains("consent.google.")) return@withContext hu.ourplace.app.domain.unwrapConsent(u)
    }
    u
}
