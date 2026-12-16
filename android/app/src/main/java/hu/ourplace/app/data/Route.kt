// ══════════════════════════════════════════════════════════════════════════════
// Route.kt — Gyalogút-tervezés
//
// Gyalogos útvonal két pont között az OSRM nyilvános szerverén; csak a felhasználó kérésére hívjuk (a két
// koordináta harmadik félhez kerül).
//
// Részei:
//   • FootRoute – útvonal pontjai és hossza
//   • lookupFootRoute() – lekérés és feldolgozás
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.LatLng
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Gyalogos útvonal: pontok és hossz. */
data class FootRoute(val coords: List<LatLng>, val meters: Double)

/**
 * Gyalogút az úthálózaton (a FOSSGIS nyilvános OSRM demó-szervere, foot profil).
 * Csak a felhasználó kifejezett kérésére hívjuk (gombnyomás): a két koordináta harmadik félnek kerül átadásra.
 */
suspend fun lookupFootRoute(from: LatLng, to: LatLng): FootRoute = withContext(Dispatchers.IO) {
    /** Koordináta „lng,lat” formában (OSRM). */
    fun c(p: LatLng) = String.format(Locale.US, "%.6f,%.6f", p.lng, p.lat)
    val url = "https://routing.openstreetmap.de/routed-foot/route/v1/driving/${c(from)};${c(to)}?overview=full&geometries=geojson&alternatives=false&steps=false"
    val con = URL(url).openConnection() as HttpURLConnection
    con.setRequestProperty("User-Agent", USER_AGENT); con.connectTimeout = 8000; con.readTimeout = 10000
    try {
        val root = JSONObject(con.inputStream.bufferedReader().readText())
        if (root.optString("code") != "Ok") error("nincs útvonal")
        val r = root.getJSONArray("routes").getJSONObject(0)
        val a = r.getJSONObject("geometry").getJSONArray("coordinates")
        val pts = (0 until a.length()).map { i -> a.getJSONArray(i).let { LatLng(it.getDouble(1), it.getDouble(0)) } }
        if (pts.size < 2) error("üres útvonal")
        FootRoute(pts, r.getDouble("distance"))
    } finally { con.disconnect() }
}
