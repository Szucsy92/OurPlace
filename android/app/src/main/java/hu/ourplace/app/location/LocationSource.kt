// ══════════════════════════════════════════════════════════════════════════════
// LocationSource.kt — Helymeghatározás
//
// Fixek folyama: Google Fused (ha van Play szolgáltatás), egyébként a platform GPS/hálózati szolgáltatója.
// Szimulált fixek eldobása, gyors kezdőfix, elakadás-figyelés.
//
// Részei:
//   • toFix – Location → RawFix
//   • fixes(): Fused ág (kérés, gyors fix, őrkutya)
//   • fixes(): LocationManager tartalék ág
//   • listener – platform-helyfigyelő (Android 10 alatt minden kötelező metódussal)
//   • single() – egyetlen friss pont (a saját hely ellenőrzéséhez és a lekéréshez, amikor a követés nem fut)
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.*
import com.google.android.gms.tasks.CancellationTokenSource
import hu.ourplace.app.domain.RawFix
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Az egyszeri pont legfeljebb ennyi idős lehet (a rendszer gyorsítótárából jöhet régebbi is: azt elvetjük). */
const val SINGLE_MAX_AGE_MS = 120_000L

/**
 * Helymeghatározás.
 * - Elsődleges: FusedLocationProviderClient (GPS + Wi-Fi + mobilcella). Google Play szolgáltatások nélkül (pl. Google-mentes telefon)
 *   a platform LocationManager GPS- és hálózati szolgáltatójára vált.
 * - Gyors hálózati kezdőfix (src = "network"), hogy a saját jelölő azonnal megjelenjen; ha 10 mp-ig nincs fix, újra kér egyet.
 * - Szimulált (mock) fixeket eldob; a Doppler nélküli (hálózati) 0 sebesség nem "áll" bizonyíték → null.
 * - Forrásonként külön időbélyeg: a hálózati fix nem teszi elavulttá a műholdas csomagokat, és nem írja felül azokat.
 */
class LocationSource(context: Context) {
    private val app = context.applicationContext
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(app) }
    private val hasPlayServices get() = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(app) == ConnectionResult.SUCCESS

    /** Szimulált (mock) hely-e. */
    private fun Location.isSimulated() = if (Build.VERSION.SDK_INT >= 31) isMock else @Suppress("DEPRECATION") isFromMockProvider

    /** Android Location → a szűrő nyers bemenete. */
    private fun Location.toFix(src: String): RawFix {
        // A hálózati/Wi-Fi alapú fixnél az Android 0-t ad sebességnek (nincs Doppler): ez nem "áll" bizonyíték.
        val noDoppler = !hasSpeed() || (speed == 0f && (!hasAccuracy() || accuracy > 20f))
        return RawFix(
            lat = latitude, lng = longitude, acc = if (hasAccuracy()) accuracy.toDouble() else null,
            speed = if (noDoppler) null else speed.toDouble(),
            speedAcc = if (!noDoppler && Build.VERSION.SDK_INT >= 26 && hasSpeedAccuracy()) speedAccuracyMetersPerSecond.toDouble() else null,
            bearing = if (hasBearing()) bearing.toDouble() else null, at = time, src = src,
        )
    }

    @SuppressLint("MissingPermission")
    /** @param maxDelayMs >0: a pontok kötegelve is érkezhetnek (a lapka gyűjti, a CPU közben alhat) */
    fun fixes(intervalMs: Long, maxDelayMs: Long = 0L, isVisible: () -> Boolean = { true }): Flow<RawFix> = callbackFlow {
        // Ritka (takarékos) mérésnél a feldolgozásig (szűrés, küldés) ébren tartjuk a CPU-t: a szolgáltatás ilyenkor nem tartja
        val brief = if (intervalMs >= 5000L) (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "OurPlace:fix").apply { setReferenceCounted(false) } else null
        var latestGpsAt = 0L; var latestNetAt = 0L; var latestAt = 0L
        fun report(l: Location, src: String) {
            if (l.isSimulated() || !l.latitude.isFinite() || !l.longitude.isFinite() || Math.abs(l.latitude) > 90 || Math.abs(l.longitude) > 180) return
            val now = System.currentTimeMillis(); val at = l.time
            if (now - at > 30_000 || at > now + 60_000) return
            if (src == "network") { if (at < latestNetAt || at < latestGpsAt) return; latestNetAt = at }
            else { if (at < latestGpsAt) return; latestGpsAt = at }
            latestAt = maxOf(latestAt, at)
            brief?.acquire(3000)
            trySend(l.toFix(src))
        }

        var cleanup: () -> Unit = {}
        if (hasPlayServices) {
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
                .setMinUpdateIntervalMillis(intervalMs / 2).setMinUpdateDistanceMeters(0f)
                .setGranularity(Granularity.GRANULARITY_FINE).setWaitForAccurateLocation(false)
                .apply { if (maxDelayMs > intervalMs) setMaxUpdateDelayMillis(maxDelayMs) }.build()
            val cb = object : LocationCallback() {
                override fun onLocationResult(r: LocationResult) { for (l in r.locations) report(l, "gps") }
            }
            var cts: CancellationTokenSource? = null
            fun quick() {
                cts?.cancel(); val t = CancellationTokenSource(); cts = t
                fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, t.token).addOnSuccessListener { l -> if (l != null) report(l, "network") }
            }
            quick()
            fused.requestLocationUpdates(req, cb, Looper.getMainLooper())
            val startedAt = System.currentTimeMillis(); var resubAt = startedAt
            val ticker = launch {
                while (isActive) {
                    kotlinx.coroutines.delay(12_000)
                    val now = System.currentTimeMillis()
                    if (isVisible() && now - latestAt > 10_000) quick()
                    // Őrkutya: ha látható képernyőnél 20 mp óta nincs műholdas (GPS) fix, a Fused figyelő néha elakad: újrafeliratkozunk (legfeljebb 30 mpenként)
                    if (isVisible() && now - maxOf(latestGpsAt, startedAt) > 20_000 && now - resubAt > 30_000) {
                        resubAt = now
                        runCatching { fused.removeLocationUpdates(cb); fused.requestLocationUpdates(req, cb, Looper.getMainLooper()) }
                        quick()
                    }
                }
            }
            cleanup = { ticker.cancel(); cts?.cancel(); fused.removeLocationUpdates(cb) }
        } else {
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val gps = listener { report(it, "gps") }
            val net = listener { report(it, "network") }
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, intervalMs, 0f, gps, Looper.getMainLooper())
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, maxOf(intervalMs, 5000L), 0f, net, Looper.getMainLooper())
                lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)?.let { report(it, "network") }
            }
            cleanup = { lm.removeUpdates(gps); lm.removeUpdates(net) }
        }
        awaitClose { cleanup(); runCatching { if (brief?.isHeld == true) brief.release() } }
    }

    /**
     * Helyfigyelő a platform szolgáltatóihoz. Android 10 alatt a szolgáltató be- / kikapcsolása és állapota is kötelező metódus
     * (alapértelmezés nélkül): ha nincs megvalósítva, az esemény összeomlást okozna.
     */
    private fun listener(on: (Location) -> Unit) = object : LocationListener {
        override fun onLocationChanged(l: Location) = on(l)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("API < 29") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    }

    // ───────── Egyetlen pont ─────────
    /**
     * Egyetlen friss pont, amikor a követés nem fut (pl. kikapcsolt megosztásnál a saját hely ellenőrzése, lekérés): [high] =
     * műholdas pontosság, különben energiatakarékos (Wi-Fi / cella). [timeoutMs] után null. Szimulált, érvénytelen vagy
     * [SINGLE_MAX_AGE_MS]-nál régebbi (gyorsítótárazott) pontot nem ad vissza: a hívó ezt most mértnek tekinti.
     */
    @SuppressLint("MissingPermission")
    suspend fun single(high: Boolean, timeoutMs: Long = 30_000L): RawFix? = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
        kotlinx.coroutines.suspendCancellableCoroutine<RawFix?> { cont ->
            /** Egyszeri eredmény (a lekésett vagy kettős válasz nem számít; az elavult pont sem). */
            fun done(l: Location?) {
                if (!cont.isActive) return
                val now = System.currentTimeMillis()
                val ok = l?.takeIf { !it.isSimulated() && it.latitude.isFinite() && it.longitude.isFinite() && now - it.time <= SINGLE_MAX_AGE_MS && it.time <= now + 60_000L }
                cont.resumeWith(Result.success(ok?.toFix(if (high) "gps" else "network")))
            }
            runCatching {
                if (hasPlayServices) {
                    val cts = CancellationTokenSource()
                    fused.getCurrentLocation(if (high) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
                        .addOnSuccessListener { done(it) }.addOnFailureListener { done(null) }
                    cont.invokeOnCancellation { cts.cancel() }
                } else {
                    val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                    val prov = if (high && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
                    if (Build.VERSION.SDK_INT >= 30) {
                        val cs = android.os.CancellationSignal()
                        lm.getCurrentLocation(prov, cs, app.mainExecutor) { done(it) }
                        cont.invokeOnCancellation { cs.cancel() }
                    } else {
                        // Android 11 alatt: valódi egyszeri mérés (az utolsó ismert hely órás is lehet – azt nem adjuk friss helyett)
                        val one = listener { done(it) }
                        @Suppress("DEPRECATION") lm.requestSingleUpdate(prov, one, Looper.getMainLooper())
                        cont.invokeOnCancellation { runCatching { lm.removeUpdates(one) } }
                    }
                }
            }.onFailure { done(null) }
        }
    }
}
