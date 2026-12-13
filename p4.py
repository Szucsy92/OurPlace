base='android/app/src/main/java/hu/ourplace/app/'
def sub(f,a,b):
    s=open(base+f).read(); assert s.count(a)==1,(f,a); open(base+f,'w').write(s.replace(a,b))

open(base+'domain/Cameras.kt','w').write('''// Cameras.kt — Fix sebességmérők és sebességhatár az útvonalon (tiszta logika)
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
''')

open(base+'data/SpeedLimits.kt','w').write('''// SpeedLimits.kt — Sebességhatárok az útvonal egy szakaszán (Valhalla trace_attributes, OSM-adatok)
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
''')

f='location/CameraAlert.kt'
sub(f,'class CameraAlert(private val scope: CoroutineScope, private val onFar: (Double) -> Unit, private val onNear: () -> Unit) {',
'class CameraAlert(private val scope: CoroutineScope, private val learned: () -> List<Camera>, private val onFar: (Double) -> Unit, private val onNear: () -> Unit) {')
sub(f,'    fun reset() {','''    /** Most tanított mérő: erre ne szóljon azonnal, a listát pedig számolja újra. */
    fun taught(at: LatLng) { far.add(at); near.add(at); route = null }

    fun reset() {''')
sub(f,'        job = scope.launch {\n            try {','''        job = scope.launch {
            // A tanított és beépített mérők hálózat nélkül is azonnal élnek
            val own = BUILTIN_CAMERAS + learned()
            onRoute = withContext(Dispatchers.Default) { camerasOnRoute(r, own) }
            try {''')
sub(f,'camerasOnRoute(r, nodes) }\n                onRoute = found','camerasOnRoute(r, own + nodes.map { Camera(it) }) }\n                onRoute = found')

f='location/Navigator.kt'
sub(f,'    private val cameras = CameraAlert(scope,\n','''    private val cameraFile = java.io.File(ctx.filesDir, "tanitott_kamerak.json")
    private val _learnedCams = MutableStateFlow(runCatching { camerasFromJson(cameraFile.readText()) }.getOrDefault(emptyList()))
    val learnedCameras: StateFlow<List<Camera>> = _learnedCams.asStateFlow()
    private fun saveCameras(list: List<Camera>): Boolean = runCatching {
        val tmp = java.io.File(cameraFile.path + ".tmp"); tmp.writeText(camerasToJson(list))
        check(tmp.renameTo(cameraFile)); _learnedCams.value = list
    }.isSuccess

    /** A traffipax-gomb: a mostani helyet és haladási irányt mérőként menti. */
    fun teachCamera() {
        val p = engine.state.value.point
        if (p == null) { toast("warning", "Még nincs meg a helyzeted, a mérőt nem tudtam menteni."); return }
        val a = _active.value
        val heading = engine.travelCourse() ?: a?.let { n -> n.progress?.let { routeBearing(n.route, it.snap.seg) } }
        if (saveCameras(addCamera(_learnedCams.value, Camera(p, heading, System.currentTimeMillis())))) {
            cameras.taught(p); toast("success", "Traffipax mentve (összesen ${_learnedCams.value.size}).")
        } else toast("error", "A mérőt nem sikerült menteni.")
    }
    fun removeCamera(c: Camera) { saveCameras(_learnedCams.value - c) }
    fun camerasExport(): String = camerasToJson(_learnedCams.value)

    // ───────── Sebességhatár az útvonalon ─────────
    private val _speedLimit = MutableStateFlow<Int?>(null)
    val speedLimit: StateFlow<Int?> = _speedLimit.asStateFlow()
    private var limitRoute: NavRoute? = null; private var limitSpans: List<SpeedSpan> = emptyList()
    private var limitUntil = 0.0; private var limitNext = 0L; private var limitJob: Job? = null
    private fun resetLimit() { limitJob?.cancel(); limitRoute = null; limitSpans = emptyList(); limitNext = 0; _speedLimit.value = null }
    private fun updateLimit(r: NavRoute, snap: Snap) {
        if (r !== limitRoute) { resetLimit(); limitRoute = r; limitUntil = 0.0 }
        _speedLimit.value = speedLimitAt(limitSpans, snap.along)
        val now = System.currentTimeMillis()
        if (snap.along < limitUntil - 3000 || now < limitNext || limitJob?.isActive == true) return
        limitNext = now + 30_000                                   // a nyilvános szervert nem terheljük sűrűbben
        val from = snap.seg.coerceIn(0, r.points.size - 2)
        var to = from + 1; while (to < r.points.size - 1 && r.cum[to] - r.cum[from] < 25_000) to++
        limitJob = scope.launch {
            try {
                limitSpans = hu.ourplace.app.data.fetchSpeedLimits(r.points.subList(from, to + 1), r.cum[from])
                limitUntil = if (to == r.points.size - 1) Double.MAX_VALUE else r.cum[to]
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
    }

    private val cameras = CameraAlert(scope, { _learnedCams.value },
''')
sub(f,'if (prefs.value.navVoice) scope.launch { playPlop(scope); delay(400); say("Kamera van az úton.") }','if (prefs.value.navVoice) playPlop(scope)')
sub(f,'        cameras.reset()\n','        cameras.reset()\n        resetLimit()\n')
sub(f,'        _active.value = null; notifText.value = null; navNotif.value = null\n','        _active.value = null; notifText.value = null; navNotif.value = null\n        resetLimit()\n')
sub(f,'        val limit = offRouteLimit(acc, speed)\n','        val limit = offRouteLimit(acc, speed)\n        if (snap.off <= limit && a.vehicle == Vehicle.CAR) updateLimit(r, snap) else _speedLimit.value = null\n')

f='ui/Training.kt'
sub(f,'/** A Beállítások → Betanított útvonalak nézet. */','''/** Traffipax-tanító gomb (kamera ikon). */
@Composable
fun CameraButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp).glass(shape = CircleShape).clip(CircleShape).press(onClick = onClick), contentAlignment = Alignment.Center) {
        LIcon("camera", size = 20.dp, tint = pal.foreground)
    }
}

/** Sebességhatár-tábla: fehér kör, piros szegély, fekete szám. */
@Composable
fun SpeedLimitSign(kmh: Int, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp).clip(CircleShape).background(Color(0xFFD50000)).padding(5.dp).clip(CircleShape).background(Color.White),
        contentAlignment = Alignment.Center) {
        Txt("$kmh", size = if (kmh >= 100) 15f else 18f, weight = 800, color = Color.Black)
    }
}

/** A Beállítások → Betanított útvonalak nézet. */''')
sub(f,'            if (list.isEmpty()) Txt("Még nincs betanított útvonal."','''            val cams by g.navigator.learnedCameras.collectAsState()
            Txt("Tanított traffipaxok (${cams.size})", size = 13f, weight = 600)
            if (cams.isNotEmpty()) TextBtn("Mind másolása", { copy("Traffipaxok", g.navigator.camerasExport()) }, Modifier.fillMaxWidth(), variant = Variant.Outline, small = true, icon = "copy")
            cams.asReversed().forEach { c ->
                Row(Modifier.fillMaxWidth().glassInset().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Txt(String.format(java.util.Locale.US, "%.5f, %.5f", c.at.lat, c.at.lng) + " · " + formatDateTime(c.at0), Modifier.weight(1f), size = 12f)
                    IconBtn("trash-2", "Törlés", { g.navigator.removeCamera(c) }, size = 36.dp, tint = pal.mutedForeground)
                }
            }
            if (list.isEmpty()) Txt("Még nincs betanított útvonal."''')

f='ui/MapScreen.kt'
sub(f,'val returnOffer by g.navigator.returnOffer.collectAsState()\n','val returnOffer by g.navigator.returnOffer.collectAsState()\n    val speedLimit by g.navigator.speedLimit.collectAsState()\n')
sub(f,'                // Útvonaltervező buborék (jobbra lent)','''                // Sebességhatár: balra lent, a járműválasztó buborék fölött
                if (navActive != null && !stepsPanelOpen) speedLimit?.let { SpeedLimitSign(it, Modifier.align(Alignment.BottomStart).padding(bottom = 16.dp + 48.dp + 10.dp + mapInBottom, start = 12.dp)) }
                // Útvonaltervező buborék (jobbra lent)''')
sub(f,'Modifier.align(Alignment.BottomEnd).padding(bottom = barH + 8.dp + mapInBottom, end = 12.dp))\n','''Modifier.align(Alignment.BottomEnd).padding(bottom = barH + 8.dp + mapInBottom, end = 12.dp))
                    CameraButton({ g.navigator.teachCamera() }, Modifier.align(Alignment.BottomEnd).padding(bottom = barH + 8.dp + 48.dp + 8.dp + mapInBottom, end = 12.dp))
''')
sub(f,'padding(bottom = barH + 8.dp + 48.dp + 8.dp + mapInBottom, start = 12.dp, end = 12.dp).fillMaxWidth())','padding(bottom = barH + 8.dp + 48.dp + 8.dp + 56.dp + mapInBottom, start = 12.dp, end = 12.dp).fillMaxWidth())')
