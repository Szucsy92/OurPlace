// ══════════════════════════════════════════════════════════════════════════════
// DeviceSensors.kt — Eszközérzékelők
//
// Iránytű (valódi északra igazítva), járás- és lépésjelzés, fizikai mozdulatlanság, jelentős mozgás,
// akkumulátorszint.
//
// Részei:
//   • SensorListenerOut – kimenetek
//   • Iránytű-számítás (forgatásvektor / tartalék)
//   • Érzékelő-események feldolgozása
//   • Akkumulátor
//   • start / stop, takarékos mód (setLowPower)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.content.*
import android.hardware.*
import android.os.BatteryManager
import android.view.Surface
import android.view.WindowManager
import hu.ourplace.app.domain.StepWindow
import hu.ourplace.app.domain.StillnessDetector
import hu.ourplace.app.domain.WalkingDetector

/** Az eszközérzékelők kimenetei (mind a főszálon érkeznek). */
interface SensorListenerOut {
    /** Új iránytű-irány (földrajzi észak). */
    fun onHeading(trueHeading: Double) {}
    /** Járás kezdete / vége (gyorsulásmérő). */
    fun onWalking(walking: Boolean) {}
    /** Egy lépés (lépésérzékelő). */
    fun onStep(at: Long) {}
    /** A telefon fizikailag mozdulatlan / újra mozog. */
    fun onPhysicallyStill(still: Boolean) {}
    /** Jelentős mozgás (ébresztő érzékelő): indulás álló helyzetből. */
    fun onSignificantMotion() {}
    /** Akkumulátor töltöttsége (%). */
    fun onBattery(percent: Int?) {}
    /** Töltőre tették / levették. */
    fun onCharging(charging: Boolean) {}
}

// ───────── Érzékelők ─────────
/**
 * Iránytű (forgatásvektor, kijelző-forgatás szerint átfordítva, mágneses elhajlással igazítva; tartalék: gyorsulásmérő + mágnesesmező),
 * járás-jelzés (gyorsulásmérő + lépésérzékelő), fizikai mozdulatlanság, jelentős mozgás és akkumulátorszint.
 */
class DeviceSensors(private val ctx: Context, private val out: SensorListenerOut) {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var running = false
    private val walking = WalkingDetector { out.onWalking(it) }
    private val still = StillnessDetector { out.onPhysicallyStill(it) }
    val steps = StepWindow()
    private var lastHeadingAt = 0L
    private val rot = FloatArray(9); private val adj = FloatArray(9); private val ori = FloatArray(3)
    private var gravity: FloatArray? = null; private var magnet: FloatArray? = null
    /** Mágneses → valódi észak (fok); a helyzet ismeretében a motor frissíti. */
    @Volatile var declination = 0.0
    var hasRotationVector = false; private set
    var hasStepDetector = false; private set

    // ───────── Jelentős mozgás (ébresztő érzékelő) ─────────
    private val significant = object : TriggerEventListener() {
        override fun onTrigger(e: TriggerEvent?) { out.onSignificantMotion(); armSignificant() }
    }
    /** A jelentős-mozgás érzékelő élesítése (egyszeri, utána újra kell). */
    private fun armSignificant() { sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.requestTriggerSensor(significant, it) } }

    // ───────── Iránytű (forgásvektor, tartalék: gyorsulásmérő + magnetométer) ─────────
    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = runCatching { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation }.getOrDefault(Surface.ROTATION_0)

    /** Irány a forgatási mátrixból, a képernyő elforgatásához igazítva. */
    private fun emitHeading(matrix: FloatArray) {
        var x = SensorManager.AXIS_X; var y = SensorManager.AXIS_Y
        when (displayRotation()) {
            Surface.ROTATION_90 -> { x = SensorManager.AXIS_Y; y = SensorManager.AXIS_MINUS_X }
            Surface.ROTATION_180 -> { x = SensorManager.AXIS_MINUS_X; y = SensorManager.AXIS_MINUS_Y }
            Surface.ROTATION_270 -> { x = SensorManager.AXIS_MINUS_Y; y = SensorManager.AXIS_X }
        }
        SensorManager.remapCoordinateSystem(matrix, x, y, adj)
        SensorManager.getOrientation(adj, ori)
        out.onHeading(((Math.toDegrees(ori[0].toDouble()) + declination) % 360 + 360) % 360)
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val now = System.currentTimeMillis()
            when (e.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    if (e.accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE || now - lastHeadingAt < 33) return   // ~30 Hz
                    lastHeadingAt = now
                    SensorManager.getRotationMatrixFromVector(rot, e.values); emitHeading(rot)
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val v = e.values
                    // A minta valódi ideje (kötegelt érkezésnél a fogadás ideje torzítaná a járás / mozdulatlanság ütemét)
                    val at = now - ((android.os.SystemClock.elapsedRealtimeNanos() - e.timestamp) / 1_000_000L).coerceIn(0L, 60_000L)
                    walking.onSample(at, v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
                    still.onSample(at, v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
                    if (!hasRotationVector && !lowPower) { gravity = lowPass(gravity, v); fallbackHeading(now) }
                }
                Sensor.TYPE_MAGNETIC_FIELD -> if (!hasRotationVector) { magnet = lowPass(magnet, e.values); fallbackHeading(now) }
                Sensor.TYPE_STEP_DETECTOR -> { steps.hit(now); out.onStep(now) }
            }
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }
    /** Aluláteresztő szűrés (a tartalék iránytű simításához). */
    private fun lowPass(prev: FloatArray?, v: FloatArray): FloatArray =
        if (prev == null) v.clone() else FloatArray(3) { prev[it] + 0.15f * (v[it] - prev[it]) }
    /** Tartalék iránytű gyorsulásmérőből és magnetométerből (ha nincs forgásvektor). */
    private fun fallbackHeading(now: Long) {
        val g = gravity ?: return; val m = magnet ?: return
        if (now - lastHeadingAt < 100) return
        if (SensorManager.getRotationMatrix(rot, null, g, m)) { lastHeadingAt = now; emitHeading(rot) }
    }

    // ───────── Akkumulátor ─────────
    private val batteryReceiver = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = readBattery(i) }
    /** Akkuállapot kiolvasása a rendszer üzenetéből. */
    private fun readBattery(i: Intent?) {
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1; val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        out.onBattery(if (lvl >= 0 && scale > 0) Math.round(lvl * 100f / scale) else null)
        out.onCharging((i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
    }

    // ───────── Indítás és leállítás ─────────
    /** @param stepsAllowed az ACTIVITY_RECOGNITION engedély megvan-e (lépésérzékelőhöz Android 10+-on kell). */
    fun start(stepsAllowed: Boolean) {
        if (running) return; running = true
        hasRotationVector = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
        registerMotion()
        val sd = if (stepsAllowed) sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) else null
        hasStepDetector = sd != null
        if (sd != null) sm.registerListener(listener, sd, SensorManager.SENSOR_DELAY_NORMAL)
        armSignificant()
        readBattery(ctx.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
    }

    // ───────── Takarékos mód ─────────
    /** Takarékos módban (háttér, navigáció nélkül) nincs iránytű (az irányt a GPS adja), a gyorsulásmérő ~16 Hz-en fut
     *  (a járás- és mozdulatlanság-érzékeléshez elég); a lépés- és a jelentősmozgás-érzékelő változatlan. */
    private var lowPower = false
    /** Takarékos mód: ritkább (kötegelt) gyorsulásmérő, iránytű nélkül. */
    fun setLowPower(on: Boolean) {
        if (lowPower == on) return
        lowPower = on
        if (!running) return
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.unregisterListener(listener, it) }
        sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let { sm.unregisterListener(listener, it) }
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.unregisterListener(listener, it) }
        gravity = null; magnet = null
        registerMotion()
    }
    /** A gyorsulásmérő és az iránytű regisztrálása a módnak megfelelően. */
    private fun registerMotion() {
        if (!lowPower) {
            val rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (rv != null) sm.registerListener(listener, rv, SensorManager.SENSOR_DELAY_GAME)
            else sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
        }
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            // Takarékos módban az érzékelő kötegelve adja a mintákat (legfeljebb 10 mp-enként): a processzor közben alhat, a minták
            // nem vesznek el (a mérési idejük szerint dolgozzuk fel). Pontos módban azonnal.
            if (lowPower) sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI, ACC_BATCH_US)
            else sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    /** Minden érzékelő leállítása. */
    fun stop() {
        if (!running) return; running = false
        sm.unregisterListener(listener)
        sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.cancelTriggerSensor(significant, it) }
        runCatching { ctx.unregisterReceiver(batteryReceiver) }
        gravity = null; magnet = null
    }
}

/** Takarékos módban a gyorsulásmérő kötegelése (mikroszekundum): ennyi ideig gyűjthet a lapka, mielőtt átadja. */
private const val ACC_BATCH_US = 10_000_000
