// ══════════════════════════════════════════════════════════════════════════════
// CameraAlert.kt — Sebességmérő-figyelmeztetés navigáció közben
//
// Navigáció közben az útvonalon előttünk lévő fix sebességmérők figyelése: 1 km-nél első, 200 m-nél hangos jelzés;
// a térképen jelölők az útvonal mérőinél; rövid jelzőhangok.
//
// Részei:
//   • RouteCameraMarks – a mérők jelölői a térképen (útvonal szerint)
//   • CameraAlert – távolság-figyelés, jelzések, tanítás után némítás
//   • playPlop, playDeparture – rövid hangjelzések (AudioTrack)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import hu.ourplace.app.data.fetchSpeedCameras
import hu.ourplace.app.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.withLock
import kotlin.math.*

private const val MUTE_RADIUS_M = 150.0

/** Közös OSM-mérő gyorsítótár: a térképes jelölés és a figyelmeztetés ugyanazt a letöltést használja (nem kérdezünk kétszer). */
internal object CameraNodes {
    private val lock = kotlinx.coroutines.sync.Mutex()
    private var area: DoubleArray? = null
    private var nodes: List<LatLng> = emptyList()
    /** Mérők egy területen (gyorsítótárazva, egyszerre egy letöltés). */
    suspend fun forBox(s: Double, w: Double, n: Double, e: Double): List<LatLng> = lock.withLock {
        val a = area
        if (a == null || s < a[0] || w < a[1] || n > a[2] || e > a[3]) { nodes = fetchSpeedCameras(s, w, n, e); area = doubleArrayOf(s, w, n, e) }
        nodes
    }
}

/** A megjelenített útvonal mérői a térképre: a beépített, a tanított és az OSM-ből letöltött mérők (az utóbbiak hálózat nélkül kimaradnak). */
class RouteCameraMarks(scope: CoroutineScope, learned: kotlinx.coroutines.flow.StateFlow<List<Camera>>, route: kotlinx.coroutines.flow.Flow<NavRoute?>) {
    private val _marks = kotlinx.coroutines.flow.MutableStateFlow<List<RouteCamera>>(emptyList())
    val marks: kotlinx.coroutines.flow.StateFlow<List<RouteCamera>> = _marks
    init {
        scope.launch {
            kotlinx.coroutines.flow.combine(route.distinctUntilChanged { a, b -> a === b }, learned) { r, l -> r to l }.collectLatest { (r, l) ->
                if (r == null) { _marks.value = emptyList(); return@collectLatest }
                val own = allCameras(l)
                _marks.value = withContext(Dispatchers.Default) { camerasOnRoute(r, own) }
                val s = r.points.minOf { it.lat } - .01; val w = r.points.minOf { it.lng } - .01
                val n = r.points.maxOf { it.lat } + .01; val e = r.points.maxOf { it.lng } + .01
                var tries = 0
                while (true) {
                    try {
                        val nodes = CameraNodes.forBox(s, w, n, e)
                        _marks.value = withContext(Dispatchers.Default) { camerasOnRoute(r, own + nodes.map { Camera(it) }) }
                        break
                    } catch (ex: Exception) {
                        if (ex is CancellationException) throw ex
                        if (++tries >= 3) break
                        delay(30_000)
                    }
                }
            }
        }
    }
}

/** Sebességmérő-figyelés navigáció közben: 1 km-nél első, 200 m-nél hangos jelzés. */
class CameraAlert(private val scope: CoroutineScope, private val learned: () -> List<Camera>, private val onFar: (Double) -> Unit, private val onNear: () -> Unit) {
    private var route: NavRoute? = null
    private var onRoute: List<RouteCamera> = emptyList()
    private var job: Job? = null
    private var retryAt = 0L
    private val far = HashSet<LatLng>(); private val near = HashSet<LatLng>()

    /** A navigáció alatt tanított pontok: a 150 m-en belüli, már ismert mérők (pl. a térképről betöltött, kissé máshol álló) ne szóljanak rá. */
    private val muted = ArrayList<LatLng>()
    /** Némítva van-e ez a mérő (tanítás után a közelében nem jelez). */
    private fun isMuted(p: LatLng) = muted.any { it == p || distanceMeters(it, p) < MUTE_RADIUS_M }

    /** Most tanított mérő: erre és a mellette (150 m-en belül) lévő ismert mérőkre ne szóljon azonnal, a listát pedig számolja újra. */
    fun taught(at: LatLng) { far.add(at); near.add(at); muted.add(at); route = null }

    /** Alaphelyzet (navigáció vége). */
    fun reset() { job?.cancel(); route = null; onRoute = emptyList(); retryAt = 0; far.clear(); near.clear(); muted.clear() }

    /** Haladás az útvonalon: a következő mérők távolsága, jelzések. */
    fun update(r: NavRoute, along: Double) {
        if (r !== route) { job?.cancel(); route = r; onRoute = emptyList(); retryAt = 0; load(r) }
        else if (retryAt > 0 && System.currentTimeMillis() > retryAt) { retryAt = 0; load(r) }
        val c = onRoute.firstOrNull { it.along - along > 0 && !isMuted(it.at) } ?: return
        val d = c.along - along
        if (d <= CAMERA_NEAR_M) { far.add(c.at); if (near.add(c.at)) onNear() }
        else if (d <= CAMERA_FAR_M && far.add(c.at)) onFar(d)
    }

    /** Az útvonal mérőinek betöltése (letöltés + tanított mérők). */
    private fun load(r: NavRoute) {
        val s = r.points.minOf { it.lat } - .01; val w = r.points.minOf { it.lng } - .01
        val n = r.points.maxOf { it.lat } + .01; val e = r.points.maxOf { it.lng } + .01
        job = scope.launch {
            // A tanított és beépített mérők hálózat nélkül is azonnal élnek
            val own = allCameras(learned())
            onRoute = withContext(Dispatchers.Default) { camerasOnRoute(r, own) }
            try {
                val nodes = CameraNodes.forBox(s, w, n, e)
                val found = withContext(Dispatchers.Default) { camerasOnRoute(r, own + nodes.map { Camera(it) }) }
                onRoute = found
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                retryAt = System.currentTimeMillis() + 60_000
            }
        }
    }
}

/** Tompa, lefelé ívelő „putty” hang (kb. 0,3 mp), hangfájl nélkül előállítva. */
fun playPlop(scope: CoroutineScope, pitch: Double = 1.0, usage: Int = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE) {
    scope.launch(Dispatchers.Default) {
        runCatching {
            val rate = 44100; val n = rate * 3 / 10
            var phase = 0.0
            val pcm = ShortArray(n) { i ->
                val t = i.toDouble() / n
                phase += 2 * PI * pitch * (300 + 260 * (1 - t).pow(2)) / rate
                val env = min(1.0, t / .06) * (1 - t).pow(2)
                (sin(phase) * env * 0.8 * Short.MAX_VALUE).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            try { track.write(pcm, 0, n); track.play(); delay(450) } finally { track.release() }
        }
    }
}

/** Három tompa putty, egyre magasabban, szünet nélkül egymás után (egy követett személy elindult). Egyetlen hangpufferből szól,
 *  így nincs közte késleltetés. A telefon néma módja elnémítja. */
fun playDeparture(scope: CoroutineScope) {
    scope.launch(Dispatchers.Default) {
        runCatching {
            val rate = 44100; val each = rate * 12 / 100          // egy putty ~0,12 mp
            val pitches = doubleArrayOf(1.0, 1.35, 1.8)
            val n = each * pitches.size
            var phase = 0.0
            val pcm = ShortArray(n) { i ->
                val pitch = pitches[i / each]; val t = (i % each).toDouble() / each
                phase += 2 * PI * pitch * (300 + 260 * (1 - t).pow(2)) / rate
                val env = min(1.0, t / .08) * (1 - t).pow(2)
                (sin(phase) * env * 0.8 * Short.MAX_VALUE).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            try { track.write(pcm, 0, n); track.play(); delay(n * 1000L / rate + 150) } finally { track.release() }
        }
    }
}
