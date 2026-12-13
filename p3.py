base='android/app/src/main/java/hu/ourplace/app/'
def sub(f,a,b):
    s=open(base+f).read(); assert s.count(a)==1,(f,a); open(base+f,'w').write(s.replace(a,b))
open(base+'domain/Cameras.kt','w').write('''// Cameras.kt — Fix sebességmérők az útvonalon (tiszta logika)
package hu.ourplace.app.domain

const val CAMERA_FAR_M = 1000.0     // első jelzés
const val CAMERA_NEAR_M = 200.0     // hangjelzés + „Kamera van az úton”
private const val CAMERA_OFF_M = 35.0

/** Egy mérő az útvonalon: helye és távolsága az útvonal elejétől. */
data class RouteCamera(val at: LatLng, val along: Double)

/** Az útvonalra eső mérők sorrendben (a 100 m-en belüli ismétlődések, pl. sávonkénti pontok, egyszer). */
fun camerasOnRoute(r: NavRoute, all: List<LatLng>): List<RouteCamera> {
    val out = ArrayList<RouteCamera>()
    all.map { it to locateOnRoute(r, it, null) }.filter { it.second.off <= CAMERA_OFF_M }.sortedBy { it.second.along }
        .forEach { (p, s) -> if (out.isEmpty() || s.along - out.last().along > 100.0) out.add(RouteCamera(p, s.along)) }
    return out
}
''')
open(base+'data/Cameras.kt','w').write('''// Cameras.kt — Fix sebességmérők letöltése (OpenStreetMap, Overpass)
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
suspend fun fetchSpeedCameras(south: Double, west: Double, north: Double, east: Double): List<LatLng> = withContext(Dispatchers.IO) {
    val ql = String.format(Locale.US, "[out:json][timeout:20];node[\\\\"highway\\\\"=\\\\"speed_camera\\\\"](%.4f,%.4f,%.4f,%.4f);out;", south, west, north, east)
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
''')
open(base+'location/CameraAlert.kt','w').write('''// CameraAlert.kt — Figyelmeztetés fix sebességmérőre navigáció közben
package hu.ourplace.app.location

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import hu.ourplace.app.data.fetchSpeedCameras
import hu.ourplace.app.domain.*
import kotlinx.coroutines.*
import kotlin.math.*

class CameraAlert(private val scope: CoroutineScope, private val onFar: (Double) -> Unit, private val onNear: () -> Unit) {
    private var route: NavRoute? = null
    private var onRoute: List<RouteCamera> = emptyList()
    private var area: DoubleArray? = null                  // a letöltött terület: dél, nyugat, észak, kelet
    private var nodes: List<LatLng> = emptyList()
    private var job: Job? = null
    private var retryAt = 0L
    private val far = HashSet<LatLng>(); private val near = HashSet<LatLng>()

    fun reset() { job?.cancel(); route = null; onRoute = emptyList(); retryAt = 0; far.clear(); near.clear() }

    fun update(r: NavRoute, along: Double) {
        if (r !== route) { job?.cancel(); route = r; onRoute = emptyList(); retryAt = 0; load(r) }
        else if (retryAt > 0 && System.currentTimeMillis() > retryAt) { retryAt = 0; load(r) }
        val c = onRoute.firstOrNull { it.along - along > 0 } ?: return
        val d = c.along - along
        if (d <= CAMERA_NEAR_M) { far.add(c.at); if (near.add(c.at)) onNear() }
        else if (d <= CAMERA_FAR_M && far.add(c.at)) onFar(d)
    }

    private fun load(r: NavRoute) {
        val s = r.points.minOf { it.lat } - .01; val w = r.points.minOf { it.lng } - .01
        val n = r.points.maxOf { it.lat } + .01; val e = r.points.maxOf { it.lng } + .01
        job = scope.launch {
            try {
                val a = area
                if (a == null || s < a[0] || w < a[1] || n > a[2] || e > a[3]) {
                    nodes = fetchSpeedCameras(s, w, n, e); area = doubleArrayOf(s, w, n, e)
                }
                val found = withContext(Dispatchers.Default) { camerasOnRoute(r, nodes) }
                onRoute = found
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                retryAt = System.currentTimeMillis() + 60_000
            }
        }
    }
}

/** Tompa, lefelé ívelő „putty” hang (kb. 0,3 mp), hangfájl nélkül előállítva. */
fun playPlop(scope: CoroutineScope) {
    scope.launch(Dispatchers.Default) {
        runCatching {
            val rate = 44100; val n = rate * 3 / 10
            var phase = 0.0
            val pcm = ShortArray(n) { i ->
                val t = i.toDouble() / n
                phase += 2 * PI * (300 + 260 * (1 - t).pow(2)) / rate
                val env = min(1.0, t / .06) * (1 - t).pow(2)
                (sin(phase) * env * 0.8 * Short.MAX_VALUE).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            try { track.write(pcm, 0, n); track.play(); delay(450) } finally { track.release() }
        }
    }
}
''')
f='location/Navigator.kt'
sub(f,'    // ───────── Kedvenc helyek, parkoló, előzmények ─────────','''    // ───────── Fix sebességmérők ─────────
    private val cameras = CameraAlert(scope,
        onFar = { d ->
            cues.tryEmit(NavCue("camera", "Sebességmérés várható ${fmtDist(d)} múlva"))
            say("Sebességmérés várható ${spokenDist(d)}.")
        },
        onNear = {
            cues.tryEmit(NavCue("camera", "Kamera van az úton"))
            if (prefs.value.navVoice) scope.launch { playPlop(scope); delay(400); say("Kamera van az úton.") }
        })

    // ───────── Kedvenc helyek, parkoló, előzmények ─────────''')
sub(f,'        resetOffer()\n        engine.setNavigating(true)','        resetOffer()\n        cameras.reset()\n        engine.setNavigating(true)')
sub(f,'        val pr = calibrate(r, progressOn(r, snap), now)\n','        val pr = calibrate(r, progressOn(r, snap), now)\n        if (snap.off <= limit && (a.vehicle == Vehicle.CAR || a.vehicle == Vehicle.TRUCK)) cameras.update(r, snap.along)\n')
