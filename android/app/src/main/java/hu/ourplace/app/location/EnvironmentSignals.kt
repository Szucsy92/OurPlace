// ══════════════════════════════════════════════════════════════════════════════
// EnvironmentSignals.kt — Hálózat és környezet
//
// Hálózatváltás figyelése (újracsatlakozáshoz), valamint Wi-Fi/cella/Bluetooth-ujjlenyomat elmozdulás-jelzéshez
// és a saját helyek Wi-Fi-felismeréséhez.
//
// Részei:
//   • Hálózatfigyelés
//   • Wi-Fi-felmérés (hash-elve)
//   • Mobilcellák
//   • Bluetooth-ablak
//   • start / stop, időzítő
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.*
import android.content.pm.PackageManager
import android.net.*
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.*
import androidx.core.content.ContextCompat
import hu.ourplace.app.domain.EnvironmentTracker
import java.security.MessageDigest

/** A hálózat fajtája. */
enum class NetKind { NONE, WIFI, CELLULAR, OTHER }

/**
 * Hálózat és környezet: (1) Wi-Fi/mobiladat váltás és kapcsolat-visszatérés figyelése (a P2P-kapcsolatot újra kell építeni),
 * (2) Wi-Fi-hozzáférési pontok, mobilcellák és közeli Bluetooth-eszközök ujjlenyomata → elmozdulás-bizonyíték.
 * Az azonosítók csak az eszközön, rövid életű, sózott hash-ként élnek; semmi nem kerül ki a hálózatra, és nem tárolódik.
 * Az ujjlenyomat az energia-ütemezést (mikor kell sűrűn mérni) segíti. Kivétel a saját helyek Wi-Fi-felismerése (onWifiScan):
 * ott a tanított pontok mintája telepítésenként állandó sóval hash-elve, csak a telefonon tárolódik (lásd WifiPlaces.kt).
 */
class EnvironmentSignals(
    private val ctx: Context,
    private val onNetwork: (kind: NetKind, metered: Boolean, regained: Boolean) -> Unit,
    private val onMoved: () -> Unit,
    /** Saját helyek Wi-Fi-felismeréséhez: telepítésenként állandó só (a fenti rövid életűtől független). */
    private val placeSalt: ByteArray = ByteArray(0),
    /** Friss Wi-Fi-felmérés: állandó sózott hash → jelerősség (dBm). */
    private val onWifiScan: (Map<String, Int>) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val tracker = EnvironmentTracker(onMoved)
    private val salt = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
    private var running = false
    private var kind = NetKind.NONE
    private var scanning = false

    /** Megvan-e az engedély. */
    private fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    /** Egyirányú, munkamenetenként sózott azonosító (a hálózati azonosítók nem tárolódnak). */
    private fun hash(s: String): String = MessageDigest.getInstance("SHA-256").run { update(salt); digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) } }
    /** Helyfelismeréshez használt, appra sózott Wi-Fi-azonosító (állandó, de nem visszafejthető). */
    private fun placeHash(bssid: String): String = MessageDigest.getInstance("SHA-256").run { update(placeSalt); digest(bssid.lowercase().toByteArray()).take(8).joinToString("") { "%02x".format(it) } }
    private var lastScanStamp = 0L

    /* ---------- Hálózat ---------- */
    // ───────── Hálózatváltás (Wi-Fi / mobil / nincs) ─────────
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
            val next = when {
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetKind.NONE
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetKind.WIFI
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetKind.CELLULAR
                else -> NetKind.OTHER
            }
            main.post { setKind(next, !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) }
        }
        override fun onLost(n: Network) { main.post { setKind(NetKind.NONE, false) } }
    }
    /** Új hálózattípus jelzése (és hogy visszajött-e a kapcsolat). */
    private fun setKind(next: NetKind, metered: Boolean) {
        if (next == kind) return
        val regained = next != NetKind.NONE
        kind = next
        onNetwork(next, metered, regained)   // Wi-Fi ↔ mobiladat váltás vagy visszatérés: a WebRTC-kapcsolatok elavultak, újra kell csatlakozni
    }

    /* ---------- Wi-Fi ---------- */
    // ───────── Wi-Fi-pontok (helyfelismerés, mozgás jele) ─────────
    private val wifi by lazy { ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager }
    private val wifiReceiver = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = readWifi() }
    /** A Wi-Fi-pontok kiolvasása: helyfelismerés és a környezet változása (mozgás jele). */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")   // isScanAlwaysAvailable: nincs helyette újabb API
    private fun readWifi() {
        // Kikapcsolt Wi-Fi mellett is működhet, ha a „Wi-Fi-keresés” (helymeghatározás pontosítása) be van kapcsolva
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION) || (wifi?.isWifiEnabled != true && wifi?.isScanAlwaysAvailable != true)) return
        val nowUs = android.os.SystemClock.elapsedRealtimeNanos() / 1000
        val aps = (runCatching { wifi!!.scanResults }.getOrNull() ?: return).filter { nowUs - it.timestamp < 120_000_000L && !it.BSSID.isNullOrEmpty() }
        if (aps.isEmpty()) return
        val newest = aps.maxOf { it.timestamp }
        if (newest == lastScanStamp) return   // ugyanaz a felmérés (fogadó + időzítő is olvashatja)
        lastScanStamp = newest
        val ids = aps.filter { it.level >= -80 }.sortedByDescending { it.level }.take(12).map { hash(it.BSSID) }.toSet()
        tracker.observe(EnvironmentTracker.WIFI, ids, System.currentTimeMillis())
        if (placeSalt.isNotEmpty()) onWifiScan(aps.filter { it.level >= hu.ourplace.app.domain.WIFI_MIN_RSSI }.associate { placeHash(it.BSSID) to it.level })
    }
    @Suppress("DEPRECATION")
    private fun requestWifiScan() { runCatching { wifi?.startScan() } }   // a rendszer szabályozza (előtér: 4/2 perc); hiba esetén a gyorsítótárazott lista is jó

    /* ---------- Mobilcella ---------- */
    // ───────── Cellák (mozgás jele) ─────────
    private val tm by lazy { ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }
    /** A látható cellák kiolvasása (a környezet változása: mozgás jele). */
    @SuppressLint("MissingPermission")
    private fun readCells() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return
        val cells = runCatching { tm?.allCellInfo }.getOrNull() ?: return
        val ids = HashSet<String>()
        for (c in cells) {
            if (!c.isRegistered) continue
            when (c) {
                is CellInfoLte -> ids += "lte:${c.cellIdentity.tac}:${c.cellIdentity.ci}"
                is CellInfoGsm -> ids += "gsm:${c.cellIdentity.lac}:${c.cellIdentity.cid}"
                is CellInfoWcdma -> ids += "wcdma:${c.cellIdentity.lac}:${c.cellIdentity.cid}"
                else -> if (Build.VERSION.SDK_INT >= 29 && c is CellInfoNr) ids += "nr:${(c.cellIdentity as? CellIdentityNr)?.let { "${it.tac}:${it.nci}" }}"
            }
        }
        tracker.observe(EnvironmentTracker.CELL, ids.map { hash(it) }.toSet(), System.currentTimeMillis(), minSize = 1)
    }

    /* ---------- Közeli Bluetooth-eszközök ---------- */
    // ───────── Bluetooth-környezet (rövid keresési ablak) ─────────
    private val seen = HashSet<String>()
    private val bleCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) { if (r.rssi >= -85) seen += hash(r.device.address) }
        override fun onBatchScanResults(l: MutableList<ScanResult>) { l.forEach { onScanResult(0, it) } }
    }
    /** Szabad-e Bluetooth-keresést indítani. */
    private fun bleAllowed() = if (Build.VERSION.SDK_INT >= 31) granted(Manifest.permission.BLUETOOTH_SCAN)
        else granted(Manifest.permission.BLUETOOTH) && granted(Manifest.permission.ACCESS_FINE_LOCATION)
    /** Rövid Bluetooth-keresési ablak (a környező eszközök változása: mozgás jele). */
    @SuppressLint("MissingPermission")
    private fun bleWindow() {
        val scanner = runCatching { (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner }.getOrNull() ?: return
        if (!bleAllowed() || scanning) return
        scanning = true; seen.clear()
        runCatching { scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), bleCb) }.onFailure { scanning = false; return }
        main.postDelayed({
            runCatching { scanner.stopScan(bleCb) }
            scanning = false
            tracker.observe(EnvironmentTracker.BLE, HashSet(seen), System.currentTimeMillis(), minSize = 3)
        }, 5000)
    }

    // ───────── Ütemezés, indítás és leállítás ─────────
    /** Takarékos módban a környezetfelmérés 2 percenként fut (Wi-Fi-felmérés + 5 mp Bluetooth), egyébként 30 mp-enként.
     *  A cella-olvasás olcsó, az takarékos módban is 30 mp-enként megy (mozgásjelzésnek). */
    @Volatile var economy = false
    private var ticks = 0
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            readCells()
            if (!economy || ticks % 4 == 0) { readWifi(); requestWifiScan(); bleWindow() }
            ticks++
            main.postDelayed(this, 30_000)
        }
    }

    /** A figyelés indítása (hálózat, ütemezett Wi-Fi / cella / Bluetooth). */
    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return; running = true
        runCatching { cm.registerDefaultNetworkCallback(netCallback) }
        runCatching { ctx.registerReceiver(wifiReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)) }
        main.post(tick)
    }

    /** A figyelés leállítása. */
    fun stop() {
        if (!running) return; running = false
        main.removeCallbacksAndMessages(null)
        runCatching { cm.unregisterNetworkCallback(netCallback) }
        runCatching { ctx.unregisterReceiver(wifiReceiver) }
        tracker.reset(); kind = NetKind.NONE
    }
}
