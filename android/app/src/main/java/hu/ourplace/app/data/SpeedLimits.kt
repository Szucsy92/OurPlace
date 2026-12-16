// ══════════════════════════════════════════════════════════════════════════════
// SpeedLimits.kt — Sebességhatárok az útvonalon
//
// Az útvonal egy szakaszának sebességhatárai a Valhalla trace_attributes szolgáltatásából (OSM-adatok);
// a navigációs sávban látszó „max. km/h” táblához.
//
// Részei:
//   • fetchSpeedLimits – a szakasz sebességhatárai (hossz menti tartományok)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import hu.ourplace.app.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** `offset`: a szakasz első pontjának távolsága az útvonal elejétől. Ismeretlen határnál nincs elem. */
suspend fun fetchSpeedLimits(points: List<LatLng>, offset: Double): List<SpeedSpan> = withContext(Dispatchers.IO) {
    val body = JSONObject().put("encoded_polyline", encodePolyline(points, 6)).put("costing", "auto").put("shape_match", "walk_or_snap")
        .put("filters", JSONObject().put("action", "include")
            .put("attributes", JSONArray(listOf("edge.speed_limit", "edge.begin_shape_index", "edge.end_shape_index", "shape"))))
        .toString().toByteArray()
    val c = URL("https://valhalla1.openstreetmap.de/trace_attributes").openConnection() as HttpURLConnection
    c.requestMethod = "POST"; c.doOutput = true
    c.setRequestProperty("User-Agent", USER_AGENT); c.setRequestProperty("Content-Type", "application/json")
    c.connectTimeout = 6000; c.readTimeout = 15_000
    try {
        c.outputStream.use { it.write(body) }
        if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
        val root = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val shape = decodePolyline(root.getString("shape"), 6)
        val cum = DoubleArray(shape.size); for (i in 1 until shape.size) cum[i] = cum[i - 1] + distanceMeters(shape[i - 1], shape[i])
        val edges = root.getJSONArray("edges")
        (0 until edges.length()).mapNotNull { i ->
            val e = edges.getJSONObject(i)
            val v = e.optInt("speed_limit", 0)                       // hiányzik vagy "unlimited": 0
            val a = e.optInt("begin_shape_index", -1); val b = e.optInt("end_shape_index", -1)
            if (v !in 5..150 || a !in shape.indices || b !in shape.indices) null else SpeedSpan(offset + cum[a], offset + cum[b], v)
        }
    } finally { c.disconnect() }
}
