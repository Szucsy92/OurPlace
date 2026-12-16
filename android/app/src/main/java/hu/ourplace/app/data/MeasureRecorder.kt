// ══════════════════════════════════════════════════════════════════════════════
// MeasureRecorder.kt — Mérés rögzítése (szűrő-hangoláshoz)
//
// A drift-szűrő bemeneteinek naplózása JSON Lines fájlba (Beállítások → Mérés), jelölésekkel; megosztáskor
// anonimizált másolat készül.
//
// Részei:
//   • MeasureState – a felület állapota
//   • start / stop / label – a felvétel vezérlése
//   • onReset / onPlaces / onWifiScan / onFix – a motor eseményei
//   • Fájlírás és időzített kiírás
//   • delete / share – törlés, anonimizált megosztás
//   • GNSS-állapot (műholdak) naplózása
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import hu.ourplace.app.domain.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File

/** A mérés-rögzítő állapota (fut-e, fájlok, címke, darabszámok). */
data class MeasureState(
    val active: Boolean = false, val startedAt: Long = 0, val fixes: Int = 0, val label: String? = null,
    val files: List<File> = emptyList(),
)

/**
 * Mérés rögzítése a szűrő visszajátszásához (Beállítások → Mérés). Csak a telefonon tárolódik (filesDir/measure);
 * megosztáskor anonimizált másolat készül (eltolt hely és idő, lásd anonymizeMeasureLines).
 * Minden hívás a fő szálról érkezik (SharingEngine / UI).
 */
class MeasureRecorder(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "measure").apply { mkdirs() }
    private val main = Handler(Looper.getMainLooper())
    private var out: BufferedWriter? = null
    private var pending = 0
    private val _state = MutableStateFlow(MeasureState(files = list()))
    val state: StateFlow<MeasureState> = _state.asStateFlow()
    val active get() = out != null

    /** A mérésfájlok listája (legújabb elöl). */
    private fun list() = (dir.listFiles { f -> f.name.endsWith(".jsonl") }?.sortedByDescending { it.name } ?: emptyList())

    /** Indítás; a hívó (engine) utána új szűrőt indít, hogy a felvétel tiszta állapotból visszajátszható legyen. */
    fun start(appVersion: String): Boolean {
        if (active) return false
        val now = System.currentTimeMillis()
        val name = java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", java.util.Locale.US).format(java.util.Date(now))
        val f = File(dir, "meres-$name.jsonl")
        out = runCatching { f.bufferedWriter() }.getOrNull() ?: return false
        line(measureMetaLine(now, appVersion, "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"))
        _state.value = MeasureState(true, now, 0, null, list())
        startGnss()
        flushTicker()
        return true
    }

    /** Mérés leállítása (a fájl lezárása). */
    fun stop() {
        if (!active) return
        line(measureStopLine(System.currentTimeMillis()))
        stopGnss(); main.removeCallbacks(ticker)
        runCatching { out?.flush(); out?.close() }; out = null
        _state.value = MeasureState(files = list())
    }

    /** Címke a mérésbe (áll / sétál / …). */
    fun label(l: String) {
        if (!active || l !in MEASURE_LABELS) return
        line(measureLabelLine(System.currentTimeMillis(), l))
        _state.value = _state.value.copy(label = l.takeIf { it != "none" })
    }

    /** A szűrő alaphelyzetbe állításának naplózása. */
    fun onReset(t: Long, seed: LatLng?, seedAt: Long?) { if (active) line(measureResetLine(t, seed, seedAt)) }
    /** A saját helyek pontjai és Wi-Fi-mintái a felvétel elején (a Wi-Fi-rögzítés visszajátszásához). */
    fun onPlaces(t: Long, places: List<Place>) { if (active) for (p in places) for (s in p.spots) line(measureSpotLine(t, p, s)) }
    /** Wi-Fi-keresés naplózása. */
    fun onWifiScan(t: Long, scan: Map<String, Int>, hit: WifiHit?, best: Double) {
        if (!active) return
        line(measureScanLine(t, scan)); line(measureWifiLine(t, hit, best))
    }
    /** Megállás naplózása. */
    fun onStop(t: Long) { if (active) line(measureStopLine(t)) }

    /** Egy fix naplózása (nyers + szűrt + körülmények). */
    fun onFix(t: Long, raw: RawFix, physicallyStill: Boolean, walking: Boolean, heading: Double?, intervalMs: Long, f: FilteredFix, placed: LatLng?) {
        if (!active) return
        line(measureFixLine(t, raw, physicallyStill, walking, heading, intervalMs))
        if (!f.dropped) line(measureOutLine(t, f, placed))
        _state.value = _state.value.copy(fixes = _state.value.fixes + 1)
    }

    /** Egy sor írása a pufferbe (időnként fájlba). */
    private fun line(s: String) {
        val w = out ?: return
        runCatching { w.write(s); w.newLine() }
        if (++pending >= 20) { runCatching { w.flush() }; pending = 0 }
    }

    // Lezárt képernyőnél is kiírjuk 10 mp-enként: egy folyamat-leállás legfeljebb ennyit visz el.
    private val ticker = object : Runnable { override fun run() { runCatching { out?.flush() }; pending = 0; if (active) main.postDelayed(this, 10_000) } }
    /** Késleltetett fájlba írás (10 mp). */
    private fun flushTicker() { main.removeCallbacks(ticker); main.postDelayed(ticker, 10_000) }

    /** Mérésfájl törlése. */
    fun delete(f: File) { if (f.parentFile == dir) f.delete(); _state.value = _state.value.copy(files = list()) }

    /** Anonimizált másolat a megosztáshoz (a valódi hely és idő nem kerül ki). */
    fun share(f: File) {
        val shareDir = File(ctx.cacheDir, "measure").apply { deleteRecursively(); mkdirs() }
        val anon = File(shareDir, f.name.replace(".jsonl", "-anon.jsonl"))
        anon.writeText(anonymizeMeasureLines(f.readLines()).joinToString("\n", postfix = "\n"))
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", anon)
        val send = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "OurPlace-mérés: ${f.nameWithoutExtension}").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Mérés megosztása").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ── Műholdak (GnssStatus): a fix minőségének független jele a későbbi hangoláshoz; a szűrő most nem használja ──
    private var gnssCb: GnssStatus.Callback? = null
    private var lastGnssAt = 0L

    /** GNSS-műholdállapot figyelésének indítása (látható / használt műholdak, jelerősség). */
    @SuppressLint("MissingPermission")
    private fun startGnss() {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val cb = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(s: GnssStatus) {
                val now = System.currentTimeMillis()
                if (now - lastGnssAt < 2000) return
                lastGnssAt = now
                val used = (0 until s.satelliteCount).filter { s.usedInFix(it) }
                val top = used.map { s.getCn0DbHz(it).toDouble() }.sortedDescending().take(4)
                line(measureGnssLine(now, used.size, s.satelliteCount, if (top.isEmpty()) null else top.average()))
            }
        }
        runCatching { lm.registerGnssStatusCallback(cb, main); gnssCb = cb }
    }

    /** GNSS-figyelés leállítása. */
    private fun stopGnss() {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        gnssCb?.let { cb -> runCatching { lm?.unregisterGnssStatusCallback(cb) } }; gnssCb = null
    }
}
