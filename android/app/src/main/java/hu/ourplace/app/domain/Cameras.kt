// Cameras.kt — Fix sebességmérők és sebességhatár az útvonalon (tiszta logika)
package hu.ourplace.app.domain

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

const val CAMERA_FAR_M = 1000.0     // első jelzés
const val CAMERA_NEAR_M = 200.0     // hangjelzés + felirat
private const val CAMERA_OFF_M = 35.0

/** Egy mérő. `heading`: a haladási irány, amelyre vonatkozik (null: mindkét irány); `at0`: a tanítás ideje. */
data class Camera(val at: LatLng, val heading: Double? = null, val at0: Long = 0)

/** Az alkalmazásba beépített, korábban tanított mérők (a kimásolt fájl tartalma ide kerülhet). */
val BUILTIN_CAMERAS: List<Camera> = emptyList()

/** Egy mérő az útvonalon: helye és távolsága az útvonal elejétől. */
data class RouteCamera(val at: LatLng, val along: Double)

fun headingDiff(a: Double, b: Double): Double = abs(((a - b) % 360 + 540) % 360 - 180)

/** Az útvonalra eső, a haladási irányra vonatkozó mérők sorrendben (100 m-en belüli ismétlődés egyszer). */
fun camerasOnRoute(r: NavRoute, all: List<Camera>): List<RouteCamera> {
    val out = ArrayList<RouteCamera>()
    all.map { it to locateOnRoute(r, it.at, null) }
        .filter { (c, s) -> s.off <= CAMERA_OFF_M && c.heading.let { h -> h == null || routeBearing(r, s.seg)?.let { headingDiff(it, h) <= 90 } != false } }
        .sortedBy { it.second.along }
        .forEach { (c, s) -> if (out.isEmpty() || s.along - out.last().along > 100.0) out.add(RouteCamera(c.at, s.along)) }
    return out
}

/** Új tanított mérő felvétele; a 100 m-en belüli, azonos irányú korábbit lecseréli. */
fun addCamera(list: List<Camera>, c: Camera): List<Camera> = list.filterNot {
    distanceMeters(it.at, c.at) < 100 && (it.heading == null || c.heading == null || headingDiff(it.heading, c.heading) < 60)
} + c

fun camerasToJson(list: List<Camera>): String = JSONObject().put("tipus", "OurPlace tanitott traffipaxok").put("verzio", 1)
    .put("kamerak", JSONArray(list.map { c ->
        JSONObject().put("lat", c.at.lat).put("lng", c.at.lng).put("ido", c.at0).apply { c.heading?.let { put("irany", Math.round(it)) } }
    })).toString()

fun camerasFromJson(text: String): List<Camera> {
    val a = JSONObject(text).getJSONArray("kamerak")
    return (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
        Camera(LatLng(o.getDouble("lat"), o.getDouble("lng")), if (o.has("irany")) o.getDouble("irany") else null, o.optLong("ido")) } }
}

/** Sebességhatár egy útszakaszon (az útvonal elejétől mért méterekben). */
data class SpeedSpan(val from: Double, val to: Double, val kmh: Int)

fun speedLimitAt(spans: List<SpeedSpan>, along: Double): Int? = spans.firstOrNull { along >= it.from && along < it.to }?.kmh
