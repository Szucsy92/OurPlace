// ══════════════════════════════════════════════════════════════════════════════
// MainActivity.kt — Fő Activity
//
// Engedélykérések, rendszer-helybeállítás, láthatóság figyelése, meghívó-linkek fogadása; a felület gyökere.
//
// Részei:
//   • Engedélykérők
//   • Rendszer-helybeállítás – a pontos hely bekapcsolásának kérése
//   • Láthatóság – csak előtérben, bekapcsolt képernyővel „nézünk” (pontos mód, nézés-jelzés a társaknak); háttérbe
//     kerüléskor a várakozó frissítés csendes telepítésének ütemezése
//   • Életciklus – onCreate / onResume / onStop
//   • Rendszersávok – átlátszók, az ikonszín az app témáját követi (applyBars)
//   • Képernyő ébren tartása – csak feloldott telefonon; zárolt képernyő fölötti megjelenítés
//   • Indítóikon – a színtémát követi (háttérbe kerüléskor)
//   • Meghívók és linkek – meghívó, megosztott hely, térképlink, OSM-bejelentkezés visszatérése
// ══════════════════════════════════════════════════════════════════════════════

package hu.ourplace.app.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import hu.ourplace.app.OurPlaceApp
import hu.ourplace.app.domain.Invitation
import hu.ourplace.app.domain.parseRoomInput
import kotlinx.coroutines.launch

/** Az egyetlen Activity: engedélyek, láthatóság, linkek; a felület gyökere (AppRoot). */
class MainActivity : ComponentActivity() {
    private val graph get() = (application as OurPlaceApp).graph
    private val invite = mutableStateOf<Invitation?>(null)
    private val permTick = mutableIntStateOf(0)
    private var afterCamera: (() -> Unit)? = null

    // ───────── Engedélykérők ─────────
    private val locLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshPerms() }
    private val bgLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPerms() }
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPerms() }
    private val motionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPerms() }
    private val nearbyLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPerms() }
    private val camLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) afterCamera?.invoke(); afterCamera = null }

    // ───────── Rendszer-helybeállítás (pontos hely bekapcsolása) ─────────
    private var settingsCheckedAt = 0L
    private val settingsLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode != RESULT_OK) settingsCheckedAt = System.currentTimeMillis() + 2 * 3600_000L   // elutasította: 2 óráig nem zaklatjuk
        graph.engine.evaluate()
    }

    /** Ha a telefon helymeghatározása ki van kapcsolva vagy nem „pontos” módban van, a rendszer saját ablakával kéri a bekapcsolást (Play szolgáltatásokkal). */
    private fun checkLocationSettings() {
        val now = System.currentTimeMillis()
        if (!Perms.anyLocation(this) || now - settingsCheckedAt < 10 * 60_000L) return
        settingsCheckedAt = now
        val req = com.google.android.gms.location.LocationRequest.Builder(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, 1000L).build()
        com.google.android.gms.location.LocationServices.getSettingsClient(this)
            .checkLocationSettings(com.google.android.gms.location.LocationSettingsRequest.Builder().addLocationRequest(req).build())
            .addOnFailureListener { e ->
                if (e is com.google.android.gms.common.api.ResolvableApiException)
                    runCatching { settingsLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(e.resolution).build()) }
            }
    }

    // ───────── Láthatóság (előtérben + bekapcsolt képernyő = nézünk) ─────────
    private var started = false
    private val appVisible = object : DefaultLifecycleObserver {
        // Előtér: pontos mód, és a társaknak jelezzük, hogy nézzük őket (náluk is valós idejű lesz a küldés)
        override fun onStart(owner: LifecycleOwner) { started = true; syncVisible(); graph.peers.wake(); graph.onForeground() }
        override fun onStop(owner: LifecycleOwner) { started = false; syncVisible(); graph.onBackground() }
    }
    /**
     * „Látható” csak az, ami valóban a szemünk előtt van: előtérben az app ÉS be van kapcsolva a képernyő. A zárolt képernyő
     * fölött (navigáció / beállítás) kikapcsolt kijelzővel az Android nem mindig állítja le az activityt – ilyenkor korábban órákig
     * „néztük” a társakat (náluk és nálunk is pontos mód, 1 mp-es GPS).
     */
    private fun syncVisible() {
        val interactive = (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive
        val on = started && interactive
        // Lezárás és háttérbe tétel egyformán: nem nézünk, a lekérés leáll; visszatéréskor a kijelölt társat a térkép kéri újra
        graph.engine.setVisible(on); graph.peers.setWatching(on)
    }

    /** Engedélyek újraolvasása (hely, mozgás, értesítés) és átadása a motornak. */
    private fun refreshPerms() { graph.engine.setPermissionGranted(Perms.anyLocation(this)); graph.engine.setStepsAllowed(Perms.motion(this)); permTick.intValue++ }

    private val actions by lazy {
        PermissionActions(
            requestLocation = { locLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) },
            // Android 11+: a háttérhelyzetet külön, a helyengedély után kell kérni (a rendszer a beállításokra irányíthat)
            requestBackground = { if (Build.VERSION.SDK_INT >= 29) { if (!Perms.fine(this)) locLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) else bgLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) } },
            requestNotifications = { if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) else Perms.openSettings(this) },
            requestMotion = { if (Build.VERSION.SDK_INT >= 29) motionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION) },
            requestNearby = { if (Build.VERSION.SDK_INT >= 31) nearbyLauncher.launch(Manifest.permission.BLUETOOTH_SCAN) else locLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) },
            requestCamera = { then -> if (Perms.camera(this)) then() else { afterCamera = then; camLauncher.launch(Manifest.permission.CAMERA) } },
        )
    }

    // ───────── Életciklus ─────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Átlátszó állapot- és navigációs sáv; az ikonok színe az app témáját követi (a nap / hold gombbal váltva is)
        applyBars(graph.prefs.value.mapTheme == "dark")
        lifecycleScope.launch { graph.prefs.collect { p -> (p.mapTheme == "dark").let { d -> if (d != barsDark) applyBars(d) } } }
        // Amíg az app előtérben van (feloldott telefonon), a képernyő nem alszik el magától – a bekapcsoló gombbal lehet lezárni.
        // Zárképernyő felett (pl. manővernél felkapcsolt képernyő) nem tartjuk ébren: a szokásos idő után kikapcsol.
        updateKeepOn()
        androidx.core.content.ContextCompat.registerReceiver(this, screenRx, android.content.IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        // Zárképernyő felett: navigáció közben mindig, egyébként a beállítás szerint. Csak akkor látszik a zár felett, ha
        // lezáráskor az app volt előtérben; ha közben elhagytad (kezdőképernyő), a szokásos zárképernyő jön.
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(graph.navigator.active, graph.prefs) { a, p -> a != null || p.overLock }.collect { on ->
                if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(on) else legacyShowWhenLocked(on)
            }
        }
        handleIntent(intent)
        ProcessLifecycleOwner.get().lifecycle.addObserver(appVisible)
        lifecycleScope.launch { graph.exitRequests.collect { finishAndRemoveTask() } }
        refreshPerms()
        setContent { AppRoot(actions, invite.value, { invite.value = null }, permTick.intValue) { graph.engine.setSharing(false); finishAndRemoveTask() } }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }
    override fun onResume() { super.onResume(); updateKeepOn(); refreshPerms(); graph.peers.wake(); checkLocationSettings() }
    override fun onDestroy() {
        runCatching { unregisterReceiver(screenRx) }
        // Kisöprés a legutóbbiak közül / kilépés: az ablak azonnal megszűnik, a folyamat „háttérbe került” jelzése (~0,7 mp
        // késéssel) már nem érne ide – a „látható” különben órákig bent ragadna (pontos GPS, és a társak is nekünk küldenének).
        if (!isChangingConfigurations) { started = false; syncVisible(); graph.onBackground() }
        ProcessLifecycleOwner.get().lifecycle.removeObserver(appVisible)
        super.onDestroy()
    }

    // ───────── Rendszersávok ─────────
    /** A rendszersávok jelenlegi ikonszíne (sötét téma = világos ikonok). */
    private var barsDark: Boolean? = null
    /**
     * Állapot- és navigációs sáv: átlátszó, rendszer-scrim nélkül (különben a 3 gombos navigációnál világosabb csík marad); az
     * ikonok színe az app témáját követi, nem a telefonét – világos témán sötét ikonok, így sötét rendszertémánál is látszik az óra.
     */
    private fun applyBars(dark: Boolean) {
        barsDark = dark
        val t = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(
            statusBarStyle = if (dark) SystemBarStyle.dark(t) else SystemBarStyle.light(t, t),
            navigationBarStyle = if (dark) SystemBarStyle.dark(t) else SystemBarStyle.light(t, t),
        )
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    }

    // ───────── Képernyő ébren tartása (csak feloldott telefonon) ─────────
    private val screenRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            if (i.action == Intent.ACTION_SCREEN_OFF) window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else updateKeepOn()
            syncVisible()
        }
    }
    /** Képernyő ébren tartása navigáció közben, csak feloldott telefonon. */
    private fun updateKeepOn() {
        val locked = (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        val f = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (locked) window.clearFlags(f) else window.addFlags(f)
    }
    override fun onStop() { super.onStop(); syncLauncherIcon() }

    // ───────── Indítóikon a színtéma szerint ─────────
    /**
     * Az indítóikon kövesse a színtémát: a manifestben témánként egy activity-alias van (IconDefault, IconCoral …), mindig
     * pontosan egy engedélyezett. Csak háttérbe kerüléskor váltunk (a launcher ilyenkor frissül, és a rendszer esetleg
     * újraindíthatja a folyamatot); a jelzőt előbb írjuk ki, így egy újraindulás sem okozhat ismétlődést.
     */
    private fun syncLauncherIcon() {
        val sp = getSharedPreferences("launcher", MODE_PRIVATE)
        val want = hu.ourplace.app.ui.ThemeId.of(graph.prefs.value.colorTheme)
        val have = sp.getString("icon", hu.ourplace.app.ui.ThemeId.DEFAULT.key)
        if (have == want.key) return
        sp.edit().putString("icon", want.key).commit()
        runCatching {
            val pm = packageManager
            // Előbb az új bejegyzés, aztán a régiek tiltása: egy pillanatra sem marad indító nélkül
            pm.setComponentEnabledSetting(android.content.ComponentName(packageName, "$packageName.${want.alias}"),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, android.content.pm.PackageManager.DONT_KILL_APP)
            hu.ourplace.app.ui.ThemeId.entries.filter { it != want }.forEach {
                pm.setComponentEnabledSetting(android.content.ComponentName(packageName, "$packageName.${it.alias}"),
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, android.content.pm.PackageManager.DONT_KILL_APP)
            }
        }.onFailure { sp.edit().putString("icon", have).apply() }
    }

    /** Régi Androidon (8.1 előtt) a zárolt képernyő fölötti megjelenítés ablak-jelzővel. */
    @Suppress("DEPRECATION")
    private fun legacyShowWhenLocked(on: Boolean) {
        val f = android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        if (on) window.addFlags(f) else window.clearFlags(f)
    }

    // ───────── Meghívók és linkek ─────────
    /**
     * Meghívó link (…#szoba=…), ACTION_SEND-ből érkező kód, vagy megosztott hely: Google Maps / Waze link, koordináta,
     * geo: URI – ez utóbbiak az útvonaltervezőbe kerülnek úticélként.
     */
    private fun handleIntent(i: Intent?) {
        val data = i?.dataString ?: i?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        // OpenStreetMap-bejelentkezés visszatérése (fejlesztői fül)
        if (data.startsWith(hu.ourplace.app.data.OsmAccount.REDIRECT)) { i?.data?.let { u -> lifecycleScope.launch { graph.osm.handleCallback(u) } }; return }
        // Térképszolgáltató nem-térképes oldala (regisztráció megerősítése, fiók, szerkesztő…): a böngészőnek adjuk tovább
        if (i?.action == Intent.ACTION_VIEW && i.data?.scheme?.startsWith("http") == true && hu.ourplace.app.domain.parseCoordinates(data) == null &&
            Regex("^/(user|login|logout|signup|account|session|oauth|oauth2|messages|diary|edit|changeset|history|traces|welcome|about|copyright|help|settings|preferences|reports|issues|dashboard|communities|export)(/|$)").containsMatchIn(i.data?.path ?: "")) {
            openInBrowser(this, i.data!!); return
        }
        val room = parseRoomInput(data)
        if (room != null) { invite.value = room; return }
        if (hu.ourplace.app.domain.parseCoordinates(data) != null || hu.ourplace.app.domain.looksLikeLink(data)) graph.navigator.incoming.tryEmit(data)   // bármilyen térkép- / navigációs app megosztása
    }
}

/**
 * A link megnyitása a böngészőben, sosem az OurPlace-ben (nem térképes oldalak, pl. fiók-megerősítés).
 * A böngészőt egy semleges címmel keressük meg (amit egyetlen app sem „foglal le”): az alapértelmezett böngésző,
 * ha nincs ilyen, az első telepített böngésző; csomagra irányítva nyitjuk meg, így nem jön választó.
 */
fun openInBrowser(ctx: android.content.Context, uri: android.net.Uri) {
    val pm = ctx.packageManager
    val probe = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com/")).addCategory(Intent.CATEGORY_BROWSABLE)
    val mine = ctx.packageName
    val default = pm.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        ?.takeIf { it != mine && it != "android" && !it.contains("resolver", ignoreCase = true) }
    val browser = default ?: pm.queryIntentActivities(probe, 0).map { it.activityInfo.packageName }.firstOrNull { it != mine }
    val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (browser != null) view.setPackage(browser)
    runCatching { ctx.startActivity(view) }.onFailure {
        runCatching { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), "Megnyitás böngészőben").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(ctx, MainActivity::class.java)))) }
    }
}
