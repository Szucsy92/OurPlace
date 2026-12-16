// ══════════════════════════════════════════════════════════════════════════════
// Cameras.kt — Fix sebességmérők letöltése
//
// A fix sebességmérők (traffipaxok) és a szintbeli vasúti átjárók letöltése az OpenStreetMapből (Overpass),
// egy terület köré; a navigáció figyelmeztetéseihez.
//
// Részei:
//   • fetchSpeedCameras – fix sebességmérők a terület körül
//   • fetchRailCrossings – szintbeli vasúti átjárók a terület körül
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.LatLng
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** A téglalapba eső mérők (highway=speed_camera). Hiba esetén kivételt dob. */
suspend fun fetchSpeedCameras(south: Double, west: Double, north: Double, east: Double): List<LatLng> =
    fetchOsmNodes("\"highway\"=\"speed_camera\"", south, west, north, east)

/** A téglalapba eső szintbeli vasúti átjárók (railway=level_crossing). Hiba esetén kivételt dob. */
suspend fun fetchRailCrossings(south: Double, west: Double, north: Double, east: Double): List<LatLng> =
    fetchOsmNodes("\"railway\"=\"level_crossing\"", south, west, north, east)

/** OSM-pontok egy címkével egy területen (Overpass, tükörszerverekkel). */
private suspend fun fetchOsmNodes(tag: String, south: Double, west: Double, north: Double, east: Double): List<LatLng> = withContext(Dispatchers.IO) {
    val ql = String.format(Locale.US, "[out:json][timeout:20];node[%s](%.4f,%.4f,%.4f,%.4f);out;", tag, south, west, north, east)
    var last: Exception = java.io.IOException("Overpass")
    for (server in OVERPASS) {
        try {
            val c = URL(server).openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("User-Agent", USER_AGENT)
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded"); c.connectTimeout = 6000; c.readTimeout = 25_000
            try {
                c.outputStream.use { it.write(("data=" + URLEncoder.encode(ql, "UTF-8")).toByteArray()) }
                if (c.responseCode != 200) throw java.io.IOException("Overpass HTTP ${c.responseCode}")
                val root = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                // Időtúllépésnél az Overpass 200-zal, „remark” mezővel és hiányos listával válaszol
                if (root.has("remark")) throw java.io.IOException("Overpass: hiányos válasz")
                val els = root.getJSONArray("elements")
                return@withContext (0 until els.length()).map { els.getJSONObject(it).let { e -> LatLng(e.getDouble("lat"), e.getDouble("lon")) } }
            } finally { c.disconnect() }
        } catch (e: Exception) { last = e }
    }
    throw last
}
