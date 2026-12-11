// ══════════════════════════════════════════════════════════════════════════════
// Routing.kt — Útvonaltervezés és helykeresés (hálózat)
//
// Útvonal: a FOSSGIS nyilvános Valhalla-szervere (ha nem érhető el: tartalékként a FOSSGIS OSRM-szervere) (OSM-adatok; autó, teherautó a méret/tömeg-korlátozásokkal,
// gyalog, kerékpár; fizetős utak kerülése; alternatívák; magyar utasítások). Helykeresés: Photon (komoot, OSM).
// Mindkettő csak a felhasználó kérésére hív (tervezés, újratervezés, gépelés): a koordináták és a keresett szöveg
// ehhez a két szolgáltatóhoz kerülnek. Nincs kulcs, nincs fiók.
//
// Részei:
//   • fetchRoutes – útvonal(ak) lekérése
//   • PlaceHit / searchPlaces – helykeresés gépelés közben
//   • resolveShortLink – rövid Google Maps-link kibontása (csak az átirányítást követi)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.LatLng
import hu.ourplace.app.domain.NavRoute
import hu.ourplace.app.domain.RouteOptions
import hu.ourplace.app.domain.parseValhalla
import hu.ourplace.app.domain.parseOsrm
import hu.ourplace.app.domain.Vehicle
import hu.ourplace.app.domain.valhallaRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

private const val VALHALLA = "https://valhalla1.openstreetmap.de/route"
private const val PHOTON = "https://photon.komoot.io/api/"
private const val OSRM = "https://routing.openstreetmap.de"

/**
 * Útvonal(ak) a megállókon át; az első elem a javasolt, utána az alternatívák (csak két pontnál). Elsőként a Valhalla
 * (kétszer próbálva); ha nem érhető el, tartalékként a FOSSGIS OSRM-szervere (autó / kerékpár / gyalog; teherautónál
 * autós útvonal, korlátozások nélkül – ezt a `fallbackNote` jelzi).
 */
suspend fun fetchRoutes(stops: List<LatLng>, o: RouteOptions, alternates: Int = 2, heading: Double? = null): List<NavRoute> = withContext(Dispatchers.IO) {
    require(stops.size >= 2)
    var netErr: Exception? = null
    for (attempt in 0 until 2) {
        try { fallbackNote = null; return@withContext valhalla(stops, o, alternates, heading) }
        catch (e: java.io.IOException) { netErr = e; if (attempt == 0) kotlinx.coroutines.delay(800) }
    }
    // A Valhalla nem érhető el (időtúllépés, hálózati hiba): tartalék
    try {
        val r = osrm(stops, o, alternates > 0 && stops.size == 2)
        fallbackNote = when {
            o.vehicle == Vehicle.TRUCK -> "A fő tervező most nem érhető el: autós útvonal, a teherautó-korlátozások NINCSENEK figyelembe véve."
            else -> "A fő tervező most nem érhető el: tartalék útvonaltervezővel számolva."
        }
        r
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        error("Az útvonaltervező most nem érhető el. Ellenőrizd a netet, és próbáld újra." + if (netErr != null) "" else "")
    }
}

/** Utolsó tervezés megjegyzése (pl. tartalék szerverrel készült); null, ha a fő tervező válaszolt. */
@Volatile var fallbackNote: String? = null

private fun valhalla(stops: List<LatLng>, o: RouteOptions, alternates: Int, heading: Double?): List<NavRoute> {
    val body = valhallaRequest(stops, o, alternates, heading).toString().toByteArray()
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

private fun osrm(stops: List<LatLng>, o: RouteOptions, alternatives: Boolean): List<NavRoute> {
    val prof = when (o.vehicle) { Vehicle.BIKE -> "routed-bike" to "bike"; Vehicle.FOOT -> "routed-foot" to "foot"; else -> "routed-car" to "driving" }
    val coords = stops.joinToString(";") { String.format(Locale.US, "%.6f,%.6f", it.lng, it.lat) }
    fun get(exclude: Boolean): Pair<Int, String> {
        val url = "$OSRM/${prof.first}/route/v1/${prof.second}/$coords?overview=false&steps=true&geometries=polyline6&alternatives=$alternatives" +
            if (exclude) "&exclude=toll" else ""
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 8000; c.readTimeout = 20_000
        try { val code = c.responseCode; return code to ((if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "") } finally { c.disconnect() }
    }
    val wantExclude = o.avoidTolls && (o.vehicle == Vehicle.CAR || o.vehicle == Vehicle.TRUCK)
    var (code, text) = get(wantExclude)
    if (code == 400 && wantExclude) { val r = get(false); code = r.first; text = r.second }      // a szerver nem ismeri a kizárást
    if (code !in 200..299) throw java.io.IOException("OSRM HTTP $code")
    return parseOsrm(JSONObject(text)).sortedWith(compareBy<NavRoute>({ Math.round(it.timeS / 30.0) }, { it.lengthM })).ifEmpty { error("Nincs útvonal.") }
}

/** Keresési találat: név, kiegészítés (utca, település), hely. */
data class PlaceHit(val title: String, val subtitle: String?, val lat: Double, val lng: Double)

/** Helykeresés (Photon) a megadott pont közelébe súlyozva. */
suspend fun searchPlaces(q: String, near: LatLng?): List<PlaceHit> = withContext(Dispatchers.IO) {
    val params = buildList {
        add("q" to q); add("limit" to "8")
        if (near != null) { add("lat" to String.format(Locale.US, "%.5f", near.lat)); add("lon" to String.format(Locale.US, "%.5f", near.lng)) }
    }.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }
    val c = URL("$PHOTON?$params").openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 8000; c.readTimeout = 8000
    try {
        if (c.responseCode != 200) error("A helykereső most nem érhető el.")
        val feats = JSONObject(c.inputStream.bufferedReader().readText()).optJSONArray("features") ?: return@withContext emptyList()
        (0 until feats.length()).mapNotNull { i ->
            val f = feats.optJSONObject(i) ?: return@mapNotNull null
            val co = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return@mapNotNull null
            val p = f.optJSONObject("properties") ?: JSONObject()
            fun s(k: String) = p.optString(k).trim().takeIf { it.isNotEmpty() }
            val street = listOfNotNull(s("street"), s("housenumber")).joinToString(" ").ifEmpty { null }
            val name = s("name")
            val title = name ?: street ?: s("city") ?: return@mapNotNull null
            val place = s("city") ?: s("town") ?: s("village") ?: s("county")
            val sub = listOfNotNull(street.takeIf { name != null }, place.takeIf { it != title }, s("country").takeIf { it != "Magyarország" }).joinToString(", ").ifEmpty { null }
            PlaceHit(title, sub, co.getDouble(1), co.getDouble(0))
        }.distinctBy { "${it.title}|${it.subtitle}" }
    } finally { c.disconnect() }
}

/**
 * Rövid térképlink (maps.app.goo.gl) kibontása: csak az átirányításokat követjük (a céloldalt nem töltjük le), a
 * végső cím tartalmazza a koordinátát. Csak akkor hívjuk, ha a felhasználó ilyen linket illesztett be / osztott meg.
 */
suspend fun resolveShortLink(url: String): String = withContext(Dispatchers.IO) {
    var u = url
    repeat(6) {
        val c = URL(u).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false; c.requestMethod = "HEAD"; c.setRequestProperty("User-Agent", USER_AGENT)
        c.connectTimeout = 8000; c.readTimeout = 8000
        try {
            val loc = if (c.responseCode in 300..399) c.getHeaderField("Location") else null
            if (loc.isNullOrEmpty()) return@withContext u
            u = URL(URL(u), loc).toString()
            if (hu.ourplace.app.domain.parseCoordinates(u) != null) return@withContext u
        } finally { c.disconnect() }
    }
    u
}
