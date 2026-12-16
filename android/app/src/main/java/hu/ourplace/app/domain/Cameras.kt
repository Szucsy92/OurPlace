// ══════════════════════════════════════════════════════════════════════════════
// Cameras.kt — Sebességmérők és sebességhatár (tiszta logika)
//
// A beépített és a tanított fix sebességmérők kezelése: melyik esik az útvonalra (irány és oldal szerint),
// mentés / betöltés (JSON), és a sebességhatár keresése a hossz menti tartományokban.
//
// Részei:
//   • Camera, RouteCamera – mérő és útvonalon lévő mérő
//   • camerasOnRoute – az útvonalra eső mérők (irány, oldal)
//   • addCamera, camerasToJson / camerasFromJson – tanítás, mentés
//   • SpeedSpan, speedLimitAt – sebességhatár a hossz mentén
// ══════════════════════════════════════════════════════════════════════════════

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
val BUILTIN_CAMERAS: List<Camera> = listOf(
    // 2026-12-13, M5: a gombnyomás a mérő után történt, ezért a haladási iránnyal szemben 20 m-rel visszahelyezve
    Camera(LatLng(47.310759, 19.271565), 129.0, 1797156785651),
    Camera(LatLng(47.019260, 19.592339), 144.0, 1797157878333),
    // 2026-12-14, a kimásolt tanított fájlból, változtatás nélkül (a jelölt hely a gombnyomás helye)
    Camera(LatLng(47.018362, 19.593425), 328.0, 1797224621202),   // 06:03
    Camera(LatLng(47.310189, 19.272775), 310.0, 1797225822895),   // 06:23
    Camera(LatLng(47.246181, 18.648572), 251.0, 1797228813751),   // 07:13
    Camera(LatLng(47.173194, 18.469176), 235.0, 1797229312649),   // 07:21
    // 2026-12-14, újabb kimásolt tanított fájl (a fentiek már benne voltak, csak az újak kerültek ide)
    Camera(LatLng(47.030917, 18.269788), 51.0, 1797248084170),
    Camera(LatLng(47.172452, 18.468045), 49.0, 1797248742021),
    Camera(LatLng(47.245823, 18.647753), 72.0, 1797249170934),
    // 2026-12-15, újabb kimásolt tanított fájl; a két előző a mérő után 150 m-rel történt gombnyomás,
    // ezért a haladási iránnyal szemben 150 m-rel visszahelyezve (az irány marad), az utolsó a gombnyomás helyén
    Camera(LatLng(47.421647, 18.885604), 29.0, 1797249910314),   // korábban 47.422826, 18.886569
    Camera(LatLng(47.418139, 18.951727), 316.0, 1797313360012),
    Camera(LatLng(47.342717, 18.790429), 218.0, 1797313933475),
)

/** Beépített + tanított mérők; a beépített 200 m-en belüli, azonos irányú tanítottat felülírja (ne legyen kettős jelzés). */
fun allCameras(learned: List<Camera>): List<Camera> = BUILTIN_CAMERAS + learned.filterNot { l ->
    BUILTIN_CAMERAS.any { b -> distanceMeters(b.at, l.at) < 200 && (b.heading == null || l.heading == null || headingDiff(b.heading, l.heading) < 60) }
}

/** Ismeretlen irányú mérő ennyinél messzebb balra: a szembejövő pályához tartozik (jobbra tartó forgalom). */
private const val CAMERA_LEFT_M = 9.0

/** A pont a `seg` útszakasz haladási irányához képest bal oldalon van-e. */
private fun isLeft(r: NavRoute, seg: Int, p: LatLng): Boolean {
    val i = seg.coerceIn(0, r.points.size - 2); val a = r.points[i]; val z = r.points[i + 1]
    val k = kotlin.math.cos(Math.toRadians(a.lat))
    return (z.lng - a.lng) * k * (p.lat - a.lat) - (z.lat - a.lat) * (p.lng - a.lng) * k > 0
}

/** Egy mérő az útvonalon: helye és távolsága az útvonal elejétől. */
data class RouteCamera(val at: LatLng, val along: Double)

/** Két irány különbsége fokban (0–180). */
fun headingDiff(a: Double, b: Double): Double = abs(((a - b) % 360 + 540) % 360 - 180)

/** Az útvonalra eső, a haladási irányra vonatkozó mérők sorrendben (100 m-en belüli ismétlődés egyszer). */
fun camerasOnRoute(r: NavRoute, all: List<Camera>): List<RouteCamera> {
    val out = ArrayList<RouteCamera>()
    all.map { it to locateOnRoute(r, it.at, null) }
        .filter { (c, s) ->
            val h = c.heading
            s.off <= CAMERA_OFF_M && if (h == null) !(s.off > CAMERA_LEFT_M && isLeft(r, s.seg, c.at))
            else routeBearing(r, s.seg)?.let { headingDiff(it, h) <= 90 } != false
        }
        .sortedBy { it.second.along }
        .forEach { (c, s) -> if (out.isEmpty() || s.along - out.last().along > 100.0) out.add(RouteCamera(c.at, s.along)) }
    return out
}

/** Új tanított mérő felvétele; a 100 m-en belüli, azonos irányú korábbit lecseréli. */
fun addCamera(list: List<Camera>, c: Camera): List<Camera> = list.filterNot {
    distanceMeters(it.at, c.at) < 100 && (it.heading == null || c.heading == null || headingDiff(it.heading, c.heading) < 60)
} + c

/** Tanított mérők exportja JSON-ba. */
fun camerasToJson(list: List<Camera>): String = JSONObject().put("tipus", "OurPlace tanitott traffipaxok").put("verzio", 1)
    .put("kamerak", JSONArray(list.map { c ->
        JSONObject().put("lat", c.at.lat).put("lng", c.at.lng).put("ido", c.at0).apply { c.heading?.let { put("irany", Math.round(it)) } }
    })).toString()

/** Tanított mérők importja JSON-ból. */
fun camerasFromJson(text: String): List<Camera> {
    val a = JSONObject(text).getJSONArray("kamerak")
    return (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
        Camera(LatLng(o.getDouble("lat"), o.getDouble("lng")), if (o.has("irany")) o.getDouble("irany") else null, o.optLong("ido")) } }
}

/** Sebességhatár egy útszakaszon (az útvonal elejétől mért méterekben). */
data class SpeedSpan(val from: Double, val to: Double, val kmh: Int)

/** A sebességhatár az útvonal adott pontján (km/h; ismeretlennél null). */
fun speedLimitAt(spans: List<SpeedSpan>, along: Double): Int? = spans.firstOrNull { along >= it.from && along < it.to }?.kmh
