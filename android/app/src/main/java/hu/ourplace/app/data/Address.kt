// ══════════════════════════════════════════════════════════════════════════════
// Address.kt — Címkeresés (fordított geokódolás)
//
// Koordináta → utcanév/házszám az OSM Nominatimon; csak beleegyezés után, gyorsítótárral és a szolgáltató 1
// kérés/mp korlátjával.
//
// Részei:
//   • AddressInfo, NoAddress – eredmény és „nincs adat” jelzés
//   • Gyorsítótár (6 m, 10 perc – szomszéd házszámot ne adjon vissza)
//   • lookupAddress() – sorba állított, újrapróbáló lekérés
//   • fetchAddress() – a válasz cím-szöveggé alakítása (főutak, autópályák külön)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.LatLng
import hu.ourplace.app.domain.distanceMeters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Cím: fő sor és közelség („X utca 5” · „Y közelében”); a naplóhoz külön az utca (házszám nélkül) és a település. */
data class AddressInfo(val title: String, val near: String?, val road: String? = null, val town: String? = null)

/** A helyhez nincs adat (nem átmeneti hiba): ugyanott nem próbáljuk újra. */
class NoAddress(msg: String) : Exception(msg)

/** Gyorsítótárazott cím (hely és idő szerint). */
private class CachedAddress(val at: LatLng, val time: Long, val info: AddressInfo)
private val addrCache = ArrayList<CachedAddress>()
private const val CACHE_RADIUS_M = 6.0
private val addrMutex = Mutex()          // egyszerre egy kérés, és legalább 1,1 mp köz köztük (a Nominatim 1 kérés/mp-et enged)
private var addrLastCall = 0L

/** Gyorsítótárból (6 m-en belül, 10 percig) azonnal; nem hív hálózatot. A szomszéd telek ~15–25 m, ezért a régi 25 m-es sugár másik házszámot is visszaadott. */
fun cachedAddress(lat: Double, lng: Double, radius: Double = CACHE_RADIUS_M): AddressInfo? = synchronized(addrCache) {
    val now = System.currentTimeMillis(); val p = LatLng(lat, lng)
    addrCache.lastOrNull { now - it.time < 10 * 60_000L && distanceMeters(it.at, p) < radius }?.info
}

/** Csak a felhasználó beleegyezése után hívjuk: a koordináta harmadik félnek (OSM Nominatim) kerül átadásra. Átmeneti hibánál háromszor próbálkozik. */
suspend fun lookupAddress(lat: Double, lng: Double, radius: Double = CACHE_RADIUS_M): AddressInfo {
    cachedAddress(lat, lng, radius)?.let { return it }
    return addrMutex.withLock {
        cachedAddress(lat, lng, radius)?.let { return@withLock it }   // közben más már lekérte
        var last: Exception? = null
        for (attempt in 0 until 3) {
            val wait = 1100 - (System.currentTimeMillis() - addrLastCall)
            if (wait > 0) delay(wait)
            addrLastCall = System.currentTimeMillis()
            try {
                val info = fetchAddress(lat, lng)
                synchronized(addrCache) { addrCache.add(CachedAddress(LatLng(lat, lng), System.currentTimeMillis(), info)); while (addrCache.size > 30) addrCache.removeAt(0) }
                return@withLock info
            } catch (e: NoAddress) { throw e }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { last = e; if (attempt < 2) delay(1500L * (attempt + 1)) }
        }
        throw last ?: IllegalStateException("hiba")
    }
}

/** Fordított geokódolás (Nominatim): koordináta → cím. */
private suspend fun fetchAddress(lat: Double, lng: Double): AddressInfo = withContext(Dispatchers.IO) {
    val q = mapOf("format" to "jsonv2", "lat" to lat.toString(), "lon" to lng.toString(), "zoom" to "18", "accept-language" to "hu", "addressdetails" to "1", "extratags" to "1")
        .entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
    val c = URL("https://nominatim.openstreetmap.org/reverse?$q").openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", USER_AGENT); c.connectTimeout = 8000; c.readTimeout = 8000
    val root = try {
        if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
        JSONObject(c.inputStream.bufferedReader().readText())
    } finally { c.disconnect() }
    val a = root.optJSONObject("address") ?: throw NoAddress("nincs találat")
    /** Rövidített, üres nélküli szövegmező a válaszból. */
    fun s(o: JSONObject?, k: String) = o?.optString(k)?.trim()?.takeIf { it.isNotEmpty() }?.take(120)
    val extra = root.optJSONObject("extratags")
    val ref = s(extra, "ref")?.split(";")?.first()?.trim()
    val kind = root.optString("type")
    val motorway = kind == "motorway" || kind == "motorway_link"
    val major = motorway || kind == "trunk" || kind == "trunk_link" || kind == "primary"
    val road = s(a, "road") ?: s(a, "pedestrian") ?: s(a, "footway") ?: s(a, "neighbourhood") ?: s(root, "name") ?: s(a, "village")
    var title = road
    if (major && ref != null) title = if (motorway) (if (road != null && Regex("autópálya", RegexOption.IGNORE_CASE).containsMatchIn(road)) road else "$ref autópálya")
    else if (ref.all { it.isDigit() }) "$ref. sz. főút" else ref
    if (title == null) throw NoAddress("nincs útnév")
    if (Regex("^\\d{1,5}$").matches(title)) title = "$title. sz. út"
    val street = title                                   // a naplóhoz: utca házszám nélkül
    val number = s(a, "house_number")
    if (number != null && !major) title = "$title $number"
    val place = s(a, "city") ?: s(a, "town") ?: s(a, "village") ?: s(a, "hamlet") ?: s(a, "municipality") ?: s(a, "suburb") ?: s(a, "county")
    AddressInfo(title, if (place != null && !title.contains(place)) "$place közelében" else null, street, place)
}
